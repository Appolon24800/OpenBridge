package org.openbridge.testserver

import okio.ByteString
import org.microg.wearable.proto.ChannelControlRequest
import org.microg.wearable.proto.ChannelRequest
import org.microg.wearable.proto.Request
import org.microg.wearable.proto.RootMessage
import org.openbridge.testserver.l4.LoopbackFormats
import org.openbridge.testserver.scenario.ChannelsScenario
import org.openbridge.testserver.scenario.EchoScenario
import org.openbridge.testserver.scenario.FixtureScenario
import org.openbridge.testserver.scenario.MalformedScenario
import org.openbridge.testserver.scenario.ReconnectDropScenario
import org.openbridge.testserver.scenario.ReplayScenario
import org.openbridge.testserver.scenario.Scenario
import org.openbridge.testserver.scenario.ScenarioContext
import org.openbridge.testserver.scenario.ScenarioResult
import org.openbridge.testserver.server.FakeWatchServer
import org.openbridge.testserver.session.LocalIdentity
import org.openbridge.testserver.session.NodeState
import org.openbridge.testserver.session.SessionSettings
import org.openbridge.testserver.ProtocolConstants as C
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Fake watch vs. a phone built from the vendored microg/Wearable classes, over real loopback TCP. */
class EndToEndTest {
    @TempDir lateinit var tmp: File

    private fun server(scenario: Scenario, dump: File? = tmp, window: Int = 0): Pair<FakeWatchServer, ScenarioContext> {
        val config = Config(port = 0, dumpDir = dump, connectTimeoutMs = 5000, reconnectTimeoutMs = 5000, heartbeatMs = 0)
        val s = FakeWatchServer(
            "127.0.0.1", 0, SessionSettings(LocalIdentity(nodeId = "watch-e2e"), heartbeatIntervalMs = 0, channelSendWindow = window),
            NodeState("watch-e2e"), scenario, dump, scenario.name, 32,
        ).start()
        return s to ScenarioContext(s, config)
    }

    private fun runAsync(scenario: Scenario, ctx: ScenarioContext): CompletableFuture<ScenarioResult> =
        CompletableFuture.supplyAsync { scenario.run(ctx) }

    @Test
    fun `handshake and echo`() {
        val echo = EchoScenario()
        val (srv, ctx) = server(echo)
        srv.use {
            TestPhone(srv.boundPort).use { phone ->
                val connect = assertNotNull(phone.next { it.connect != null }).connect
                assertEquals("watch-e2e", connect.id)
                val sync = assertNotNull(phone.next { it.syncStart != null }).syncStart
                assertEquals(2, sync.version)
                assertEquals(listOf("cloud" to 1L, "watch-e2e" to 0L, "phone-node-1" to 0L), sync.syncTable.map { it.key to it.value })
                val session = assertNotNull(srv.awaitEstablished(5000))
                assertEquals("phone-node-1", session.peerNodeId)

                phone.send(
                    RootMessage.Builder().rpcRequest(
                        Request.Builder().requestId(1).path("/ping").packageName("org.test").targetNodeId("watch-e2e")
                            .sourceNodeId("phone-node-1").rawData(ByteString.encodeUtf8("hi")).build(),
                    ).build(),
                )
                val reply = assertNotNull(phone.next { it.rpcRequest != null }).rpcRequest
                assertEquals("/ping", reply.path)
                assertEquals(C.ECHO_PAYLOAD, reply.rawData.utf8())
                assertEquals("org.test", reply.packageName)
                assertNotNull(phone.next { it.heartbeat != null }, "heartbeat after RPC")
                ctx.requestStop()
            }
        }
        val dumps = tmp.listFiles()!!.filter { it.name.endsWith(".frames.csv") }
        val lines = dumps.single().readLines()
        assertEquals("seq,dir,len,hex", lines.first())
        assertTrue(lines.drop(1).all { it.matches(Regex("""\d+,(TX|RX),\d+,[0-9a-f]+""")) }, lines.toString())
    }

