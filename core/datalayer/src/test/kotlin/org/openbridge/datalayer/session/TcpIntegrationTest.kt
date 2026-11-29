package org.openbridge.datalayer.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.openbridge.transport.ConnectionFactory
import org.openbridge.transport.ConnectionRole
import org.openbridge.transport.TcpConnectionServer
import org.openbridge.transport.TransportConfig
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableConnection
import org.openbridge.transport.proto.Request
import java.io.File
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * End-to-end over real TCP sockets through [TcpStreamPairFactory] (the app's DEV-TCP transport):
 * 1. against the S1.3 fake watch started as a separate process (`testserver --scenario echo`);
 * 2. against core/transport's own [TcpConnectionServer] in watch role (always runs, no external process).
 */
class TcpIntegrationTest {
    private class RpcCollector : TransportListener {
        val rpcs = LinkedBlockingQueue<Request>()
        val heartbeats = LinkedBlockingQueue<Unit>()
        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcs += request
        }
        override fun onHeartbeat(connection: TransportConnection) {
            heartbeats += Unit
        }
    }

    @Test
    fun helloEchoRoundTrip_againstTestserverProcess() {
        val bin = System.getProperty("openbridge.testserver.bin")?.let(::File)
        assumeTrue(
            "testserver not installed ($bin); run `cd testserver && ./gradlew --no-daemon installDist`",
            bin != null && bin.canExecute(),
        )
        val pb = ProcessBuilder(
            bin!!.absolutePath, "--scenario", "echo", "--port", "0", "--no-dump",
            "--heartbeat-ms", "0", "--duration-ms", "60000",
        ).redirectErrorStream(true)
        // Memory-tight host: a small heap for the fake watch JVM.
        pb.environment()["JAVA_OPTS"] = "-Xmx96m -XX:+UseSerialGC -XX:TieredStopAtLevel=1"
        val process = pb.start()
        val output = Collections.synchronizedList(mutableListOf<String>())
        fun dump() = synchronized(output) { output.joinToString("\n") }
        val port = LinkedBlockingQueue<Int>()
        val pump = Thread {
            process.inputStream.bufferedReader().forEachLine { line ->
                output += line
                Regex("""listening on .*:(\d+) as node""").find(line)?.let { port += it.groupValues[1].toInt() }
            }
        }.apply { isDaemon = true; start() }
        val manager = SessionManager({ testIdentity() }, listener = RpcCollector().also { collector = it }, reconnect = ReconnectPolicy.NONE)
        try {
            val p = port.poll(30, TimeUnit.SECONDS) ?: throw AssertionError("testserver did not start:\n${dump()}")
            assertTrue(manager.connect(TcpStreamPairFactory("127.0.0.1", p)))
            val connected = awaitState(manager, timeoutMs = 15_000) { it is SessionState.Connected || it is SessionState.Failed }
            assertTrue("$connected\n${dump()}", connected is SessionState.Connected)
            val sent = manager.connection!!.sendRpc("/openbridge/echo", "ping".toByteArray(), "org.openbridge", null)
            sent.written.get(5, TimeUnit.SECONDS)
            val reply = collector.rpcs.poll(10, TimeUnit.SECONDS)
            assertNotNull("no echo reply; server output:\n${dump()}", reply)
            assertEquals("/openbridge/echo", reply!!.path)
            assertEquals("openbridge-echo", reply.rawData?.utf8())
            // The fake watch answers our RPC with a heartbeat (microG behaviour).
            assertNotNull(collector.heartbeats.poll(5, TimeUnit.SECONDS))
            manager.disconnect()
            assertEquals(SessionState.Idle, manager.state.value)
        } finally {
            manager.disconnect(awaitMillis = 0)
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            pump.join(2_000)
        }
        // The pump thread may still be draining the dead process's output: snapshot under its monitor.
        val lines = synchronized(output) { output.toList() }
        assertTrue(lines.joinToString("\n"), lines.any { it.contains("echo: replied on '/openbridge/echo'") })
    }

    private lateinit var collector: RpcCollector

    @Test
    fun helloEchoRoundTrip_againstTransportTcpServer() {
        val server = TcpConnectionServer(
            ConnectionFactory { socket ->
                WearableConnection.overSocket(
                    socket,
                    TransportConfig(role = ConnectionRole.WATCH, localConnect = TransportConfig.microgConnect("77a7c400", "TcpWatch")),
                    object : TransportListener {
                        override fun onRpcRequest(connection: TransportConnection, request: Request) {
                            connection.sendRpc(request.path!!, "openbridge-echo".toByteArray(), request.packageName ?: "", null)
                        }
                    },
                )
            },
        ).start()
        val rpc = RpcCollector()
        val frames = Collections.synchronizedList(mutableListOf<FrameEvent>())
        val manager = SessionManager({ testIdentity() }, listener = rpc)
        manager.addFrameListener { frames += it }
        try {
            manager.connect(TcpStreamPairFactory("127.0.0.1", server.localPort))
            val c = awaitState(manager) { it is SessionState.Connected } as SessionState.Connected
            assertEquals("77a7c400", c.peerNodeId)
            assertEquals("TCP 127.0.0.1:${server.localPort}", c.target)
            manager.connection!!.sendRpc("/openbridge/echo", "ping".toByteArray(), "org.openbridge", null)
            val reply = rpc.rpcs.poll(5, TimeUnit.SECONDS)
            assertNotNull(reply)
            assertEquals("/openbridge/echo", reply!!.path)
            assertTrue(synchronized(frames) { frames.any { it.direction == FrameDirection.RX && it.describe().contains("rpcRequest=") } })

            // Server-side drop -> reconnect over a fresh TCP socket.
            server.connections.forEach { it.close() }
            awaitState(manager) { it is SessionState.Reconnecting }
            val c2 = awaitState(manager) { it is SessionState.Connected } as SessionState.Connected
            assertTrue(c2.session > c.session)
        } finally {
            manager.disconnect()
            server.close()
        }
        assertEquals(SessionState.Idle, manager.state.value)
    }
}
