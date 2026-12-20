package org.openbridge.datalayer.health

import com.google.gson.JsonParser
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.bridger.DataBundleWriter
import org.openbridge.datalayer.health.HealthCapture.Direction
import org.openbridge.datalayer.session.LoopbackFactory
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.StreamPair
import org.openbridge.datalayer.session.awaitState
import org.openbridge.datalayer.session.startWatch
import org.openbridge.datalayer.session.testIdentity
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableConnection
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetDataItem
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** OpenBridge as the phone, the loopback link as the watch's Samsung Health. */
class SamsungHealthSyncTest {
    private val managers = mutableListOf<SessionManager>()
    private val watches = mutableListOf<WearableConnection>()

    @After
    fun tearDown() {
        managers.forEach { it.disconnect(awaitMillis = 3_000) }
        watches.forEach { it.close() }
    }

    /** What the phone sent, as the watch receives it. */
    private class RecordingWatch : TransportListener {
        val requests = LinkedBlockingQueue<Request>()

        /** The channels the phone opened, and the data that came on the watch's channels. */
        val channels = LinkedBlockingQueue<String>()

        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            requests += request
        }
    }

    /** The rest of the listener chain. */
    private class RecordingDelegate : TransportListener {
        val rpcPaths = LinkedBlockingQueue<String>()
        val items = LinkedBlockingQueue<SetDataItem>()
        val channels = LinkedBlockingQueue<String>()
        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcPaths += request.path!!
        }

        override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
            items += item
        }

        override fun onChannelOpened(channel: org.openbridge.transport.WearableChannel) {
            channels += channel.path
        }
    }

    private class RecordingHost : SamsungHealthSync.Host {
        val messages = LinkedBlockingQueue<Pair<String?, HealthEnvelope>>()
        val capabilities = LinkedBlockingQueue<HealthCapability>()
        override fun onMessage(connection: TransportConnection, source: String?, envelope: HealthEnvelope) {
            messages += source to envelope
        }

        override fun onCapability(connection: TransportConnection, source: String?, capability: HealthCapability) {
            capabilities += capability
        }
    }

    private class Rig(
        val sync: SamsungHealthSync,
        val watchListener: RecordingWatch,
        val delegate: RecordingDelegate,
        val host: RecordingHost,
        val capture: MutableList<HealthCapture>,
    )

    private fun rig(
        enabled: Boolean = true,
        acknowledge: Boolean = true,
        poll: Boolean = false,
        probeDelayMillis: Long = 60_000L,
        capability: () -> HealthCapability? = { HealthCapability.phone("0b1d9e00", "Pixel 10a") },
    ): Rig {
        val factory = LoopbackFactory()
        val watchListener = RecordingWatch()
        val delegate = RecordingDelegate()
        val host = RecordingHost()
        val capture = Collections.synchronizedList(mutableListOf<HealthCapture>())
        val logs = mutableListOf<String>()
        val sync = SamsungHealthSync(
            nodeId = { "0b1d9e00" },
            capability = capability,
            delegate = delegate,
            enabled = { enabled },
            acknowledge = { acknowledge },
            poll = { poll },
            capture = { capture += it },
            log = { logs += it },
            pollIntervalMillis = 100L,
            pollAttempts = 4,
            probeDelayMillis = probeDelayMillis,
        ).apply { this.host = host }
        val manager = SessionManager({ testIdentity() }, listener = sync, gracefulCloseTimeoutMillis = 2_000).also { managers += it }
        assertTrue(manager.connect(factory))
        val end: StreamPair = factory.watchEnds.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no link was opened")
        watches += startWatch(end, watchListener)
        awaitState(manager) { it is SessionState.Connected }
        return Rig(sync, watchListener, delegate, host, capture)
    }

    /** A message of the watch's Samsung Health, as `rlf.c` sends it with the message client. */
    private fun watchMessage(path: String, text: String, requestId: Int = 1) = RootMessage(
        rpcRequest = Request(
            requestId = requestId,
            packageName = SamsungHealth.WATCH.packageName,
            signatureDigest = SamsungHealth.WATCH.signatureDigest,
            unknown5 = 0,
            path = path,
            rawData = text.encodeUtf8(),
            sourceNodeId = WATCH_NODE,
        ),
    )

    /** A data item of the watch's Samsung Health, as `rlf.e` sends it with the data client. */
    private fun watchItem(path: String, payload: ByteArray, seqId: Long = 1L) = RootMessage(
        setDataItem = SetDataItem(
            packageName = SamsungHealth.WATCH.packageName,
            uri = "wear://$WATCH_NODE$path",
            data_ = payload.toByteString(),
            seqId = seqId,
            source = WATCH_NODE,
            signatureDigest = SamsungHealth.WATCH.signatureDigest,
        ),
    )

    /**
     * A request of the watch, as `gmf` and `y38` build it: one heart rate row, and [tables] for more
     * elements of the body array, each `,{"<data type>":[...]}`.
     */
    private fun watchRequest(action: String, sequence: Int, tables: String = ""): String =
        HealthEnvelope.build(
            message = "REQUEST",
            sender = SamsungHealth.WATCH_SYNC_ADDRESS,
            // The watch addresses its sync messages to the phone's address, which it took from its capability.
            receiver = SamsungHealth.SYNC_ADDRESS,
            sequence = sequence,
            sourceNode = WATCH_NODE,
            destinationNode = "com.sec.android.app.shealth",
            body = "[" +
                "{\"message_info\":[{\"action\":\"$action\"}]}," +
                "{\"device_info\":[{\"device\":\"SM-R960\",\"device_type\":10059,\"version\":4.51,\"last_sync_time\":50,\"is_last_chunk\":true}]}," +
                "{\"com.samsung.shealth.tracker.heart_rate\":[{\"datauuid\":\"a\",\"heart_rate\":72}]}" +
                "$tables]",
        ).text()

    private val watchRequestCapability = "{\"capability_type\":\"com.samsung.shealth.REQUEST_CAPABILITY\",\"sender\":\"wearable\",\"receiver\":\"shealth\"," +
        "\"model_name\":\"Galaxy Watch6 Classic\",\"model_number\":\"SM-R960\",\"wearable_health_version\":\"7.1.4.001\",\"protocol_version\":4.51," +
        "\"device_id\":\"$WATCH_NODE\",\"connection_id\":\"$WATCH_NODE\",\"bluetooth_address\":\"AA:BB\"}"

    private fun <T> take(queue: LinkedBlockingQueue<T>): T = queue.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("nothing arrived")

    /** Waits until the capture holds [count] exchanges. The list is read from another thread, so size is re-read. */
    private fun awaitCaptures(rig: Rig, count: Int): List<HealthCapture> {
        val deadline = System.currentTimeMillis() + 5_000
        while (synchronized(rig.capture) { rig.capture.size } < count && System.currentTimeMillis() < deadline) Thread.sleep(5)
        return synchronized(rig.capture) { rig.capture.toList() }
    }

    private fun decode(request: Request): HealthEnvelope = HealthEnvelope.decode(request.rawData!!.utf8())!!

    private fun body(envelope: HealthEnvelope) = JsonParser.parseString(envelope.body)

    @Test
    fun answersTheWatchSCapabilityRequestAsThePhoneSSamsungHealth() {
        val rig = rig()

        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability))

        val answer = take(rig.watchListener.requests)
        assertEquals(SamsungHealth.PATH_CAPABILITY, answer.path)
        assertEquals(WATCH_NODE, answer.targetNodeId)
        assertEquals("0b1d9e00", answer.sourceNodeId)
        assertEquals("com.sec.android.app.shealth", answer.packageName)
        assertEquals("9741a0f330dc2e8619b76a2597f308c37dbe30a2", answer.signatureDigest)
        val sent = HealthCapability.decode(answer.rawData!!.utf8())!!
        assertEquals(SamsungHealth.RESPONSE_CAPABILITY, sent.capabilityType)
        assertEquals("the phone names itself", "0b1d9e00", sent.connectionId)
        assertEquals(SamsungHealth.SYNC_ADDRESS, sent.fields.objectOf("sync_address")!!.string("common_sync"))

        // Both exchanges are kept, in order.
        val captured = awaitCaptures(rig, 2)
        assertEquals(listOf(Direction.IN, Direction.OUT), captured.map { it.direction })
        assertEquals(listOf("message", "message"), captured.map { it.carrier })
        assertEquals(listOf(WATCH_NODE, "0b1d9e00"), captured.map { it.node })
        assertEquals(watchRequestCapability, String(captured[0].bytes, Charsets.UTF_8))
        assertEquals(answer.rawData!!.toByteArray().toList(), captured[1].bytes.toList())

        // The watch's capability is kept and handed over.
        val received = take(rig.host.capabilities)
        assertEquals("7.1.4.001", received.healthVersion)
        assertEquals("SM-R960", received.modelNumber)
        assertEquals(received.text(), rig.sync.watchCapability(WATCH_NODE)!!.text())
        assertNull(rig.sync.watchCapability("another node"))
    }

    @Test
    fun aCapabilityThatIsNotARequestIsKeptAndNotAnsweredTwice() {
        val rig = rig()
        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability.replace("REQUEST_CAPABILITY", "RESPONSE_CAPABILITY")))

        assertEquals("SM-R960", take(rig.host.capabilities).modelNumber)
        // The watch connected from a capability it kept: it gets ours once, so it knows this phone.
        val ours = HealthCapability.decode(take(rig.watchListener.requests).rawData!!.utf8())!!
        assertEquals(SamsungHealth.RESPONSE_CAPABILITY, ours.capabilityType)
        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability.replace("REQUEST_CAPABILITY", "RESPONSE_CAPABILITY")))
        take(rig.host.capabilities)
        assertNull("not a second time for the same node", rig.watchListener.requests.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun withoutACapabilityRequestThePhoneAsksForTheWatchS() {
        val rig = rig(probeDelayMillis = 200L)

        val probe = take(rig.watchListener.requests)
        assertEquals(SamsungHealth.PATH_CAPABILITY, probe.path)
        assertEquals(SamsungHealth.REQUEST_CAPABILITY, HealthCapability.decode(probe.rawData!!.utf8())!!.capabilityType)
    }

    @Test
    fun aDisabledSyncRecordsTheRequestAndAnswersNothing() {
        val rig = rig(enabled = false)
        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability))

        take(rig.host.capabilities)
        assertNull(rig.watchListener.requests.poll(700, TimeUnit.MILLISECONDS))
        assertEquals(listOf(Direction.IN), awaitCaptures(rig, 1).map { it.direction })
    }

    @Test
    fun aDisabledSyncDoesNotDeliverHealthMessagesToTheHost() {
        val rig = rig(enabled = false)
        watches.last().send(watchMessage(SamsungHealth.messagePath(10001), watchRequest(SamsungHealth.ACTION_SYNC_DATA, 10001)))

        assertNull(rig.host.messages.poll(700, TimeUnit.MILLISECONDS))
        assertNull(rig.watchListener.requests.poll(700, TimeUnit.MILLISECONDS))
    }

    @Test
    fun answersEachRequestOfTheWatchWithSuccessAndTheSameSequence() {
        val rig = rig()
        watches.last().send(watchMessage(SamsungHealth.messagePath(10001), watchRequest(SamsungHealth.ACTION_REQUEST_DATA, 10001)))
        watches.last().send(watchMessage(SamsungHealth.messagePath(10002), watchRequest(SamsungHealth.ACTION_SYNC_DATA, 10002)))
        watches.last().send(watchMessage(SamsungHealth.messagePath(10003), watchRequest(SamsungHealth.ACTION_LOG_DATA, 10003), requestId = 3))

        // The host saw the chunk, rows included.
        val chunk = take(rig.host.messages).second
        val data = take(rig.host.messages).second
        assertEquals(SamsungHealth.ACTION_SYNC_DATA, HealthBodies.action(data))
        assertEquals(72, HealthBodies.tables(data.bodyJson).single().second.single().get("heart_rate").asInt)
        assertTrue(HealthBodies.isLastChunk(data.bodyJson))
        take(rig.host.messages)
        assertEquals(SamsungHealth.ACTION_REQUEST_DATA, HealthBodies.action(chunk))

        val actions = mutableListOf<String>()
        for (expected in listOf(10001, 10002, 10003)) {
            val answer = take(rig.watchListener.requests)
            assertEquals("/samsung_health/wearable_message/$expected", answer.path)
            assertEquals(WATCH_NODE, answer.targetNodeId)
            assertEquals("com.sec.android.app.shealth", answer.packageName)
            val envelope = decode(answer)
            assertEquals("RESPONSE", envelope.message)
            assertEquals(expected, envelope.sequence)
            assertEquals(SamsungHealth.SYNC_ADDRESS, envelope.sender)
            assertEquals(SamsungHealth.WATCH_SYNC_ADDRESS, envelope.receiver)
            assertEquals("0b1d9e00", envelope.sourceNode)
            assertEquals(WATCH_NODE, envelope.destinationNode)
            assertEquals("SUCCESS", HealthBodies.result(body(envelope)))
            assertEquals("the watch's last sync time goes back", 50L, HealthBodies.lastSyncTime(body(envelope)) ?: -1L)
            assertEquals("Pixel 10a", HealthBodies.device(body(envelope))!!.get("device").asString)
            actions += HealthBodies.action(body(envelope))!!
        }
        assertEquals(listOf("REQUEST_DATA", "SYNC_DATA", "LOG_DATA"), actions)
        // Each request is kept with its answer, in order.
        val captured = awaitCaptures(rig, 6)
        assertEquals(listOf(Direction.IN, Direction.OUT, Direction.IN, Direction.OUT, Direction.IN, Direction.OUT), captured.take(6).map { it.direction })
    }

    @Test
    fun withAcknowledgementOffTheRequestsReachTheHostAndGetNoAnswer() {
        val rig = rig(acknowledge = false)
        watches.last().send(watchMessage(SamsungHealth.messagePath(10001), watchRequest(SamsungHealth.ACTION_SYNC_DATA, 10001)))

        take(rig.host.messages)
        assertNull(rig.watchListener.requests.poll(700, TimeUnit.MILLISECONDS))
        val captured = awaitCaptures(rig, 1)
        assertEquals(listOf(Direction.IN), captured.map { it.direction })
        assertEquals("nothing goes back, not even to the chunk", 0, captured.count { it.direction == Direction.OUT })
    }

    @Test
    fun theStatusPollRunsUntilTheWatchAnswers() {
        val rig = rig(poll = true)
        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability))

        val first = take(rig.watchListener.requests)
        assertEquals(SamsungHealth.PATH_CAPABILITY, first.path)
        val poll = take(rig.watchListener.requests)
        assertEquals("/samsung_health/wearable_message/1", poll.path)
        val request = decode(poll)
        assertEquals("REQUEST", request.message)
        assertEquals(1, request.sequence)
        assertEquals(SamsungHealth.ACTION_CHECK_STATUS, HealthBodies.action(request))
        assertEquals(0L, HealthBodies.lastSyncTime(request.bodyJson))
        assertEquals("the phone names itself", "0b1d9e00", request.sourceNode)
        assertEquals(WATCH_NODE, request.destinationNode)
        assertEquals(SamsungHealth.WATCH_SYNC_ADDRESS, request.receiver)
        assertNotNull(rig.watchListener.requests.poll(5, TimeUnit.SECONDS))

        // The watch answers with the same sequence: the poll stops.
        watches.last().send(
            watchMessage(
                SamsungHealth.messagePath(1),
                HealthEnvelope.build(
                    message = "RESPONSE",
                    sender = SamsungHealth.WATCH_SYNC_ADDRESS,
                    receiver = SamsungHealth.SYNC_ADDRESS,
                    sequence = 1,
                    sourceNode = WATCH_NODE,
                    destinationNode = "0b1d9e00",
                    body = HealthBodies.answer(SamsungHealth.ACTION_CHECK_STATUS, SamsungHealth.RESULT_SUCCESS, "SM-R960", 0L),
                ).text(),
            ),
        )
        val deadline = System.currentTimeMillis() + 3_000
        while (!rig.sync.watchAnswered && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("the watch's answer is seen", rig.sync.watchAnswered)
        val before = rig.watchListener.requests.size
        Thread.sleep(600)
        assertEquals("no status check after the answer", before, rig.watchListener.requests.size)
        assertTrue("at least the two the test read", rig.sync.pollsSent >= 2)

        // Then this phone asks for a run: REQUEST_DATA with the time of the last chunk stored, 0 here.
        val deadline2 = System.currentTimeMillis() + 5_000
        var runRequest: Request? = null
        while (runRequest == null && System.currentTimeMillis() < deadline2) {
            val next = rig.watchListener.requests.poll(5, TimeUnit.SECONDS) ?: break
            val envelope = decode(next)
            if (envelope.message == "REQUEST" && HealthBodies.action(envelope) == SamsungHealth.ACTION_REQUEST_DATA) runRequest = next
        }
        val asked = decode(runRequest ?: throw AssertionError("no run request"))
        assertEquals(SamsungHealth.ACTION_REQUEST_DATA, HealthBodies.action(asked))
        assertEquals(0L, HealthBodies.lastSyncTime(asked.bodyJson))
        assertEquals(SamsungHealth.WATCH_SYNC_ADDRESS, asked.receiver)
        assertEquals(SamsungHealth.messagePath(asked.sequence), runRequest!!.path)
        assertTrue("after the status checks", asked.sequence > 1)
    }

    @Test
    fun theStatusPollStopsAfterItsAttempts() {
        val rig = rig(poll = true)
        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability))
        take(rig.watchListener.requests)

        val deadline = System.currentTimeMillis() + 4_000
        while (rig.sync.pollsSent < 4 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        Thread.sleep(400)
        assertEquals(4, rig.sync.pollsSent)
        assertFalse(rig.sync.watchAnswered)
        assertEquals("one status check per attempt, after the capability answer that was read", 4, rig.watchListener.requests.size)
    }

    @Test
    fun withThePollOffNoStatusCheckIsSent() {
        val rig = rig()
        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability))
        take(rig.watchListener.requests)

        assertNull(rig.watchListener.requests.poll(500, TimeUnit.MILLISECONDS))
        assertEquals(0, rig.sync.pollsSent)
    }

    @Test
    fun aChunkThatTravelsInAChannelIsReadToItsEnd() {
        val rig = rig()
        val watch = watches.last()
        val channel = watch.openChannel(SamsungHealth.messagePath(10005), SamsungHealth.WATCH.packageName, SamsungHealth.WATCH.signatureDigest)
        val text = watchRequest(SamsungHealth.ACTION_SYNC_DATA, 10005, ",{\"com.samsung.shealth.stress\":[{\"score\":30}]}")
        val bytes = text.encodeUtf8()
        channel.send(bytes.substring(0, 100).toByteArray())
        assertTrue(channel.awaitAllAcked(5, TimeUnit.SECONDS))
        channel.send(bytes.substring(100).toByteArray(), finalMessage = true)
        assertTrue(channel.awaitAllAcked(5, TimeUnit.SECONDS))
        channel.close().get(5, TimeUnit.SECONDS)

        val (_, received) = take(rig.host.messages)
        assertEquals(SamsungHealth.ACTION_SYNC_DATA, HealthBodies.action(received))
        assertEquals(30, HealthBodies.tables(received.bodyJson)[1].second.single().get("score").asInt)
        val answer = take(rig.watchListener.requests)
        assertEquals("/samsung_health/wearable_message/10005", answer.path)
        assertEquals(10005, decode(answer).sequence)
        assertEquals("channel", awaitCaptures(rig, 2).first { it.direction == Direction.IN }.carrier)
    }

    @Test
    fun aSyncMessageReachesTheHostWithItsBodyInflated() {
        val rig = rig()
        val body = "{\"data\":[" + "{\"heart_rate\":71},".repeat(400) + "{}]}"
        val envelope = "{\"message\":\"REQUEST\",\"sender\":\"wearable\",\"receiver\":\"shealth\",\"version\":5.03,\"sequence_num\":12," +
            "\"type\":\"DATA\",\"source_node\":\"$WATCH_NODE\",\"destination_node\":\"com.sec.android.app.shealth\"," +
            "\"body\":\"${HealthBodies.deflate(body)}\"}"

        watches.last().send(watchMessage(SamsungHealth.messagePath(12), envelope, requestId = 3))

        val (source, received) = take(rig.host.messages)
        assertEquals(WATCH_NODE, source)
        assertEquals("REQUEST", received.message)
        assertEquals(12, received.sequence)
        assertEquals(body, received.body)
        assertEquals(71, (received.bodyJson as com.google.gson.JsonObject).getAsJsonArray("data")[0].asJsonObject.get("heart_rate").asInt)
        // A body without an action is no request of the sync: nothing goes back.
        assertNull(rig.watchListener.requests.poll(700, TimeUnit.MILLISECONDS))

        // A request of another module of the watch's app, on the same path, is left alone too.
        watches.last().send(
            watchMessage(
                SamsungHealth.messagePath(10006),
                HealthEnvelope.build("REQUEST", "com.samsung.wear.app.shealth.wearableframework", "com.samsung.tizengear.app.shealth.pedometer", 10006, WATCH_NODE, "0b1d9e00", "{\"action\":\"wearing_status\"}").text(),
            ),
        )
        take(rig.host.messages)
        assertNull(rig.watchListener.requests.poll(700, TimeUnit.MILLISECONDS))
    }

    @Test
    fun readsThePayloadOfADataItem() {
        val rig = rig()
        val envelope = "{\"message\":\"NOTIFY\",\"sequence_num\":1,\"type\":\"com.samsung.shealth.sleep\",\"body\":\"{\\\"n\\\":1}\"}"
        val payload = DataBundleWriter().putString(SamsungHealth.KEY_PAYLOAD, envelope).putLong(SamsungHealth.KEY_TIME, 42L).build().encode()

        watches.last().send(watchItem(SamsungHealth.PATH_MESSAGE, payload))

        val (source, received) = take(rig.host.messages)
        assertEquals(WATCH_NODE, source)
        assertEquals("NOTIFY", received.message)
        assertEquals("{\"n\":1}", received.body)
        assertEquals("data_item", awaitCaptures(rig, 1).single().carrier)
        // The item is the sync's, so the rest of the chain does not see it.
        assertTrue(rig.delegate.items.isEmpty())
    }

    @Test
    fun readsACapabilityFromADataItemOfTheWatch() {
        val rig = rig()
        val payload = DataBundleWriter().putString(SamsungHealth.KEY_PAYLOAD, watchRequestCapability).build().encode()

        watches.last().send(watchItem(SamsungHealth.PATH_CAPABILITY_ITEM, payload))

        assertEquals("SM-R960", take(rig.host.capabilities).modelNumber)
        assertEquals(SamsungHealth.RESPONSE_CAPABILITY, HealthCapability.decode(take(rig.watchListener.requests).rawData!!.utf8())!!.capabilityType)
    }

    @Test
    fun anItemWithAnAssetPayloadIsKeptAndNotParsed() {
        val rig = rig()
        val payload = DataBundleWriter().putBoolean(SamsungHealth.KEY_ASSET_SUPPORTED, true).putAssetRef(SamsungHealth.KEY_ASSET, 0).build().encode()

        watches.last().send(watchItem(SamsungHealth.PATH_EXPORT, payload, seqId = 2L))

        assertNull(rig.host.messages.poll(500, TimeUnit.MILLISECONDS))
        assertEquals("data_item", awaitCaptures(rig, 1).single().carrier)
    }

    @Test
    fun everythingElseReachesTheRestOfTheChain() {
        val rig = rig()
        val item = SetDataItem(packageName = "com.samsung.android.wcs.extension", uri = "wear://$WATCH_NODE/w_stf", data_ = "x".encodeUtf8())
        watches.last().send(watchMessage("/bridger/rpc", "{}", requestId = 4))
        watches.last().send(RootMessage(setDataItem = item))
        val other = watches.last().openChannel("/openbridge/test", "org.openbridge", null)
        other.send("x".toByteArray(), finalMessage = true)
        other.close()
        watches.last().send(watchMessage(SamsungHealth.PATH_RESTRICTED_MESSAGE, "{\"a\":1}", requestId = 5))
        watches.last().send(watchItem(SamsungHealth.PATH_CAPABILITY, "not a bundle".toByteArray()))

        assertEquals("/bridger/rpc", take(rig.delegate.rpcPaths))
        assertEquals("wear://$WATCH_NODE/w_stf", take(rig.delegate.items).uri)
        assertEquals("/openbridge/test", take(rig.delegate.channels))
        assertEquals(listOf("/samsung_health/restricted_message", "/samsung_health/capability"), awaitCaptures(rig, 2).map { it.path })
        // Neither is answered: the kids mode is left alone, and an item without a payload has nothing to answer.
        assertEquals(0, awaitCaptures(rig, 2).count { it.direction == Direction.OUT })
    }

    private companion object {
        const val WATCH_NODE = "77a7c400"
    }
}
