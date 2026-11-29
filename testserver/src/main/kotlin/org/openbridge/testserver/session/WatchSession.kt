package org.openbridge.testserver.session

import org.microg.wearable.proto.Request
import org.microg.wearable.proto.RootMessage
import org.openbridge.testserver.log.FrameLog
import org.openbridge.testserver.log.Log
import org.openbridge.testserver.wire.FrameConnection
import org.openbridge.testserver.wire.FramingException
import org.openbridge.testserver.ProtocolConstants as C
import java.io.EOFException
import java.io.IOException
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Callbacks a scenario gets from every session. All run on the session's reader thread. */
interface SessionHooks {
    fun onEstablished(session: WatchSession) {}
    fun onRpc(session: WatchSession, request: Request) {}
    fun onChannelEvent(session: WatchSession, event: ChannelTable.Event) {}
    fun onClosed(session: WatchSession, reason: String) {}
}

data class SessionSettings(
    val identity: LocalIdentity,
    val heartbeatIntervalMs: Long = C.HEARTBEAT_INTERVAL_MS,
    val handshakeTimeoutMs: Long = C.HANDSHAKE_TIMEOUT_MS,
    val requirePeerSync: Boolean = true,
    val maxFrameBytes: Int = C.MAX_FRAME_BYTES,
    val maxPieceDataBytes: Int = C.DEFAULT_MAX_PIECE_DATA_BYTES,
    val peerSilenceTimeoutMs: Long = C.PEER_SILENCE_TIMEOUT_MS,
    val channelSendWindow: Int = C.CHANNEL_SEND_WINDOW,
)

/**
 * One TCP connection to the phone, watch role. Owns the frame connection, handshake state machine, channel
 * table, heartbeat timer and reader thread.
 */