    @Test
    fun `channels scenario streams chunks and gets ordered acks`() {
        val scenario = ChannelsScenario(totalBytes = 8 * 8192, chunkBytes = 8192, requireAcks = true)
        val (srv, ctx) = server(scenario)
        srv.use {
            TestPhone(srv.boundPort).use { phone ->
                val result = runAsync(scenario, ctx).get(20, TimeUnit.SECONDS)
                assertTrue(result.passed, "$result")
                val open = assertNotNull(phone.next { it.channelRequest?.request?.channelControlRequest != null })
                assertEquals(C.CHANNEL_TYPE_OPEN, open.channelRequest.request.channelControlRequest.type)
                val data = generateSequence { phone.next(2000) { it.channelRequest?.request?.channelDataRequest != null } }
                    .take(9).map { it.channelRequest.request.channelDataRequest }.toList()
                assertEquals((0L..7L).toList() + C.CHANNEL_FINAL_REQUEST_ID, data.map { it.header.requestId })
                assertTrue(data.last().finalMessage)
                val close = assertNotNull(phone.next { it.channelRequest?.request?.channelControlRequest != null })
                assertEquals(C.CHANNEL_TYPE_CLOSE, close.channelRequest.request.channelControlRequest.type)
            }
        }
    }

    @Test
    fun `channels with a send window complete when the phone acks, stall when it does not`() {
        val acking = ChannelsScenario(totalBytes = 6 * 8192, chunkBytes = 8192, requireAcks = true)
        val (srv, ctx) = server(acking, window = 2)
        srv.use {
            TestPhone(srv.boundPort).use { assertTrue(runAsync(acking, ctx).get(20, TimeUnit.SECONDS).passed) }
        }
        val silent = ChannelsScenario(totalBytes = 6 * 8192, chunkBytes = 8192, requireAcks = false)
        val (srv2, ctx2) = server(silent, window = 2)
        srv2.use {
            TestPhone(srv2.boundPort, ackChannelData = false).use { phone ->
                val r = runAsync(silent, ctx2).get(30, TimeUnit.SECONDS)
                assertTrue(!r.passed && "window" in r.summary, "$r")
                val sent = generateSequence { phone.next(500) { it.channelRequest?.request?.channelDataRequest != null } }.count()
                assertEquals(2, sent, "only the window's worth of frames went out")
            }
        }
    }

    @Test
    fun `phone-opened channel gets data acks and a CLOSE on shutdown`() {
        val scenario = EchoScenario()
        val (srv, _) = server(scenario)
        TestPhone(srv.boundPort).use { phone ->
            val s = assertNotNull(srv.awaitEstablished(5000))
            fun chan(cr: ChannelRequest) = RootMessage.Builder().channelRequest(
                Request.Builder().sourceNodeId("phone-node-1").targetNodeId("watch-e2e").path("/up").request(cr).build(),
            ).build()
            phone.send(chan(ChannelRequest.Builder().channelControlRequest(
                ChannelControlRequest.Builder().type(1).channelId(5L).fromChannelOperator(true).path("/up").build()).build()))
            for (rid in listOf(0L, 1L, -1L)) {
                phone.send(chan(ChannelRequest.Builder().channelDataRequest(
                    org.microg.wearable.proto.ChannelDataRequest.Builder()
                        .header(org.microg.wearable.proto.ChannelDataHeader.Builder().channelId(5L).fromChannelOperator(true).requestId(rid).build())
                        .payload(ByteString.of(*ByteArray(if (rid < 0) 0 else 100))).finalMessage(rid < 0).build()).build()))
            }
            val acks = (1..3).map { assertNotNull(phone.next { m -> m.channelRequest?.request?.channelDataAckRequest != null }).channelRequest.request.channelDataAckRequest }
            assertEquals(listOf(0L, 1L, -1L), acks.map { it.header.requestId })
            assertEquals(listOf(false, false, true), acks.map { it.finalMessage })
            srv.close()
            val close = assertNotNull(phone.next { it.channelRequest?.request?.channelControlRequest != null }).channelRequest.request.channelControlRequest
            assertEquals(C.CHANNEL_TYPE_CLOSE, close.type)
            assertEquals(5L, close.channelId)
            assertTrue(phone.disconnected.await(5, TimeUnit.SECONDS))
            assertTrue(!s.isOpen)
        }
    }

