// SPDX-License-Identifier: Apache-2.0
package org.openbridge.proxy

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Creates the listening socket used by the pure-JVM relay. */
public fun interface Flow15ServerSocketFactory {
    @Throws(IOException::class)
    public fun open(): ServerSocket
}

/** Creates real network sockets. Tests can provide in-process or recording fakes. */
public interface Flow15SocketFactory {
    @Throws(IOException::class)
    public fun openTcp(ip: String, port: Int): Socket

    @Throws(IOException::class)
    public fun openUdp(): DatagramSocket
}

/** Events emitted by a relay for Android lifecycle logging and status reporting. */
public sealed interface Flow15RelayEvent {
    public data class SessionAccepted(
        public val sessionId: Int,
        public val activeSessions: Int,
    ) : Flow15RelayEvent

    public data class SessionRejected(
        public val reason: String,
    ) : Flow15RelayEvent

    public data class SessionClosed(
        public val sessionId: Int,
        public val activeSessions: Int,
    ) : Flow15RelayEvent

    public data class BytesRelayed(
        public val bytes: Long,
        public val totalBytes: Long,
    ) : Flow15RelayEvent
}

/** Production socket factory for the phone's default network. */
public object DefaultFlow15SocketFactory : Flow15SocketFactory {
    /** A watch app gives up long before the system's own limit of about two minutes. */
    public const val CONNECT_TIMEOUT_MILLIS: Int = 30_000

    override fun openTcp(ip: String, port: Int): Socket = Socket().also {
        try {
            it.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MILLIS)
        } catch (error: IOException) {
            it.close()
            throw error
        }
    }

    override fun openUdp(): DatagramSocket = DatagramSocket()
}

private data class UdpKey(
    val destinationIp: String,
    val destinationPort: Int,
    val sourceIp: String,
    val sourcePort: Int,
    val x: Int,
)

private data class QueuedTcpOp(val bytes: Int, val action: () -> Unit)

public data class Flow15RelayConfig(
    val maxSessions: Int = Flow15Limits.MAX_SESSIONS,
    val maxFrameSize: Int = Flow15Limits.MAX_FRAME_SIZE,
    /**
     * Closes a session whose socket has been silent for this long, or null to keep it until the socket
     * ends. Null by default. The watch sends nothing while it is idle, and the Galaxy Watch6 Classic keeps
     * its proxy socket open until the phone closes it, so the former two-minute timeout took the watch's
     * proxy network down every two minutes (2026-11-29 00:54 to 00:59, status/2026-11-29-proxy-recycle.md).
     * A lost Bluetooth link ends the socket by itself, and [Flow15Relay.close] ends every session.
     */
    val idleTimeoutMillis: Long? = null,
    /**
     * Closes a UDP flow (one watch source and one destination) after this long without a datagram in
     * either direction. The watch sends each DNS query from a new source port, so flows must expire.
     */
    val udpIdleMillis: Long = 60_000,
    val maxFlowsPerSession: Int = Flow15Limits.MAX_FLOWS_PER_SESSION,
) {
    init {
        require(maxSessions > 0)
        require(maxFrameSize >= 1)
        require(idleTimeoutMillis == null || idleTimeoutMillis > 0)
        require(udpIdleMillis in 1..Int.MAX_VALUE)
        require(maxFlowsPerSession > 0)
    }
}

/**
 * Phone-side Flow15 relay. The protocol and relay use only java.net types, so Android code only has
 * to turn an accepted RFCOMM stream into a [Socket].
 *
 * [start] owns a [ServerSocket] from [serverSocketFactory]. For Android, use [accept] from
 * `Flow15AndroidServer` instead. A malformed peer is closed without stopping other peers.
 *
 * Every blocking read (the watch's socket, each TCP stream, each UDP flow) has its own thread, and the
 * pool grows with them. The pool had eight threads until 2026-12-13: the watch's open connections and
 * its DNS flows, which never ended, filled it within minutes, and from then on no reply reached the
 * watch until the Bluetooth link dropped. Connects and writes to the network run on the stream's own
 * serial queue, so a slow server holds back only its stream, not the watch's socket.
 */