class WatchSession(
    val id: Int,
    private val socket: Socket,
    private val settings: SessionSettings,
    private val nodes: NodeState,
    private val hooks: SessionHooks,
    val frameLog: FrameLog,
    private val onEstablishedCallback: (WatchSession) -> Unit = {},
) {
    val identity: LocalIdentity get() = settings.identity
    private val conn = FrameConnection(
        socket.getInputStream(), socket.getOutputStream(), frameLog, settings.maxFrameBytes, settings.maxPieceDataBytes,
    ) { socket.close() }
    val handshake = HandshakeStateMachine(settings.identity, nodes, settings.requirePeerSync)
    val channels = ChannelTable(settings.identity.nodeId)

    /** Completes with the peer once the handshake is done. */
    val established = CompletableFuture<HandshakeStateMachine.Peer>()
    /** Completes with the close reason. */
    val closed = CompletableFuture<String>()

    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "s$id-timer").apply { isDaemon = true } }
    private var heartbeatTask: ScheduledFuture<*>? = null
    private val closing = AtomicBoolean(false)
    private val nextRequestId = AtomicInteger(1)
    private val waiters = CopyOnWriteArrayList<Pair<(RootMessage) -> Boolean, CompletableFuture<RootMessage>>>()
    val inbound = AtomicInteger(0)
    @Volatile private var lastInboundAt = System.currentTimeMillis()

    val peerNodeId: String? get() = handshake.peerConnect?.id
    val isOpen: Boolean get() = !closed.isDone
    val remote: String = socket.remoteSocketAddress.toString()

    fun start() {
        Thread({ readLoop() }, "s$id-reader").apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------------------------------------- sending

    fun send(message: RootMessage) {
        try {
            conn.send(message)
        } catch (e: IOException) {
            terminate("write failed: ${e.message}", graceful = false)
            throw e
        }
    }

    fun sendRaw(bytes: ByteArray, note: String) = conn.sendRaw(bytes, note)

    fun sendPayload(payload: ByteArray, note: String? = null) = conn.sendPayload(payload, note)

    /** Half-closes our side (malformed EOF case): the peer sees EOF, we can still read. */
    fun shutdownOutput() = socket.shutdownOutput()

    /** Sends an RPC message to the peer. Returns the requestId used. */
    fun sendRpc(path: String, data: ByteArray, packageName: String = C.FAKE_WATCH_PACKAGE, signatureDigest: String = C.FAKE_SIGNATURE_DIGEST): Int {
        val rid = nextRequestId.getAndIncrement()
        send(Messages.rpc(rid, identity.nodeId, requirePeer(), path, data, packageName, signatureDigest))
        return rid
    }

    fun sendHeartbeat() = send(Messages.heartbeat())

    fun openChannel(path: String): ChannelTable.Channel {
        val (ch, req) = channels.open(path, requirePeer())
        send(Messages.channel(req))
        Log.info("s$id: opened $ch")
        return ch
    }

    /**
     * Streams [payload] on [ch]. With a send window (`channelSendWindow` > 0) at most that many data frames are
     * unacknowledged at a time; returns false if the window did not open within CHANNEL_ACK_TIMEOUT_MS.
     */
    fun streamChannel(ch: ChannelTable.Channel, payload: ByteArray, chunkBytes: Int, final: Boolean = true): Boolean {
        val window = settings.channelSendWindow
        val requests = channels.data(ch, payload, chunkBytes, final)
        requests.forEachIndexed { i, req ->
            if (window > 0) {
                val deadline = System.currentTimeMillis() + C.CHANNEL_ACK_TIMEOUT_MS
                while (synchronized(channels) { i - ch.acked.size } >= window) {
                    if (!isOpen || System.currentTimeMillis() > deadline) {
                        Log.warn("s$id: $ch send window ($window) stayed full; stopped after $i of ${requests.size} frames")
                        return false
                    }
                    Thread.sleep(5)
                }
            }
            send(Messages.channel(req))
        }
        return true
    }

    fun closeChannel(ch: ChannelTable.Channel, errorCode: Int = C.CHANNEL_CLOSE_NORMAL) {
        send(Messages.channel(channels.close(ch, errorCode)))
        Log.info("s$id: closed $ch (closeErrorCode=$errorCode)")
    }

    private fun requirePeer(): String = peerNodeId ?: throw IllegalStateException("s$id: peer node unknown (handshake not done)")

    // ------------------------------------------------------------------------------------------- waiting

    /** Registers interest in the next inbound message matching [predicate]. Register BEFORE triggering it. */
    fun expect(predicate: (RootMessage) -> Boolean): CompletableFuture<RootMessage> {
        val f = CompletableFuture<RootMessage>()
        waiters += predicate to f
        closed.thenAccept { f.completeExceptionally(IOException("session closed: $it")) }
        return f
    }

    /** Waits for [future] up to [timeoutMs]; null on timeout or session close. */
    fun <T> await(future: CompletableFuture<T>, timeoutMs: Long): T? = try {
        future.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        null
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------------------------------- teardown

    /** Graceful: CLOSE every open channel on the wire, then close the socket. */
    fun shutdown(reason: String) = terminate(reason, graceful = true)

    /** Abrupt: RST the TCP connection without any goodbye frames (reconnect-drop). */
    fun drop(reason: String) {
        try {
            socket.setSoLinger(true, 0)
        } catch (_: SocketException) {
        }
        terminate(reason, graceful = false)
    }

    private fun terminate(reason: String, graceful: Boolean) {
        if (!closing.compareAndSet(false, true)) return
        heartbeatTask?.cancel(false)
        if (graceful && !socket.isClosed && !socket.isOutputShutdown) {
            for ((ch, req) in channels.closeAll()) {
                try {
                    conn.send(Messages.channel(req))
                    Log.info("s$id: shutdown CLOSE sent for $ch")
                } catch (e: IOException) {
                    Log.warn("s$id: could not send CLOSE for $ch: ${e.message}")
                    break
                }
            }
        }
        try {
            socket.close()
        } catch (_: IOException) {
        }
        finish(reason)
    }

    private fun finish(reason: String) {
        if (closed.isDone) return
        handshake.onTransportDown()
        timer.shutdownNow()
        frameLog.close()
        Log.info("s$id: session closed ($reason); frames dumped to ${frameLog.dumpFile ?: "<no dump>"}")
        closed.complete(reason)
        if (!established.isDone) established.completeExceptionally(IOException("closed before handshake: $reason"))
        try {
            hooks.onClosed(this, reason)
        } catch (e: Exception) {
            Log.error("s$id: onClosed hook failed: $e")
        }
    }

    // ------------------------------------------------------------------------------------------- reading

    private fun readLoop() {
        Log.info("s$id: transport up from $remote")
        execute(handshake.onTransportUp())
        val timeout = timer.schedule({ execute(handshake.onTimeout()) }, settings.handshakeTimeoutMs, TimeUnit.MILLISECONDS)
        var reason = "peer closed connection"
        try {
            while (!closing.get()) {
                val message = conn.receive()
                inbound.incrementAndGet()
                lastInboundAt = System.currentTimeMillis()
                handle(message)
            }
            reason = "closed locally"
        } catch (e: EOFException) {
            reason = if (closing.get()) "closed locally" else "peer closed connection (EOF)"
        } catch (e: FramingException) {
            reason = "framing error: ${e.message}"
        } catch (e: SocketException) {
            reason = if (closing.get()) "closed locally" else "socket error: ${e.message}"
        } catch (e: IOException) {
            reason = if (closing.get()) "closed locally" else "protocol/IO error: ${e.javaClass.simpleName}: ${e.message}"
        } catch (e: RuntimeException) {
            reason = "malformed inbound data: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            timeout.cancel(false)
            terminate(reason, graceful = false)
        }
    }

    private fun handle(message: RootMessage) {
        for (w in waiters) {
            if (!w.second.isDone && w.first(message)) {
                w.second.complete(message)
                waiters.remove(w)
            }
        }
        execute(handshake.onMessage(message))
        when {
            message.connect != null || message.syncStart != null -> {}
            message.heartbeat != null -> {}
            message.rpcRequest != null -> onRpc(message.rpcRequest)
            message.channelRequest != null -> onChannel(message.channelRequest)
            message.setDataItem != null -> {
                val item = message.setDataItem
                val source = item.source?.takeIf { it.isNotEmpty() } ?: peerNodeId
                if (source != null && item.seqId != null) nodes.recordReceived(source, item.seqId)
                Log.info("s$id: data item ${item.uri} seqId=${item.seqId} deleted=${item.deleted} (stored as seqId only)")
            }
            message.setAsset != null || message.fetchAsset != null || message.ackAsset != null || message.filePiece != null ->
                Log.info("s$id: asset/file message accepted and logged; asset transfer is not simulated by the fake watch")
            else -> Log.warn("s$id: RootMessage with no known field set (unknown fields only?)")
        }
    }

    private fun onRpc(request: Request) {
        val target = request.targetNodeId
        if (!target.isNullOrEmpty() && target != identity.nodeId) {
            Log.warn("s$id: RPC for node $target (not us): dropped, as microG does (no multi-hop)")
        } else {
            hooks.onRpc(this, request)
        }
        // VERIFIED microG behaviour (GmsCore MessageHandler.java:158-160): heartbeat after every RPC.
        if (C.HEARTBEAT_AFTER_RPC) sendHeartbeat()
    }

    private fun onChannel(request: Request) {
        val outcome = channels.onInbound(request, peerNodeId ?: "")
        outcome.replies.forEach { send(Messages.channel(it)) }
        for (ev in outcome.events) {
            when (ev) {
                is ChannelTable.Event.Anomaly -> Log.warn("s$id: channel anomaly: ${ev.text}")
                is ChannelTable.Event.Opened -> Log.info("s$id: peer opened ${ev.channel}")
                is ChannelTable.Event.Closed -> Log.info("s$id: peer closed ${ev.channel} (closeErrorCode=${ev.errorCode})")
                is ChannelTable.Event.Data -> if (ev.final) Log.info("s$id: ${ev.channel} input finished, ${ev.channel.received.size()} bytes total")
                is ChannelTable.Event.Acked -> {}
            }
            hooks.onChannelEvent(this, ev)
        }
    }

    private fun execute(actions: List<HandshakeStateMachine.Action>) {
        for (a in actions) {
            when (a) {
                is HandshakeStateMachine.Action.Send -> {
                    Log.info("s$id: handshake: ${a.why}")
                    try {
                        send(a.message)
                    } catch (e: IOException) {
                        return
                    }
                }
                is HandshakeStateMachine.Action.Warn -> Log.warn("s$id: handshake: ${a.text}")
                is HandshakeStateMachine.Action.Fail -> {
                    Log.error("s$id: handshake failed: ${a.reason}")
                    terminate("handshake failed: ${a.reason}", graceful = false)
                }
                is HandshakeStateMachine.Action.Established -> onEstablished(a)
            }
        }
    }

    private fun onEstablished(a: HandshakeStateMachine.Action.Established) {
        val peerTable = a.peer.syncStart?.syncTable?.joinToString { "${it.key}=${it.value}" } ?: "<none>"
        Log.info(
            "s$id: ESTABLISHED with node ${a.peer.nodeId} (\"${a.peer.connect.name}\", peerVersion=${a.peer.connect.peerVersion}); " +
                "our table [${a.sentSyncTable.joinToString { "${it.key}=${it.value}" }}], peer table [$peerTable]",
        )
        if (settings.peerSilenceTimeoutMs > 0) {
            val period = maxOf(1L, settings.peerSilenceTimeoutMs / 4)
            timer.scheduleAtFixedRate({
                val silent = System.currentTimeMillis() - lastInboundAt
                if (isOpen && silent > settings.peerSilenceTimeoutMs) {
                    Log.warn("s$id: peer silent for $silent ms (limit ${settings.peerSilenceTimeoutMs})")
                    terminate("peer silent for $silent ms", graceful = true)
                }
            }, period, period, TimeUnit.MILLISECONDS)
        }
        if (settings.heartbeatIntervalMs > 0) {
            heartbeatTask = timer.scheduleAtFixedRate({
                try {
                    if (isOpen) sendHeartbeat()
                } catch (_: Exception) {
                }
            }, settings.heartbeatIntervalMs, settings.heartbeatIntervalMs, TimeUnit.MILLISECONDS)
        }
        established.complete(a.peer)
        onEstablishedCallback(this)
        hooks.onEstablished(this)
    }
}
