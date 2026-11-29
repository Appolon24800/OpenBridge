package org.openbridge.datalayer.health

import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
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
        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            requests += request
        }
    }

    /** The rest of the listener chain. */
    private class RecordingDelegate : TransportListener {
        val rpcPaths = LinkedBlockingQueue<String>()
        val items = LinkedBlockingQueue<SetDataItem>()
        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcPaths += request.path!!
        }

        override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
            items += item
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

    private class Rig(val sync: SamsungHealthSync, val watchListener: RecordingWatch, val delegate: RecordingDelegate, val host: RecordingHost, val capture: MutableList<HealthCapture>)

    private fun rig(enabled: Boolean = true, capability: () -> HealthCapability? = { HealthCapability.phone("0b1d9e00", "Pixel 10a") }): Rig {
        val factory = LoopbackFactory()
        val watchListener = RecordingWatch()
        val delegate = RecordingDelegate()
        val host = RecordingHost()
        val capture = java.util.Collections.synchronizedList(mutableListOf<HealthCapture>())
        val logs = mutableListOf<String>()
        val sync = SamsungHealthSync(capability = capability, delegate = delegate, enabled = { enabled }, capture = { capture += it }, log = { logs += it }).apply { this.host = host }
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

        // Both exchanges are kept, in order.
        assertEquals(listOf(Direction.IN, Direction.OUT), rig.capture.map { it.direction })
        assertEquals(listOf("message", "message"), rig.capture.map { it.carrier })
        assertEquals(listOf(WATCH_NODE, "0b1d9e00"), rig.capture.map { it.node })
        assertEquals(watchRequestCapability, String(rig.capture[0].bytes, Charsets.UTF_8))
        assertEquals(answer.rawData!!.toByteArray().toList(), rig.capture[1].bytes.toList())

        // The watch's capability is kept and handed over.
        val received = take(rig.host.capabilities)
        assertEquals("7.1.4.001", received.healthVersion)
        assertEquals("SM-R960", received.modelNumber)
        assertEquals(received.text(), rig.sync.watchCapability(WATCH_NODE)!!.text())
        assertNull(rig.sync.watchCapability("another node"))
    }

    @Test
    fun aCapabilityThatIsNotARequestGetsNoAnswer() {
        val rig = rig()
        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability.replace("REQUEST_CAPABILITY", "RESPONSE_CAPABILITY")))

        assertEquals("SM-R960", take(rig.host.capabilities).modelNumber)
        assertNull(rig.watchListener.requests.poll(500, TimeUnit.MILLISECONDS))
        assertEquals(1, awaitCaptures(rig, 1).size)
    }

    @Test
    fun aDisabledSyncRecordsTheRequestAndAnswersNothing() {
        val rig = rig(enabled = false)
        watches.last().send(watchMessage(SamsungHealth.PATH_CAPABILITY, watchRequestCapability))

        take(rig.host.capabilities)
        assertNull(rig.watchListener.requests.poll(500, TimeUnit.MILLISECONDS))
        assertEquals(listOf(Direction.IN), awaitCaptures(rig, 1).map { it.direction })
    }

    @Test
    fun aSyncMessageReachesTheHostWithItsBodyInflated() {
        val rig = rig()
        val body = "{\"data\":[" + "{\"heart_rate\":71},".repeat(400) + "{}]}"
        val envelope = "{\"message\":\"REQUEST\",\"sender\":\"wearable\",\"receiver\":\"shealth\",\"version\":5.03,\"sequence_num\":12," +
            "\"type\":\"com.samsung.shealth.heart_rate\",\"source_node\":\"$WATCH_NODE\",\"destination_node\":\"shealth\"," +
            "\"body\":\"${HealthBodies.deflate(body)}\"}"

        watches.last().send(watchMessage(SamsungHealth.PATH_MESSAGE, envelope, requestId = 3))

        val (source, received) = take(rig.host.messages)
        assertEquals(WATCH_NODE, source)
        assertEquals("REQUEST", received.message)
        assertEquals(12, received.sequence)
        assertEquals("com.samsung.shealth.heart_rate", received.type)
        assertEquals(body, received.body)
        assertEquals(71, (received.bodyJson as com.google.gson.JsonObject).getAsJsonArray("data")[0].asJsonObject.get("heart_rate").asInt)
        // Nothing goes back: a confirmation is sent once the protocol says what it is.
        assertNull(rig.watchListener.requests.poll(300, TimeUnit.MILLISECONDS))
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
        assertEquals("data_item", rig.capture.single().carrier)
        assertEquals(payload.toList(), rig.capture.single().bytes.toList())
        // The item is the sync's, so the rest of the chain does not see it.
        assertTrue(rig.delegate.items.isEmpty())
    }

    @Test
    fun anItemWithAnAssetPayloadIsKeptAndNotParsed() {
        val rig = rig()
        val payload = DataBundleWriter().putBoolean(SamsungHealth.KEY_ASSET_SUPPORTED, true).putAssetRef(SamsungHealth.KEY_ASSET, 0).build().encode()

        watches.last().send(watchItem(SamsungHealth.PATH_MESSAGE, payload, seqId = 2L))

        assertNull(rig.host.messages.poll(500, TimeUnit.MILLISECONDS))
        assertEquals("data_item", awaitCaptures(rig, 1).single().carrier)
    }

    @Test
    fun everythingElseReachesTheRestOfTheChain() {
        val rig = rig()
        val item = SetDataItem(packageName = "com.samsung.android.wcs.extension", uri = "wear://$WATCH_NODE/w_stf", data_ = "x".encodeUtf8())
        watches.last().send(watchMessage("/bridger/rpc", "{}", requestId = 4))
        watches.last().send(RootMessage(setDataItem = item))
        watches.last().send(watchItem(SamsungHealth.PATH_CAPABILITY, "not a bundle".toByteArray()))

        assertEquals("/bridger/rpc", take(rig.delegate.rpcPaths))
        assertEquals("wear://$WATCH_NODE/w_stf", take(rig.delegate.items).uri)
        assertEquals("/samsung_health/capability", awaitCaptures(rig, 1).single().path)
        assertTrue(rig.watchListener.requests.isEmpty())
    }

    private companion object {
        const val WATCH_NODE = "77a7c400"
    }
}
