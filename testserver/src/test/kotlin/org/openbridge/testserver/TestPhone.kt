package org.openbridge.testserver

import org.microg.wearable.SocketWearableConnection
import org.microg.wearable.WearableConnection
import org.microg.wearable.proto.ChannelDataAckRequest
import org.microg.wearable.proto.ChannelDataHeader
import org.microg.wearable.proto.ChannelRequest
import org.microg.wearable.proto.Connect
import org.microg.wearable.proto.Request
import org.microg.wearable.proto.Heartbeat
import org.microg.wearable.proto.RootMessage
import org.microg.wearable.proto.SyncStart
import org.microg.wearable.proto.SyncTableEntry
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A phone peer built only from the vendored microg/Wearable classes, behaving like GmsCore's MessageHandler:
 * Connect on connect, SyncStart{v2, cloud=1, own, peer} on the peer's Connect, Heartbeat after every RPC.
 */
class TestPhone(
    port: Int,
    val nodeId: String = "phone-node-1",
    private val sendSync: Boolean = true,
    private val heartbeatAfterRpc: Boolean = true,
    private val ackChannelData: Boolean = true,
    /**
     * Vendored `WearableConnection.run()` only catches IOException; Wire 1.6.1 throws RuntimeExceptions
     * (e.g. ArrayIndexOutOfBoundsException) on truncated protos, which kill the reader thread without
     * onDisconnected and leave the socket open. `hardened` wraps run() the way a fixed transport should.
     */
    private val hardened: Boolean = false,
) : AutoCloseable {
    val received = LinkedBlockingQueue<RootMessage>()
    val disconnected = CountDownLatch(1)
    private val socket = Socket("127.0.0.1", port)
    lateinit var connection: WearableConnection
        private set
    @Volatile var peerNodeId: String? = null

    private val listener = object : WearableConnection.Listener {
        override fun onConnected(connection: WearableConnection) {
            this@TestPhone.connection = connection
            write(connection, RootMessage.Builder().connect(Connect.Builder().id(nodeId).name("TestPhone").peerVersion(1).unknown4(3).build()).build())
        }

        override fun onMessage(connection: WearableConnection, message: RootMessage) {
            if (message.connect != null) {
                peerNodeId = message.connect.id
                if (sendSync) {
                    write(connection, 
                        RootMessage.Builder().syncStart(
                            SyncStart.Builder().receivedSeqId(-1L).version(2).syncTable(
                                listOf(
                                    SyncTableEntry.Builder().key("cloud").value(1L).build(),
                                    SyncTableEntry.Builder().key(nodeId).value(0L).build(),
                                    SyncTableEntry.Builder().key(message.connect.id).value(0L).build(),
                                ),
                            ).build(),
                        ).build(),
                    )
                }
            }
            if (message.rpcRequest != null && heartbeatAfterRpc) {
                write(connection, RootMessage.Builder().heartbeat(Heartbeat()).build())
            }
            val data = message.channelRequest?.request?.channelDataRequest
            if (data != null && ackChannelData) {
                val h = data.header
                write(connection, 
                    RootMessage.Builder().channelRequest(
                        Request.Builder().sourceNodeId(nodeId).targetNodeId(peerNodeId).request(
                            ChannelRequest.Builder().channelDataAckRequest(
                                ChannelDataAckRequest.Builder()
                                    .header(ChannelDataHeader.Builder().channelId(h.channelId).fromChannelOperator(false).requestId(h.requestId).build())
                                    .finalMessage(data.finalMessage).build(),
                            ).build(),
                        ).build(),
                    ).build(),
                )
            }
            received.put(message)
        }

        override fun onDisconnected() {
            // The vendored run() loop does not close the socket on a read error; the PR's
            // BluetoothConnectionThread does (finally block), so do the same here.
            runCatching { socket.close() }
            disconnected.countDown()
        }
    }

    init {
        val conn = SocketWearableConnection(socket, listener)
        val body = if (!hardened) conn else Runnable {
            try {
                conn.run()
            } catch (t: Throwable) {
                runCatching { socket.close() }
                disconnected.countDown()
            }
        }
        Thread(body, "test-phone").apply { isDaemon = true }.start()
    }

    fun send(message: RootMessage) = write(connection, message)

    private fun write(c: WearableConnection, m: RootMessage) = synchronized(this) { c.writeMessage(m) }

    /** Next received message matching [predicate] (others are discarded); null on timeout. */
    fun next(timeoutMs: Long = 5000, predicate: (RootMessage) -> Boolean): RootMessage? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return null
            val m = received.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (predicate(m)) return m
        }
    }

    override fun close() {
        socket.close()
    }
}
