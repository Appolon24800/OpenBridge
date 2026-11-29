// SPDX-License-Identifier: Apache-2.0
package org.openbridge.proxy

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.RejectedExecutionException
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
    override fun openTcp(ip: String, port: Int): Socket = Socket().also {
        it.connect(InetSocketAddress(ip, port))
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
    val workerThreads: Int = 8,
) {
    init {
        require(maxSessions > 0)
        require(maxFrameSize >= 1)
        require(idleTimeoutMillis == null || idleTimeoutMillis > 0)
        require(workerThreads > 0)
    }
}

/**
 * Phone-side Flow15 relay. The protocol and relay use only java.net types, so Android code only has
 * to turn an accepted RFCOMM stream into a [Socket].
 *
 * [start] owns a [ServerSocket] from [serverSocketFactory]. For Android, use [accept] from
 * `Flow15AndroidServer` instead. A malformed peer is closed without stopping other peers.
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
    private val executor: ExecutorService = Executors.newFixedThreadPool(config.workerThreads)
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
        private val tcp = ConcurrentHashMap<Long, Socket>()
        private val udp = ConcurrentHashMap<UdpKey, DatagramSocket>()
        private val tasks = ConcurrentHashMap.newKeySet<Future<*>>()
        @Volatile private var readStartedAt: Long? = null

        fun run() {
            try {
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

        private fun dispatch(message: Flow15Message) {
            when (message) {
                is HandshakeStart -> send(Flow15Codec.handshakeAck())
                is HandshakeDone -> sendNetworkState()
                is TcpOpen -> openTcp(message)
                is TcpWrite -> writeTcp(message)
                is TcpClose -> closeTcp(message.streamId)
                is UdpDatagram -> sendUdp(message)
                is UdpV2Datagram -> sendUdpV2(message)
                is Ping -> send(Flow15Codec.encode(message))
                is PullRequest -> sendPullData(message)
                is PushRequest, is PushData, is PackageName, is Ack,
                is UdpDatagramFailure, is UdpV2Failure, is ActiveNetworkState,
                is PullData, is HandshakeAck -> Unit
            }
        }

        private fun sendNetworkState() = send(Flow15Codec.encode(networkState()))

        private fun openTcp(message: TcpOpen) {
            if (tcp.size >= config.maxSessions) return
            try {
                val socket = socketFactory.openTcp(message.dstIp, message.dstPort)
                socket.tcpNoDelay = true
                tcp[message.streamId] = socket
                launch {
                    val buffer = ByteArray(16 * 1024)
                    try {
                        while (!sessionClosed.get()) {
                            val n = socket.getInputStream().read(buffer)
                            if (n < 0) break
                            if (n > 0) {
                                countRelayedBytes(n)
                                send(Flow15Codec.encode(TcpWrite(message.streamId, buffer.copyOf(n))))
                            }
                        }
                    } catch (_: IOException) {
                        // The watch receives close when the phone-side socket ends.
                    } finally {
                        tcp.remove(message.streamId)
                        closeQuietly(socket)
                        send(Flow15Codec.encode(TcpClose(message.streamId)))
                    }
                }
            } catch (_: IOException) {
                send(Flow15Codec.encode(TcpClose(message.streamId)))
            }
        }

        private fun writeTcp(message: TcpWrite) {
            val socket = tcp[message.streamId] ?: return
            try {
                socket.getOutputStream().write(message.payload)
                socket.getOutputStream().flush()
                countRelayedBytes(message.payload.size)
                send(Flow15Codec.encode(Ack(message.streamId)))
            } catch (_: IOException) {
                closeTcp(message.streamId)
            }
        }

        private fun closeTcp(streamId: Long) {
            tcp.remove(streamId)?.let(::closeQuietly)
        }

        private fun sendUdp(message: UdpDatagram) {
            val key = UdpKey(message.ip, message.port, "", 0, 0)
            val socket = udp.getOrPut(key) { openUdp(key, message.ip, message.port) ?: return }
            try {
                socket.send(DatagramPacket(message.payload, message.payload.size, InetSocketAddress(message.ip, message.port)))
                countRelayedBytes(message.payload.size)
            } catch (_: IOException) {
                send(Flow15Codec.encode(UdpDatagramFailure(message.ip, message.port, message.payload)))
            }
        }

        private fun sendUdpV2(message: UdpV2Datagram) {
            val key = UdpKey(message.dstIp, message.dstPort, message.srcIp, message.srcPort, message.x)
            val socket = udp.getOrPut(key) { openUdp(key, message.dstIp, message.dstPort) ?: return }
            try {
                socket.send(DatagramPacket(message.payload, message.payload.size, InetSocketAddress(message.dstIp, message.dstPort)))
                countRelayedBytes(message.payload.size)
            } catch (_: IOException) {
                send(Flow15Codec.encode(UdpV2Failure(message.srcIp, message.srcPort, message.dstIp, message.dstPort, message.payload)))
            }
        }

        private fun openUdp(key: UdpKey, ip: String, port: Int): DatagramSocket? {
            return try {
                val socket = socketFactory.openUdp()
                socket.connect(InetSocketAddress(ip, port))
                launch {
                    val buffer = ByteArray(65_535)
                    try {
                        while (!sessionClosed.get()) {
                            val packet = DatagramPacket(buffer, buffer.size)
                            socket.receive(packet)
                            val payload = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                            countRelayedBytes(payload.size)
                            if (key.sourcePort == 0) {
                                send(Flow15Codec.encode(UdpDatagram(packet.address.hostAddress ?: ip, packet.port, payload)))
                            } else {
                                send(Flow15Codec.encode(UdpV2Datagram(
                                    key.sourceIp, key.sourcePort, packet.address.hostAddress ?: ip, packet.port, key.x, payload,
                                )))
                            }
                        }
                    } catch (_: IOException) {
                        // UDP peer disappeared or session closed.
                    } finally {
                        udp.remove(key)
                        closeQuietly(socket)
                    }
                }
                socket
            } catch (_: IOException) {
                null
            }
        }

        private fun sendPullData(request: PullRequest) {
            var remaining = request.nbytes.coerceAtMost(Int.MAX_VALUE.toLong())
            while (remaining > 0) {
                val size = minOf(remaining, Flow15Limits.MAX_PULL_CHUNK.toLong()).toInt()
                send(Flow15Codec.encode(PullData(request.id, ByteArray(size))))
                remaining -= size
            }
        }

        private fun send(bytes: ByteArray) {
            if (sessionClosed.get()) return
            synchronized(outputLock) {
                try {
                    peer.getOutputStream().write(bytes)
                    peer.getOutputStream().flush()
                } catch (_: IOException) {
                    close()
                }
            }
        }

        private fun launch(block: () -> Unit) {
            tasks += executor.submit {
                try {
                    block()
                } finally {
                    tasks.removeIf { it.isDone }
                }
            }
        }

        override fun close() {
            if (!sessionClosed.compareAndSet(false, true)) return
            tcp.values.forEach(::closeQuietly)
            udp.values.forEach(::closeQuietly)
            tasks.forEach { it.cancel(true) }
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
}
