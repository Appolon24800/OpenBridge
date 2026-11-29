package org.openbridge.datalayer.companion

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.session.FrameDirection
import org.openbridge.datalayer.session.FrameListener
import org.openbridge.datalayer.session.LoopbackFactory
import org.openbridge.datalayer.session.LoopbackLink
import org.openbridge.datalayer.session.MemoryKeyValueStore
import org.openbridge.datalayer.session.SeqIdStore
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.StreamPair
import org.openbridge.datalayer.session.awaitState
import org.openbridge.datalayer.session.startWatch
import org.openbridge.datalayer.session.testIdentity
import org.openbridge.transport.ConnectionRole
import org.openbridge.transport.Frame
import org.openbridge.transport.SeqIdProvider
import org.openbridge.transport.StreamFrameLink
import org.openbridge.transport.TransportConfig
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableConnection
import org.openbridge.transport.proto.MessagePiece
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CompanionAdvertiserTest {
    private val profile = CompanionProfile.SAMSUNG_WATCH6_PLUGIN
    private val managers = mutableListOf<SessionManager>()
    private val phones = mutableListOf<WearableConnection>()
    private val watches = mutableListOf<WearableConnection>()

    @After
    fun tearDown() {
        managers.forEach { it.disconnect(awaitMillis = 3_000) }
        phones.forEach { it.close() }
        watches.forEach { it.close() }
    }

    /** The watch end of a loopback link, collecting the data items the phone publishes. */
    private class RecordingWatch : TransportListener {
        val items = LinkedBlockingQueue<SetDataItem>()

        override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
            items += item
        }
    }

    @Test
    fun publishesOnceTheWatchSyncStartArrives_inTheStockOrder() {
        val factory = LoopbackFactory()
        val store = SeqIdStore(MemoryKeyValueStore())
        val lines = CopyOnWriteArrayList<String>()
        val watchListener = RecordingWatch()
        val advertiser = CompanionAdvertiser(
            profile, store,
            onRecord = { lines += it },
            clock = { 1_800_000_000_000L },
        )
        val manager = SessionManager({ testIdentity() }, listener = advertiser, gracefulCloseTimeoutMillis = 2_000).also { managers += it }
        val phoneWrites = CopyOnWriteArrayList<String>()
        manager.addFrameListener(FrameListener { e -> if (e.direction == FrameDirection.TX) phoneWrites += kind(e.payload) })
        assertTrue(manager.connect(factory))
        watchOn(factory, watchListener)
        awaitState(manager) { it is SessionState.Connected }

        val items = awaitItems(watchListener, 4)
        assertEquals("wcs capability, legacy media capability, media capability, trust", 4, items.size)
        val capability = items[0]
        assertEquals(
            "wear://0b1d9e00/capabilities/com.samsung.wearable.watch6plugin/9ca5170f381919dfe0446fcdab18b19a143b3163/wcs_extension%252Fwcs_extension_for_wearable",
            capability.uri,
        )
        assertEquals("com.google.android.gms", capability.packageName)
        assertEquals("s", capability.data_!!.utf8())
        assertEquals("0b1d9e00", capability.source)
        assertEquals(AppIdentity.GMS.signatureDigest, capability.signatureDigest)
        assertFalse(capability.deleted!!)
        assertEquals(1L, capability.seqId)
        assertEquals(1_800_000_000_000L, capability.lastModified)
        // In the order of the S21: its older media control, then the adaptive bridge (packets 1810, 1818, 1827).
        val legacy = items[1]
        assertEquals(
            "wear://0b1d9e00/capabilities/com.samsung.wearable.watch6plugin/9ca5170f381919dfe0446fcdab18b19a143b3163/w_apps_media_controller",
            legacy.uri,
        )
        assertEquals("s", legacy.data_!!.utf8())
        assertEquals("com.google.android.gms", legacy.packageName)
        assertEquals(2L, legacy.seqId)
        val media = items[2]
        assertEquals(
            "wear://0b1d9e00/capabilities/com.samsung.wearable.watch6plugin/9ca5170f381919dfe0446fcdab18b19a143b3163/adaptive_media_bridging",
            media.uri,
        )
        assertEquals("s", media.data_!!.utf8())
        assertEquals("com.google.android.gms", media.packageName)
        assertEquals(3L, media.seqId)
        assertEquals("wear://0b1d9e00/trusted_packages", items[3].uri)
        assertEquals(4L, items[3].seqId)
        assertEquals(4L, store.current("0b1d9e00"))
        // The phone writes its Connect and SyncStart first, then the records, as the S21 did.
        assertEquals(listOf("connect", "sync_start", "set_data_item", "set_data_item", "set_data_item", "set_data_item"), phoneWrites.toList())
        assertEquals(
            listOf(
                "capability wcs_extension/wcs_extension_for_wearable as com.samsung.wearable.watch6plugin (seq 1)",
                "capability w_apps_media_controller as com.samsung.wearable.watch6plugin (seq 2)",
                "capability adaptive_media_bridging as com.samsung.wearable.watch6plugin (seq 3)",
                "trusted_packages: com.samsung.wearable.watch6plugin trusts com.samsung.android.wcs.extension (seq 4)",
            ),
            lines.toList(),
        )
    }

    @Test
    fun publishesOncePerConnection() {
        val factory = LoopbackFactory()
        val watchListener = RecordingWatch()
        val advertiser = CompanionAdvertiser(profile, SeqIdStore(MemoryKeyValueStore()))
        val manager = SessionManager({ testIdentity() }, listener = advertiser, gracefulCloseTimeoutMillis = 2_000).also { managers += it }
        manager.connect(factory)
        watchOn(factory, watchListener)
        awaitState(manager) { it is SessionState.Connected }
        assertEquals(4, awaitItems(watchListener, 4).size)

        val watch = watches.last()
        watch.send(RootMessage(syncStart = syncStart()))
        watch.send(RootMessage(syncStart = syncStart()))
        Thread.sleep(200)
        assertEquals("a repeated SyncStart must not publish again", 4, watchListener.items.size)
    }

    @Test
    fun aDisabledAdvertiserPublishesNothing() {
        val factory = LoopbackFactory()
        val watchListener = RecordingWatch()
        val advertiser = CompanionAdvertiser(profile, SeqIdStore(MemoryKeyValueStore()), enabled = { false })
        val manager = SessionManager({ testIdentity() }, listener = advertiser, gracefulCloseTimeoutMillis = 2_000).also { managers += it }
        manager.connect(factory)
        watchOn(factory, watchListener)
        awaitState(manager) { it is SessionState.Connected }
        Thread.sleep(300)
        assertTrue(watchListener.items.isEmpty())
    }

    @Test
    fun sequenceIdsStayAboveTheAdvertisedValueAndGrowAcrossConnections() {
        val store = SeqIdStore(MemoryKeyValueStore())
        val advertiser = CompanionAdvertiser(profile, store, clock = { 7L })

        val first = phone(advertiser, advertised = 40L)
        assertEquals(4, advertiser.publish(first.connection).size)
        val firstItems = sentItems(first.link, 4)
        assertEquals(listOf(41L, 42L, 43L, 44L), firstItems.map { it.seqId })
        assertTrue("a second publish on the same connection is refused", advertiser.publish(first.connection).isEmpty())
        assertEquals(44L, store.current(NODE))
        first.connection.close()

        // Next session: SyncStart advertises the stored 44, so the records continue above it.
        val second = phone(advertiser, advertised = store.current(NODE))
        advertiser.publish(second.connection)
        assertEquals(listOf(45L, 46L, 47L, 48L), sentItems(second.link, 4).map { it.seqId })
    }

    private fun syncStart() = SyncStart(receivedSeqId = -1L, version = 2)

    private fun watchOn(factory: LoopbackFactory, listener: TransportListener) {
        val end: StreamPair = factory.watchEnds.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no link was opened")
        watches += startWatch(end, listener)
    }

    private fun awaitItems(watch: RecordingWatch, count: Int): List<SetDataItem> {
        val deadline = System.currentTimeMillis() + 5_000
        while (watch.items.size < count && System.currentTimeMillis() < deadline) Thread.sleep(5)
        return watch.items.toList()
    }

    private class Phone(val connection: WearableConnection, val link: StreamFrameLink)

    /** A phone-role connection with no peer, whose writes stay readable from [Phone.link]. */
    private fun phone(advertiser: CompanionAdvertiser, advertised: Long): Phone {
        val link = LoopbackLink()
        val config = TransportConfig(
            role = ConnectionRole.PHONE,
            localConnect = TransportConfig.microgConnect(nodeId = NODE, name = "OpenBridge"),
            seqIds = SeqIdProvider { advertised },
            sendConnectOnStart = false,
        )
        val connection = WearableConnection(
            StreamFrameLink(link.phone.input, link.phone.output, link.phone.closeable), config, advertiser,
        ).also { phones += it }
        connection.start()
        return Phone(connection, StreamFrameLink(link.watch.input, link.watch.output, link.watch.closeable))
    }

    /** Reads [count] frames from the watch end and returns the data items they carry. */
    private fun sentItems(link: StreamFrameLink, count: Int): List<SetDataItem> =
        (0 until count).map { root(link.readFrame()).setDataItem!! }

    private fun kind(piece: ByteArray): String {
        val root = root(Frame.Data(piece))
        return when {
            root.connect != null -> "connect"
            root.syncStart != null -> "sync_start"
            root.setDataItem != null -> "set_data_item"
            root.heartbeat != null -> "heartbeat"
            else -> "other"
        }
    }

    private fun root(frame: Frame): RootMessage {
        val bytes = (frame as Frame.Data).bytes
        return RootMessage.ADAPTER.decode(MessagePiece.ADAPTER.decode(bytes).data_!!)
    }

    private companion object {
        const val NODE = "23e5c93d"
    }
}
