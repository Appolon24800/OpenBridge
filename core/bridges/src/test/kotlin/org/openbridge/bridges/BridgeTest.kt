package org.openbridge.bridges

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.ReconnectPolicy
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.TcpStreamPairFactory
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.Request
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class BridgeTest {
    @Test
    fun notificationDeduplicatesSevenHzRepostsAndSendsContentChanges() {
        val sent = FakeSession()
        val bridge = NotificationBridge(sent, "org.openbridge", minSendIntervalMillis = 0)
        bridge.start()
        try {
            repeat(14) {
                bridge.onPosted(NotificationEvent("com.player", "player", title = "Song", text = "10s"))
            }
            bridge.onPosted(NotificationEvent("com.player", "player", title = "Song", text = "11s"))
            assertEquals(2, sent.payloads.size)
        } finally {
            bridge.close()
        }
    }

    @Test
    fun skipsOngoingAndNoClearNotifications() {
        val sent = FakeSession()
        val bridge = NotificationBridge(sent, "org.openbridge", minSendIntervalMillis = 0)
        bridge.start()
        try {
            bridge.onPosted(NotificationEvent("com.player", "ongoing", ongoing = true))
            bridge.onPosted(NotificationEvent("com.player", "sticky", noClear = true))
            bridge.onPosted(NotificationEvent("org.openbridge", "own"))
            assertTrue(sent.payloads.isEmpty())
        } finally {
            bridge.close()
        }
    }

    @Test
    fun removalUsesTheUidFromThePostedNotification() {
        val sent = FakeSession()
        val bridge = NotificationBridge(sent, "org.openbridge", minSendIntervalMillis = 0)
        bridge.start()
        try {
            bridge.onPosted(NotificationEvent("com.chat", "chat-key", title = "Hello"))
            bridge.onRemoved("chat-key")
            assertEquals(2, sent.payloads.size)
            val input = DataInputStream(ByteArrayInputStream(sent.payloads[1]))
            assertEquals(2, input.readUnsignedByte())
            assertEquals(1, input.readInt())
            assertEquals("chat-key", input.readUTF())
        } finally {
            bridge.close()
        }
    }

    @Test
    fun mediaStateIsDebounced() {
        val sent = FakeSession()
        val source = FakeMediaSource()
        val bridge = MediaBridge(sent, source, debounceMillis = 50)
        bridge.start()
        try {
            source.emit(FakeController(MediaState(true, title = "A")))
            source.emit(FakeController(MediaState(true, title = "B")))
            Thread.sleep(150)
            assertEquals(1, sent.payloads.size)
            val input = DataInputStream(ByteArrayInputStream(sent.payloads.single()))
            assertEquals(1, input.readUnsignedByte())
            assertEquals("B", input.readUTF())
        } finally {
            bridge.close()
        }
    }

    @Test
    fun mapsAllMediaCommands() {
        val sent = FakeSession()
        val source = FakeMediaSource()
        val controller = FakeController(MediaState.EMPTY)
        val bridge = MediaBridge(sent, source, debounceMillis = 0)
        bridge.start()
        try {
            source.emit(controller)
            listOf(
                1 to "play",
                2 to "pause",
                3 to "next",
                4 to "previous",
                5 to "key:${android.view.KeyEvent.KEYCODE_VOLUME_UP}",
                6 to "key:${android.view.KeyEvent.KEYCODE_VOLUME_DOWN}",
            ).forEach { (code, expected) ->
                bridge.onCommand(byteArrayOf(code.toByte()))
                assertEquals(expected, controller.actions.last())
            }
        } finally {
            bridge.close()
        }
    }

    @Test
    fun notificationReachesFakeWatchAndEchoReplyComesBack() {
        val bin = testserverBinary()
        assumeTrue(bin != null && bin.canExecute())
        val process = ProcessBuilder(
            bin!!.absolutePath, "--scenario", "echo", "--port", "0", "--no-dump",
            "--heartbeat-ms", "0", "--duration-ms", "60000",
        ).redirectErrorStream(true).start()
        val output = Collections.synchronizedList(mutableListOf<String>())
        val port = LinkedBlockingQueue<Int>()
        val pump = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    output += line
                    Regex("""listening on .*:(\d+) as node""").find(line)?.let { port += it.groupValues[1].toInt() }
                }
            }
        }.apply { isDaemon = true; start() }
        val replies = LinkedBlockingQueue<Request>()
        val manager = SessionManager(
            identity = { NodeIdentity("0b1d9e00", "OpenBridgeTest") },
            reconnect = ReconnectPolicy.NONE,
            listener = object : TransportListener {
                override fun onRpcRequest(connection: TransportConnection, request: Request) {
                    replies += request
                }
            },
        )
        val session = BridgeSession { path, payload ->
            manager.connection?.let {
                if (!it.isOpen) false
                else {
                    it.sendRpc(path, payload, "org.openbridge", null)
                    true
                }
            } ?: false
        }
        val bridge = NotificationBridge(session, "org.openbridge", minSendIntervalMillis = 0)
        try {
            val p = port.poll(30, TimeUnit.SECONDS) ?: error("fake watch did not start")
            assertTrue(manager.connect(TcpStreamPairFactory("127.0.0.1", p)))
            awaitConnected(manager)
            bridge.start()
            bridge.onPosted(NotificationEvent("com.example", "notification-key", title = "Hello", text = "World"))
            val reply = replies.poll(10, TimeUnit.SECONDS)
            assertEquals(BridgePaths.NOTIFICATION, reply?.path)
            assertEquals("openbridge-echo", reply?.rawData?.utf8())
        } finally {
            bridge.close()
            manager.disconnect(awaitMillis = 0)
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
            pump.join(2_000)
        }
    }

    private fun awaitConnected(manager: SessionManager) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            when (val state = manager.state.value) {
                is SessionState.Connected -> return
                is SessionState.Failed -> error("session failed: ${state.reason}")
                else -> Thread.sleep(10)
            }
        }
        error("session did not connect: ${manager.state.value}")
    }

    private fun testserverBinary(): File? {
        val relative = "testserver/build/install/testserver/bin/testserver"
        val candidates = buildList {
            System.getProperty("openbridge.testserver.bin")?.let { add(File(it)) }
            var directory = File(System.getProperty("user.dir") ?: ".")
            repeat(5) {
                add(File(directory, relative))
                directory = directory.parentFile ?: return@repeat
            }
        }
        return candidates.firstOrNull { it.isFile }
    }

    private class FakeSession : BridgeSession {
        val payloads = CopyOnWriteArrayList<ByteArray>()
        override fun send(path: String, payload: ByteArray): Boolean {
            payloads += payload
            return true
        }
    }

    private class FakeMediaSource : MediaSessionSource {
        private var listener: ((MediaControllerPort?) -> Unit)? = null
        override fun start(listener: (MediaControllerPort?) -> Unit) {
            this.listener = listener
        }
        override fun stop() {
            listener = null
        }
        fun emit(controller: MediaControllerPort?) {
            listener?.invoke(controller)
        }
    }

    private class FakeController(private val state: MediaState) : MediaControllerPort {
        val actions = mutableListOf<String>()
        override fun snapshot(): MediaState = state
        override fun play() { actions += "play" }
        override fun pause() { actions += "pause" }
        override fun next() { actions += "next" }
        override fun previous() { actions += "previous" }
        override fun dispatchMediaKey(keyCode: Int) { actions += "key:$keyCode" }
    }
}