    @Test
    fun `media fixtures reach the phone in loopback format and can be replayed from the dump`() {
        val scenario = FixtureScenario.media()
        val (srv, ctx) = server(scenario)
        srv.use {
            TestPhone(srv.boundPort).use { phone ->
                val result = runAsync(scenario, ctx).get(30, TimeUnit.SECONDS)
                assertTrue(result.passed, "$result")
                val first = assertNotNull(phone.next { it.rpcRequest != null }).rpcRequest
                assertEquals(LoopbackFormats.PATH_MEDIA, first.path)
                assertEquals(true, LoopbackFormats.decodeMedia(first.rawData.toByteArray()).playing)
            }
        }
        val replay = ReplayScenario(tmp)
        val loaded = assertIs<ReplayScenario.Load.Ok>(replay.load())
        assertTrue(loaded.frames.isNotEmpty())
        val (srv2, ctx2) = server(replay, dump = null)
        srv2.use {
            TestPhone(srv2.boundPort).use { phone ->
                val result = runAsync(replay, ctx2).get(30, TimeUnit.SECONDS)
                assertTrue(result.passed, "$result")
                val replayed = assertNotNull(phone.next { it.rpcRequest != null }).rpcRequest
                assertEquals(LoopbackFormats.PATH_MEDIA, replayed.path)
            }
        }
    }

    @Test
    fun `replay of a missing directory fails gracefully`() {
        val r = ReplayScenario(File(tmp, "nope"))
        assertIs<ReplayScenario.Load.Nothing>(r.load())
        assertIs<ReplayScenario.Load.Nothing>(ReplayScenario(tmp).load())
    }

    @Test
    fun `reconnect-drop sees the phone come back and replays the sync table`() {
        val scenario = ReconnectDropScenario(drops = 1, dropAfterMs = 200, reconnectTimeoutMs = 5000)
        val (srv, ctx) = server(scenario)
        srv.use {
            val result = runAsync(scenario, ctx)
            val first = TestPhone(srv.boundPort)
            assertTrue(first.disconnected.await(10, TimeUnit.SECONDS), "watch dropped the link")
            TestPhone(srv.boundPort).use { second ->
                val sync = assertNotNull(second.next { it.syncStart != null }).syncStart
                assertEquals(1L, sync.syncTable.single { it.key == "watch-e2e" }.value, "watch seqId advanced by the marker item")
                val r = result.get(15, TimeUnit.SECONDS)
                assertTrue(r.passed, "$r")
            }
            first.close()
        }
    }

    @Test
    fun `malformed - hardened phone survives unknown field and disconnects on truncated proto`() {
        val scenario = MalformedScenario(listOf("unknown-field", "truncated-root", "oversized-length"))
        val (srv, ctx) = server(scenario)
        srv.use {
            val result = runAsync(scenario, ctx)
            val p1 = TestPhone(srv.boundPort, hardened = true)
            assertTrue(p1.disconnected.await(15, TimeUnit.SECONDS))
            val p2 = TestPhone(srv.boundPort, hardened = true) // reconnect for the next case
            val r = result.get(20, TimeUnit.SECONDS)
            assertTrue(r.passed, "$r")
            assertTrue(r.details[0].contains("SURVIVED"), r.details.toString())
            assertTrue(r.details[1].contains("DISCONNECTED"), r.details.toString())
            // vendored reader: 0x7ffffff0 > MAX_PIECE_SIZE -> IOException -> clean disconnect
            assertTrue(r.details[2].contains("DISCONNECTED"), r.details.toString())
            p1.close()
            p2.close()
        }
    }

    /**
     * Regression record of a vendored-library defect (see status/S1.3.md): the unmodified microg/Wearable read
     * loop dies on a RuntimeException from Wire and leaves the link half-open. The scenario reports it.
     */
    @Test
    fun `malformed - unmodified vendored phone is left unresponsive by a truncated proto`() {
        val scenario = MalformedScenario(listOf("truncated-root"))
        val (srv, ctx) = server(scenario)
        srv.use {
            val result = runAsync(scenario, ctx)
            TestPhone(srv.boundPort, hardened = false).use { phone ->
                val r = result.get(20, TimeUnit.SECONDS)
                assertTrue(!r.passed, "$r")
                assertTrue(r.details.single().contains("UNRESPONSIVE"), r.details.toString())
                assertEquals(1L, phone.disconnected.count, "vendored run() never reported the disconnect")
            }
        }
    }
}
