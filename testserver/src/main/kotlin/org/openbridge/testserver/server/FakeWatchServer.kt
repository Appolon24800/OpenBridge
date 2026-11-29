package org.openbridge.testserver.server

import org.openbridge.testserver.l4.LoopbackFormats
import org.openbridge.testserver.log.FrameLog
import org.openbridge.testserver.log.Log
import org.openbridge.testserver.session.NodeState
import org.openbridge.testserver.session.SessionHooks
import org.openbridge.testserver.session.SessionSettings
import org.openbridge.testserver.session.WatchSession
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * TCP listener in the watch role. Like the real RFCOMM link (and the PR's server loop, handshake-sequence.md
 * §4.1), it serves one session at a time: a second connection while one is live is refused. When a session
 * ends it keeps accepting, so the phone can reconnect.
 */
class FakeWatchServer(
    private val bind: String,
    private val port: Int,
    private val settings: SessionSettings,
    val nodes: NodeState,
    private val hooks: SessionHooks,
    private val dumpDir: File?,
    private val label: String,
    private val consoleHexCap: Int,
) : AutoCloseable {
    private lateinit var serverSocket: ServerSocket
    private val sessionCounter = AtomicInteger(0)
    private val runStamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    private val establishedQueue = LinkedBlockingQueue<WatchSession>()
    @Volatile var current: WatchSession? = null
        private set
    @Volatile private var stopped = false

    val boundPort: Int get() = serverSocket.localPort

    fun start(): FakeWatchServer {
        serverSocket = ServerSocket()
        serverSocket.reuseAddress = true
        serverSocket.bind(InetSocketAddress(InetAddress.getByName(bind), port))
        Log.info("fake watch listening on ${serverSocket.inetAddress.hostAddress}:$boundPort as node ${settings.identity.nodeId}")
        Thread({ acceptLoop() }, "accept").apply { isDaemon = true }.start()
        return this
    }

    /** Next session to complete its handshake (in order). Null on timeout; [timeoutMs] <= 0 waits forever. */
    fun awaitEstablished(timeoutMs: Long): WatchSession? =
        if (timeoutMs <= 0) establishedQueue.take() else establishedQueue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    private fun acceptLoop() {
        while (!stopped) {
            val socket: Socket = try {
                serverSocket.accept()
            } catch (e: IOException) {
                if (!stopped) Log.error("accept failed: ${e.message}")
                return
            }
            val live = current
            // A reconnect can race the old session's EOF handling; give a closing session a moment first.
            if (live != null && live.isOpen) runCatching { live.closed.get(ACCEPT_GRACE_MS, TimeUnit.MILLISECONDS) }
            if (live != null && live.isOpen) {
                Log.warn("refusing connection from ${socket.remoteSocketAddress}: session s${live.id} is still live (one link at a time)")
                socket.close()
                continue
            }
            socket.tcpNoDelay = true
            val n = sessionCounter.incrementAndGet()
            val dump = dumpDir?.let { File(it, "${runStamp}_${label}_s${"%02d".format(n)}.frames.csv") }
            val frameLog = FrameLog(n, dump, consoleHexCap) { root ->
                root.rpcRequest?.let { LoopbackFormats.describe(it.path, it.rawData?.toByteArray()) }
            }
            val session = WatchSession(n, socket, settings, nodes, hooks, frameLog) { establishedQueue.put(it) }
            current = session
            session.start()
        }
    }

    /** Stops accepting and shuts the live session down gracefully (CLOSE for open channels). */
    override fun close() {
        if (stopped) return
        stopped = true
        try {
            serverSocket.close()
        } catch (_: IOException) {
        }
        current?.let {
            it.shutdown("server shutdown")
            runCatching { it.closed.get(2, TimeUnit.SECONDS) }
        }
    }

    private companion object {
        /** How long a new connection waits for a still-open previous session to finish closing. Test default. */
        const val ACCEPT_GRACE_MS = 1_000L
    }
}