public class Flow15Relay(
    private val serverSocketFactory: Flow15ServerSocketFactory? = null,
    private val socketFactory: Flow15SocketFactory = DefaultFlow15SocketFactory,
    private val config: Flow15RelayConfig = Flow15RelayConfig(),
    private val networkState: () -> ActiveNetworkState = { ActiveNetworkState(1, 0) },
    private val eventListener: ((Flow15RelayEvent) -> Unit)? = null,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val sessionIds = AtomicInteger()
    private val relayedBytesCounter = AtomicLong()
    private val executor: ExecutorService = ThreadPoolExecutor(
        Flow15Limits.MAX_WORKER_THREADS,
        Flow15Limits.MAX_WORKER_THREADS,
        60L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(Flow15Limits.MAX_WORKER_THREADS),
        DaemonThreads,
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val sessions = ConcurrentHashMap<Int, PeerSession>()
    private val readTimeoutNanos: Long? = config.idleTimeoutMillis?.let(TimeUnit.MILLISECONDS::toNanos)

    /** The idle checker. It exists only with an [Flow15RelayConfig.idleTimeoutMillis]. */
    private val readTimeouts: ScheduledExecutorService? = config.idleTimeoutMillis?.let { idleMillis ->
        Executors.newSingleThreadScheduledExecutor().apply {
            val checkIntervalMillis = minOf(idleMillis, 1_000)
            scheduleWithFixedDelay({
                val now = System.nanoTime()
                sessions.values.forEach { it.closeIfReadTimedOut(now) }
            }, checkIntervalMillis, checkIntervalMillis, TimeUnit.MILLISECONDS)
        }
    }
    private var server: ServerSocket? = null
    private var acceptFuture: Future<*>? = null

    public val activeSessionCount: Int get() = sessions.size
    public val relayedBytes: Long get() = relayedBytesCounter.get()

    /** Opens the injected server socket and starts accepting peers. */
    @Synchronized
    @Throws(IOException::class)
    public fun start() {
        check(!closed.get()) { "relay is closed" }
        check(server == null) { "relay is already started" }
        val opened = serverSocketFactory?.open()
            ?: error("start() needs a serverSocketFactory; Android callers should use accept()")
        server = opened
        acceptFuture = executor.submit {
            while (!closed.get()) {
                try {
                    accept(opened.accept())
                } catch (_: SocketException) {
                    if (!closed.get()) continue
                    break
                } catch (_: IOException) {
                    if (closed.get()) break
                }
            }
        }
    }

    /** Hands an already-connected peer to the relay. Legacy Flow starts with the phone's network state. */
    @Synchronized
    public fun accept(peer: Socket, legacyFlow: Boolean = false): Boolean {
        if (closed.get()) {
            closeQuietly(peer)
            emit(Flow15RelayEvent.SessionRejected("relay is closed"))
            return false
        }
        if (sessions.size >= config.maxSessions) {
            closeQuietly(peer)
            emit(Flow15RelayEvent.SessionRejected("maximum sessions reached"))
            return false
        }
        val id = sessionIds.incrementAndGet()
        val session = PeerSession(id, peer, legacyFlow)
        sessions[id] = session
        emit(Flow15RelayEvent.SessionAccepted(id, sessions.size))
        try {
            executor.submit {
                try {
                    session.run()
                } finally {
                    sessions.remove(id)
                    emit(Flow15RelayEvent.SessionClosed(id, sessions.size))
                }
            }
        } catch (_: RejectedExecutionException) {
            sessions.remove(id)
            session.close()
            emit(Flow15RelayEvent.SessionClosed(id, sessions.size))
            return false
        }
        return true
    }

    /**
     * Sends the phone's network state again to every session that has had one, when it changed. The stock
     * phone does this on each change of its default network; without it the watch keeps the state of the
     * moment its proxy attached (for example DISCONNECTED when the phone had no network then).
     */
    public fun networkChanged() {
        if (closed.get()) return
        try {
            executor.execute {
                val state = networkState()
                sessions.values.forEach { it.networkChanged(state) }
            }
        } catch (_: RejectedExecutionException) {
            // Closing.
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        readTimeouts?.shutdownNow()
        closeQuietly(server)
        sessions.values.forEach { it.close() }
        acceptFuture?.cancel(true)
        executor.shutdownNow()
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private inner class PeerSession(
        private val id: Int,
        private val peer: Socket,
        private val legacyFlow: Boolean,
    ) : Closeable {
        private val sessionClosed = AtomicBoolean(false)
        private val outputLock = Any()
        private val outputQueue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(Flow15Limits.MAX_WRITER_QUEUE_FRAMES)
        private var outputBytes = 0
        private val writerPoison = ByteArray(0)
        private var writerStarted = false
        private val tcp = ConcurrentHashMap<Long, TcpStream>()
        private val udp = ConcurrentHashMap<UdpKey, UdpFlow>()
        private val tasks = ConcurrentHashMap.newKeySet<Future<*>>()
        @Volatile private var readStartedAt: Long? = null

        /** The last network state sent to the watch, or null before the first. Guarded by [outputLock]. */
        private var sentNetworkState: ActiveNetworkState? = null

        fun run() {
            try {
                startWriter()
                if (legacyFlow) sendNetworkState()
                val decoder = Flow15StreamDecoder(Flow15Direction.WATCH_TO_PHONE, config.maxFrameSize)
                val input = peer.getInputStream()
                val bytes = ByteArray(16 * 1024)
                while (!sessionClosed.get()) {
                    readStartedAt = System.nanoTime()
                    val count = input.read(bytes)
                    readStartedAt = null
                    if (count < 0) break
                    if (count == 0) continue
                    val events = decoder.feed(bytes.copyOf(count))
                    for (event in events) {
                        when (event) {
                            is Flow15ParseEvent.Message -> dispatch(event.frame.message)
                            is Flow15ParseEvent.Error -> throw event.error
                        }
                    }
                }
            } catch (_: Flow15ProtocolException) {
                // Flow15 cannot recover after an unknown opcode or malformed length.
            } catch (_: IOException) {
                // Peer disconnected or exceeded the idle read timeout.
            } finally {
                readStartedAt = null
                close()
            }
        }

        // BluetoothSocket has no SO_TIMEOUT. With an idle timeout, a read blocked that long ends in
        // closing the socket, which unblocks it.
        fun closeIfReadTimedOut(now: Long) {
            val timeout = readTimeoutNanos ?: return
            val startedAt = readStartedAt ?: return
            if (now - startedAt >= timeout) close()
        }

        /** Sends [state] if the watch has had a state and this one differs. */
        fun networkChanged(state: ActiveNetworkState) {
            synchronized(outputLock) {
                val sent = sentNetworkState ?: return
                if (sent != state) sendNetworkState(state)
            }
        }

        private fun dispatch(message: Flow15Message) {
            when (message) {
                is HandshakeStart -> send(Flow15Codec.handshakeAck())
                is HandshakeDone -> sendNetworkState()
                is TcpOpen -> openTcp(message)
                is TcpWrite -> tcp[message.streamId]?.write(message.payload)
                is TcpClose -> tcp[message.streamId]?.closeFromWatch()
                is UdpDatagram -> sendUdp(
                    UdpKey(message.ip, message.port, "", 0, 0),
                    message.payload,
                ) { UdpDatagramFailure(message.ip, message.port, message.payload) }
                is UdpV2Datagram -> sendUdp(
                    UdpKey(message.dstIp, message.dstPort, message.srcIp, message.srcPort, message.x),
                    message.payload,
                ) { UdpV2Failure(message.srcIp, message.srcPort, message.dstIp, message.dstPort, message.payload) }
                is Ping -> send(Flow15Codec.encode(message))
                is PullRequest -> sendPullData(message)
                is PushRequest, is PushData, is PackageName, is Ack,
                is UdpDatagramFailure, is UdpV2Failure, is ActiveNetworkState,
                is PullData, is HandshakeAck -> Unit
            }
        }

        private fun sendNetworkState(state: ActiveNetworkState = networkState()) {
            synchronized(outputLock) {
                sentNetworkState = state
                send(Flow15Codec.encode(state))
            }
        }

        private fun openTcp(message: TcpOpen) {
            if (tcp.size + udp.size >= minOf(config.maxSessions, config.maxFlowsPerSession)) {
                send(Flow15Codec.encode(TcpClose(message.streamId)))
                return
            }
            val stream = TcpStream(message)
            // A reused id replaces its old stream; the watch has already let go of that one.
            tcp.put(message.streamId, stream)?.abort()
            stream.connect()
        }

        /**
         * One TCP stream. The connect and the writes run in order on a serial queue off the watch's
         * reading thread; a reader thread carries the server's bytes back. The watch gets one TCP_CLOSE
         * when the stream ends, whichever side ended it.
         */
        private inner class TcpStream(private val open: TcpOpen) {
            private val streamId = open.streamId
            private val ops = ConcurrentLinkedQueue<QueuedTcpOp>()
            private val pendingBytes = AtomicInteger()
            private val draining = AtomicBoolean(false)
            private val finished = AtomicBoolean(false)
            @Volatile private var socket: Socket? = null

            fun connect() = enqueue {
                val opened = try {
                    socketFactory.openTcp(open.dstIp, open.dstPort)
                } catch (_: IOException) {
                    finish()
                    return@enqueue
                }
                socket = opened
                if (finished.get() || sessionClosed.get()) {
                    closeQuietly(opened)
                    return@enqueue
                }
                try {
                    opened.tcpNoDelay = true
                } catch (_: SocketException) {
                }
                if (!launch({ readFromServer(opened) })) finish()
            }

            fun write(payload: ByteArray) = enqueue(payload.size) {
                val opened = socket ?: return@enqueue
                try {
                    // Queue the protocol ACK before the network can answer, keeping ACK/data ordering.
                    send(Flow15Codec.encode(Ack(streamId)))
                    opened.getOutputStream().write(payload)
                    opened.getOutputStream().flush()
                    countRelayedBytes(payload.size)
                } catch (_: IOException) {
                    finish()
                }
            }

            /** The watch closed the stream. Writes it sent before still go out first. */
            fun closeFromWatch() = enqueue {
                try {
                    socket?.shutdownOutput()
                } catch (_: IOException) {
                    finish()
                }
            }

            /** Ends the stream without telling the watch: the session is closing or the id was reused. */
            fun abort() {
                if (!finished.compareAndSet(false, true)) return
                ops.clear()
                pendingBytes.set(0)
                closeQuietly(socket)
            }

            private fun readFromServer(opened: Socket) {
                val buffer = ByteArray(16 * 1024)
                try {
                    while (!sessionClosed.get() && !finished.get()) {
                        val n = opened.getInputStream().read(buffer)
                        if (n < 0) break
                        if (n > 0) {
                            countRelayedBytes(n)
                            send(Flow15Codec.encode(TcpWrite(streamId, buffer.copyOf(n))))
                        }
                    }
                } catch (_: IOException) {
                    // The stream ended on the phone's side or was closed by the watch.
                } finally {
                    finish()
                }
            }

            private fun finish() {
                if (!finished.compareAndSet(false, true)) return
                ops.clear()
                tcp.remove(streamId, this)
                closeQuietly(socket)
                send(Flow15Codec.encode(TcpClose(streamId)))
            }

            private fun enqueue(bytes: Int = 0, op: () -> Unit) {
                if (finished.get()) return
                val pending = pendingBytes.addAndGet(bytes)
                if (pending > Flow15Limits.MAX_TCP_PENDING_BYTES) {
                    pendingBytes.addAndGet(-bytes)
                    finish()
                    return
                }
                ops += QueuedTcpOp(bytes, op)
                schedule()
            }

            private fun schedule() {
                if (!draining.compareAndSet(false, true)) return
                try {
                    executor.execute(::drain)
                } catch (_: RejectedExecutionException) {
                    draining.set(false)
                }
            }

            private fun drain() {
                while (true) {
                    while (true) {
                        val op = ops.poll() ?: break
                        pendingBytes.addAndGet(-op.bytes)
                        if (!finished.get()) op.action()
                    }
                    draining.set(false)
                    // An op added after the last poll and before the flag dropped has no drain yet.
                    if (ops.isEmpty() || !draining.compareAndSet(false, true)) return
                }
            }
        }

        /** One UDP flow: a phone socket connected to one destination, for one watch source. */
        private inner class UdpFlow(private val key: UdpKey, val socket: DatagramSocket) {
            @Volatile var lastActivity: Long = System.nanoTime()

            fun receive(fallbackIp: String) {
                val buffer = ByteArray(65_535)
                val idleNanos = TimeUnit.MILLISECONDS.toNanos(config.udpIdleMillis)
                try {
                    socket.soTimeout = config.udpIdleMillis.toInt()
                    while (!sessionClosed.get()) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            if (System.nanoTime() - lastActivity >= idleNanos) break
                            continue
                        }
                        lastActivity = System.nanoTime()
                        val payload = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                        countRelayedBytes(payload.size)
                        val from = packet.address.hostAddress ?: fallbackIp
                        if (key.sourcePort == 0) {
                            send(Flow15Codec.encode(UdpDatagram(from, packet.port, payload)))
                        } else {
                            send(Flow15Codec.encode(UdpV2Datagram(
                                key.sourceIp, key.sourcePort, from, packet.port, key.x, payload,
                            )))
                        }
                    }
                } catch (_: IOException) {
                    // UDP peer disappeared or session closed.
                } finally {
                    udp.remove(key, this)
                    closeQuietly(socket)
                }
            }
        }

        private fun sendUdp(key: UdpKey, payload: ByteArray, failure: () -> Flow15Message) {
            val packet = DatagramPacket(payload, payload.size, InetSocketAddress(key.destinationIp, key.destinationPort))
            // A flow that has just expired is closed under us; one new flow is tried before failing.
            repeat(2) {
                val flow = udp[key] ?: openUdp(key) ?: return send(Flow15Codec.encode(failure()))
                try {
                    flow.socket.send(packet)
                    flow.lastActivity = System.nanoTime()
                    countRelayedBytes(payload.size)
                    return
                } catch (_: IOException) {
                    udp.remove(key, flow)
                    closeQuietly(flow.socket)
                }
            }
            send(Flow15Codec.encode(failure()))
        }

        private fun openUdp(key: UdpKey): UdpFlow? {
            if (tcp.size + udp.size >= minOf(config.maxSessions, config.maxFlowsPerSession)) return null
            return try {
                val socket = socketFactory.openUdp()
                socket.connect(InetSocketAddress(key.destinationIp, key.destinationPort))
                val flow = UdpFlow(key, socket)
                udp[key] = flow
                if (!launch({ flow.receive(key.destinationIp) })) {
                    udp.remove(key, flow)
                    closeQuietly(socket)
                    return null
                }
                flow
            } catch (_: IOException) {
                null
            }
        }

        private fun sendPullData(request: PullRequest) {
            var remaining = request.nbytes.coerceAtMost(Flow15Limits.MAX_PULL_BYTES.toLong())
            while (remaining > 0) {
                val size = minOf(remaining, Flow15Limits.MAX_PULL_CHUNK.toLong()).toInt()
                send(Flow15Codec.encode(PullData(request.id, ByteArray(size))))
                remaining -= size
            }
        }

        private fun send(bytes: ByteArray) {
            if (sessionClosed.get()) return
            synchronized(outputLock) {
                if (sessionClosed.get()) return
                if (outputQueue.remainingCapacity() == 0 || outputBytes + bytes.size > Flow15Limits.MAX_WRITER_QUEUE_BYTES) {
                    close()
                    return
                }
                outputBytes += bytes.size
                if (!outputQueue.offer(bytes)) {
                    outputBytes -= bytes.size
                    close()
                }
            }
        }

        private fun startWriter() {
            synchronized(outputLock) {
                if (writerStarted) return
                writerStarted = true
            }
            launch({ writeOutput() }, closeOnReject = true)
        }

        private fun writeOutput() {
            try {
                BufferedOutputStream(peer.getOutputStream()).use { output ->
                    while (true) {
                        val first = outputQueue.take()
                        if (first === writerPoison) return
                        synchronized(outputLock) { outputBytes -= first.size }
                        output.write(first)
                        while (true) {
                            val next = outputQueue.poll() ?: break
                            if (next === writerPoison) return
                            synchronized(outputLock) { outputBytes -= next.size }
                            output.write(next)
                        }
                        output.flush()
                    }
                }
            } catch (_: IOException) {
                close()
            }
        }

        private fun launch(block: () -> Unit, closeOnReject: Boolean = false): Boolean {
            try {
                tasks += executor.submit {
                    try {
                        block()
                    } finally {
                        tasks.removeIf { it.isDone }
                    }
                }
                return true
            } catch (_: RejectedExecutionException) {
                if (closeOnReject) close()
                return false
            }
        }

        override fun close() {
            if (!sessionClosed.compareAndSet(false, true)) return
            tcp.values.forEach { it.abort() }
            udp.values.forEach { closeQuietly(it.socket) }
            tasks.forEach { it.cancel(true) }
            synchronized(outputLock) {
                outputQueue.clear()
                outputBytes = 0
                outputQueue.offer(writerPoison)
            }
            closeQuietly(peer)
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {
        }
    }

    private fun countRelayedBytes(bytes: Int) {
        if (bytes <= 0) return
        val total = relayedBytesCounter.addAndGet(bytes.toLong())
        emit(Flow15RelayEvent.BytesRelayed(bytes.toLong(), total))
    }

    private fun emit(event: Flow15RelayEvent) {
        runCatching { eventListener?.invoke(event) }
    }

    private object DaemonThreads : ThreadFactory {
        private val count = AtomicInteger()

        override fun newThread(task: Runnable): Thread =
            Thread(task, "openbridge-proxy-${count.incrementAndGet()}").apply { isDaemon = true }
    }
}
