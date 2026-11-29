// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.bridger

import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.companion.AppIdentity
import org.openbridge.datalayer.companion.CompanionProfile
import org.openbridge.datalayer.session.LoopbackFactory
import org.openbridge.datalayer.session.MemoryKeyValueStore
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.SeqIdStore
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.StreamPair
import org.openbridge.datalayer.session.awaitState
import org.openbridge.datalayer.session.startWatch
import org.openbridge.transport.Digests
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.SeqIdProvider
import org.openbridge.transport.TransportConfig
import org.openbridge.transport.TransportListener
import org.openbridge.transport.WearableConnection
import org.openbridge.transport.proto.AppKey
import org.openbridge.transport.proto.DataBundle
import org.openbridge.transport.proto.FetchAsset
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.SetAsset
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart
import org.openbridge.transport.proto.SyncTableEntry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The publisher against a watch-role connection: what reaches the wire, when, and what comes back from
 * the watch (a deletion, an action RPC).
 */
class BridgerPublisherTest {
    private val managers = mutableListOf<SessionManager>()
    private val watches = mutableListOf<WearableConnection>()
    private val plugin = CompanionProfile.SAMSUNG_PLUGIN

    @After
    fun tearDown() {
        managers.forEach { it.disconnect(awaitMillis = 3_000) }
        watches.forEach { it.close() }
    }

    /** The watch end of a loopback link, collecting the data items and RPCs the phone sends. */
    private class RecordingWatch : TransportListener {
        val items = LinkedBlockingQueue<SetDataItem>()
        val rpcs = LinkedBlockingQueue<Request>()
        /** The whole assets that arrived, with their digest, as the watch's Play services hands them to its store. */
        val assets = LinkedBlockingQueue<Pair<String, ByteArray>>()
        val announces = LinkedBlockingQueue<SetAsset>()

        override fun onAssetReceived(connection: TransportConnection, digest: String, data: ByteArray) {
            assets += digest to data
        }

        override fun onSetAsset(connection: TransportConnection, setAsset: SetAsset, hasAsset: Boolean) {
            announces += setAsset
        }

        override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
            items += item
        }

        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            rpcs += request
        }
    }

    private class RecordingHost : BridgerPublisher.Host {
        val dismissed = CopyOnWriteArrayList<BridgerPublisher.Dismissed>()
        val actions = CopyOnWriteArrayList<BridgerPayloads.ActionRequest>()

        override fun onDismissedByWatch(dismissed: BridgerPublisher.Dismissed) {
            this.dismissed += dismissed
        }

        override fun onAction(request: BridgerPayloads.ActionRequest): Boolean {
            actions += request
            return true
        }
    }

    private fun item(key: String, payload: String = "payload-$key", assets: List<BridgerImage> = emptyList()): BridgerItem =
        BridgerItem(BridgerPaths.item(NODE, "org.example", 1, null, key), "org.example", key, payload.toByteArray(), assets)

    private fun publisher(records: MemoryKeyValueStore, seqs: MemoryKeyValueStore = MemoryKeyValueStore()): BridgerPublisher =
        BridgerPublisher(owner = plugin, seqIds = SeqIdStore(seqs), store = records, nodeId = { NODE })

    /**
     * A session with [publisher] as the listener, connected to a fake watch that records what it gets.
     * Like the Galaxy Watch, the watch sends its `SyncStart` with the handshake; [watchKnown] is what it
     * reports holding of our records.
     */
    private fun start(
        publisher: BridgerPublisher,
        watchListener: RecordingWatch,
        watchKnown: Long = 0L,
        watchSendSyncStart: Boolean = true,
    ): Pair<SessionManager, WearableConnection> {
        val factory = LoopbackFactory()
        val manager = SessionManager(
            { NodeIdentity(nodeId = NODE, name = "OpenBridge") },
            listener = publisher,
            gracefulCloseTimeoutMillis = 2_000,
        ).also { managers += it }
        assertTrue(manager.connect(factory))
        val end: StreamPair = factory.watchEnds.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no link was opened")
        val watch = startWatch(end, watchListener, nodeId = WATCH) {
            it.copy(seqIds = SeqIdProvider { id -> if (id == NODE) watchKnown else 0L }, sendSyncStart = watchSendSyncStart)
        }.also { watches += it }
        awaitState(manager) { it is SessionState.Connected }
        return manager to watch
    }

    private fun awaitItems(watch: RecordingWatch, count: Int): List<SetDataItem> {
        val deadline = System.currentTimeMillis() + 5_000
        while (watch.items.size < count && System.currentTimeMillis() < deadline) Thread.sleep(5)
        return watch.items.toList()
    }

    private fun <T> awaitAtLeast(collection: Collection<T>, count: Int, what: String): List<T> {
        val deadline = System.currentTimeMillis() + 5_000
        while (collection.size < count && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue("timed out waiting for $what", collection.size >= count)
        return collection.toList()
    }

    /** The watch's `SyncStart`: it holds [known] of our records, or none of them. */
    private fun syncStart(known: Long? = null) = SyncStart(
        receivedSeqId = -1L,
        syncTable = if (known == null) emptyList() else listOf(SyncTableEntry(key = NODE, value_ = known)),
        version = 2,
    )

    @Test
    fun sendsAfterTheWatchSyncStart_thenRemoves() {
        val records = MemoryKeyValueStore()
        val watchListener = RecordingWatch()
        val publisher = publisher(records)
        val (manager, watch) = start(publisher, watchListener, watchSendSyncStart = false)

        val a = item("a")
        publisher.posted(a)
        Thread.sleep(200)
        assertTrue("nothing goes out before the watch's SyncStart", watchListener.items.isEmpty())

        watch.send(RootMessage(syncStart = syncStart()))
        val first = awaitItems(watchListener, 1).single()
        assertEquals("wear://$NODE${a.path}", first.uri)
        assertEquals(NODE, first.source)
        assertEquals(plugin.packageName, first.packageName)
        assertEquals(plugin.signatureDigest, first.signatureDigest)
        assertEquals(1L, first.seqId)
        assertEquals(false, first.deleted)
        assertTrue(first.data_!!.toByteArray().contentEquals(a.payload))
        assertTrue(first.lastModified!! > 0L)

        // The same notification posted again is not sent again; a change is.
        publisher.posted(a)
        publisher.posted(item("a", "changed"))
        val changed = awaitItems(watchListener, 2)[1]
        assertEquals(2L, changed.seqId)
        assertEquals("changed", changed.data_!!.utf8())

        publisher.removed(a.path)
        val removed = awaitItems(watchListener, 3)[2]
        assertEquals(true, removed.deleted)
        assertEquals(first.uri, removed.uri)
        assertEquals(3L, removed.seqId)
        assertEquals("D\t3\t${a.path}", records.getString("bridger:$NODE"))
        // Removing what is already removed, or what was never sent, sends nothing.
        publisher.removed(a.path)
        publisher.removed(BridgerPaths.item(NODE, "org.example", 2, null, "never-sent"))
        Thread.sleep(200)
        assertEquals(3, watchListener.items.size)
        manager.disconnect(awaitMillis = 3_000)
    }

    @Test
    fun afterARestartOnlyWhatTheWatchLacksIsSent() {
        val seqs = MemoryKeyValueStore()
        val records = MemoryKeyValueStore()
        val a = item("a")
        val b = item("b")

        // First run: two notifications, then b is removed on the phone.
        run {
            val watchListener = RecordingWatch()
            val publisher = publisher(records, seqs)
            val (manager, watch) = start(publisher, watchListener)
            publisher.listenerReady(listOf(a, b))
            assertEquals(listOf(1L, 2L), awaitItems(watchListener, 2).map { it.seqId })
            publisher.removed(b.path)
            assertEquals(3L, awaitItems(watchListener, 3)[2].seqId)
            manager.disconnect(awaitMillis = 3_000)
        }
        assertEquals("L\t1\t${a.path}\nD\t3\t${b.path}", records.getString("bridger:$NODE"))

        // Second run: the watch reports seq 3, so the deletion is done, and the live item is sent again
        // because its payload had to be rebuilt from the listener.
        run {
            val watchListener = RecordingWatch()
            val publisher = publisher(records, seqs)
            val (manager, watch) = start(publisher, watchListener, watchKnown = 3)
            publisher.listenerReady(listOf(a))
            val items = awaitItems(watchListener, 1)
            Thread.sleep(200)
            assertEquals(1, items.size)
            assertEquals(a.path, BridgerPaths.pathOfUri(items.single().uri!!))
            assertEquals(4L, items.single().seqId)
            assertEquals(false, items.single().deleted)
            manager.disconnect(awaitMillis = 3_000)
        }
        assertEquals("L\t4\t${a.path}", records.getString("bridger:$NODE"))

        // Third run: the watch has seq 4 and nothing changed, so nothing is sent.
        run {
            val watchListener = RecordingWatch()
            val publisher = publisher(records, seqs)
            val (manager, watch) = start(publisher, watchListener, watchKnown = 4)
            Thread.sleep(300)
            assertTrue(watchListener.items.isEmpty())
            manager.disconnect(awaitMillis = 3_000)
        }

        // Fourth run: the watch lost the item (it reports seq 2). Without a payload nothing can go out
        // yet; once the listener has it, the item follows.
        run {
            val watchListener = RecordingWatch()
            val publisher = publisher(records, seqs)
            val (manager, watch) = start(publisher, watchListener, watchKnown = 2)
            Thread.sleep(200)
            assertTrue(watchListener.items.isEmpty())
            publisher.listenerReady(listOf(a))
            assertEquals(5L, awaitItems(watchListener, 1).single().seqId)
            manager.disconnect(awaitMillis = 3_000)
        }

        // Fifth run: the watch reports nothing of ours, as it did before the first sync: everything
        // that is live goes out again.
        run {
            val watchListener = RecordingWatch()
            val publisher = publisher(records, seqs)
            val (manager, watch) = start(publisher, watchListener)
            publisher.listenerReady(listOf(a))
            assertEquals(6L, awaitItems(watchListener, 1).single().seqId)
            manager.disconnect(awaitMillis = 3_000)
        }
    }

    @Test
    fun aNotificationRemovedWhileTheAppWasAwayIsRemovedOnTheWatch() {
        val records = MemoryKeyValueStore().apply { putString("bridger:$NODE", "L\t10\t${item("gone").path}\nL\t11\t${item("kept").path}") }
        val seqs = MemoryKeyValueStore().apply { putString("seq_id:$NODE", "11") }
        val watchListener = RecordingWatch()
        val publisher = publisher(records, seqs)
        val (manager, watch) = start(publisher, watchListener, watchKnown = 11)
        publisher.listenerReady(listOf(item("kept")))
        val items = awaitItems(watchListener, 2)
        val removed = items.single { it.deleted == true }
        assertEquals("wear://$NODE${item("gone").path}", removed.uri)
        assertEquals(12L, removed.seqId)
        // The deletion record stays until a SyncStart shows the watch has it.
        assertEquals("D\t12\t${item("gone").path}\nL\t13\t${item("kept").path}", records.getString("bridger:$NODE"))
        manager.disconnect(awaitMillis = 3_000)
    }

    @Test
    fun aDeletionFromTheWatchDismissesTheNotificationOnThePhone() {
        val watchListener = RecordingWatch()
        val host = RecordingHost()
        val publisher = publisher(MemoryKeyValueStore()).also { it.host = host }
        val (manager, watch) = start(publisher, watchListener)
        val a = item("a")
        publisher.posted(a)
        awaitItems(watchListener, 1)

        // Leftovers of another phone are not ours to dismiss.
        watch.send(
            RootMessage(
                setDataItem = SetDataItem(
                    uri = "wear://b289a3f5/bridger/stream_item:b289a3f5:org.example:1:null_tag:k",
                    deleted = true,
                    seqId = 9L,
                ),
            ),
        )
        // The watch dismissed ours. It spells the path as it stores it, with every colon as %3A.
        val encoded = "wear://$NODE" + a.path.replace(":", "%3A")
        watch.send(RootMessage(setDataItem = SetDataItem(uri = encoded, deleted = true, seqId = 500L, source = WATCH)))

        awaitAtLeast(host.dismissed, 1, "the dismissal")
        Thread.sleep(100)
        val dismissed = host.dismissed.toList()
        assertEquals(dismissed.toString(), 1, dismissed.size)
        assertEquals("a", dismissed.single().key)
        assertEquals("org.example", dismissed.single().packageName)
        assertEquals(1, dismissed.single().id)

        // The item is forgotten: removing it on the phone now sends nothing.
        publisher.removed(a.path)
        Thread.sleep(200)
        assertEquals(1, watchListener.items.size)
        manager.disconnect(awaitMillis = 3_000)
    }

    @Test
    fun imagesGoBeforeTheItemOnceEachAndAgainWhenTheWatchAsks() {
        val lines = mutableListOf<String>()
        val watchListener = RecordingWatch()
        val reader = AppIdentity("com.samsung.android.wcs.extension", plugin.signatureDigest)
        val publisher = BridgerPublisher(owner = plugin, seqIds = SeqIdStore(MemoryKeyValueStore()), store = MemoryKeyValueStore(), nodeId = { NODE }, readers = listOf(reader), log = { lines += it })
        val (manager, watch) = start(publisher, watchListener)
        val logo = BridgerImage(byteArrayOf(1, 2, 3))
        val dot = BridgerImage(byteArrayOf(9))
        val logoDigest = Digests.calculateDigest(logo.bytes)
        val dotDigest = Digests.calculateDigest(dot.bytes)

        publisher.posted(item("a", assets = listOf(logo, dot)))
        val first = awaitItems(watchListener, 1).single()
        val arrived = watchListener.assets.map { it.second }.map { it.copyOf() }
        assertEquals("both images came before the item that refers to them", 2, arrived.size)
        assertTrue(arrived[0].contentEquals(logo.bytes) && arrived[1].contentEquals(dot.bytes))
        assertEquals(listOf(logoDigest, dotDigest), watchListener.assets.map { it.first })
        assertEquals(listOf("0", "1"), first.assets.map { it.key })
        assertEquals(listOf(logoDigest, dotDigest), first.assets.map { it.value_!!.digest })
        assertEquals("the third field every stock asset entry carries", listOf(4, 4), first.assets.map { it.unknown3 })
        // Play services on the watch lets an app open an asset only when its key is on it.
        val owners = listOf(plugin, reader).map { AppKey(packageName = it.packageName, signatureDigest = it.signatureDigest) }
        assertEquals(owners, watchListener.announces.poll(5, TimeUnit.SECONDS)!!.appkeys!!.appKeys)
        assertEquals(owners, watchListener.announces.poll(5, TimeUnit.SECONDS)!!.appkeys!!.appKeys)

        // The watch keeps an image it has: another item with the same one sends no asset again.
        publisher.posted(item("b", assets = listOf(logo)))
        val second = awaitItems(watchListener, 2)[1]
        assertEquals(listOf("0" to logoDigest), second.assets.map { it.key to it.value_!!.digest })
        Thread.sleep(200)
        assertEquals(2, watchListener.assets.size)

        // The watch asks for an app that was not on the asset, by digest and with its own key.
        watch.send(RootMessage(fetchAsset = FetchAsset(packageName = "com.other.reader", assetName = dotDigest, signatureDigest = "a".repeat(40))))
        assertEquals("the asking app is added to the owners", owners + AppKey(packageName = "com.other.reader", signatureDigest = "a".repeat(40)), watchListener.announces.poll(5, TimeUnit.SECONDS)!!.appkeys!!.appKeys)
        val again = awaitAtLeast(watchListener.assets, 3, "the asset again")[2]
        assertEquals(dotDigest, again.first)
        assertTrue(again.second.copyOf().contentEquals(dot.bytes))
        watch.send(RootMessage(fetchAsset = FetchAsset(packageName = WATCH, assetName = Digests.calculateDigest(byteArrayOf(7)))))
        Thread.sleep(200)
        assertEquals(3, watchListener.assets.size)
        assertTrue(lines.any { it.contains("asset ${Digests.calculateDigest(byteArrayOf(7))}, which this phone does not hold") })
        manager.disconnect(awaitMillis = 3_000)
    }

    @Test
    fun anActionRpcRunsTheHostAndIsAnswered() {
        val watchListener = RecordingWatch()
        val host = RecordingHost()
        val publisher = publisher(MemoryKeyValueStore()).also { it.host = host }
        val (manager, watch) = start(publisher, watchListener)
        val a = item("a")
        publisher.posted(a)
        awaitItems(watchListener, 1)

        val body = DataBundleWriter()
            .putString("rpc_command", "bridged_action")
            .putString("remote_stream_item_id", a.path)
            .putInt("action_index", 0)
            .putBoolean("is_wearable_action", false)
            .putString("intent_id", "a0")
            .putString("com.google.android.clockwork.actions.RpcWithCallback.invocation_id", "1f")
            .build()
            .let { DataBundle.ADAPTER.encode(it) }
        watch.send(
            RootMessage(
                rpcRequest = Request(
                    requestId = 1,
                    packageName = "org.example",
                    targetNodeId = NODE,
                    path = BridgerPaths.RPC,
                    rawData = body.toByteString(),
                    sourceNodeId = WATCH,
                ),
            ),
        )
        val result = awaitAtLeast(watchListener.rpcs, 1, "the result").single()

        assertEquals(a.path, awaitAtLeast(host.actions, 1, "the action").single().path)
        assertEquals("a0", host.actions.single().intentId)
        assertEquals(BridgerPaths.RESULT, result.path)
        assertEquals(WATCH, result.targetNodeId)
        assertEquals(
            "1f",
            DataBundles.string(
                DataBundle.ADAPTER.decode(result.rawData!!),
                "com.google.android.clockwork.actions.RpcWithCallback.invocation_id",
            ),
        )
        manager.disconnect(awaitMillis = 3_000)
    }

    @Test
    fun otherRpcsAndUnknownActionBodiesReachTheRestOfTheChainOrNowhere() {
        val rest = CopyOnWriteArrayList<String>()
        val watchListener = RecordingWatch()
        val host = RecordingHost()
        val delegate = object : TransportListener {
            override fun onRpcRequest(connection: TransportConnection, request: Request) {
                rest += request.path ?: ""
            }
        }
        val publisher = BridgerPublisher(plugin, SeqIdStore(MemoryKeyValueStore()), nodeId = { NODE }, delegate = delegate).also { it.host = host }
        val (manager, watch) = start(publisher, watchListener)
        watch.send(RootMessage(rpcRequest = Request(requestId = 1, targetNodeId = NODE, path = "/other/path", sourceNodeId = WATCH)))
        watch.send(RootMessage(rpcRequest = Request(requestId = 2, targetNodeId = NODE, path = BridgerPaths.RPC, rawData = "junk".encodeUtf8(), sourceNodeId = WATCH)))
        awaitAtLeast(rest, 1, "the other RPC")
        Thread.sleep(200)
        assertEquals(listOf("/other/path"), rest.toList())
        assertTrue(host.actions.isEmpty())
        assertTrue(watchListener.rpcs.isEmpty())
        manager.disconnect(awaitMillis = 3_000)
    }

    private companion object {
        const val NODE = "23e5c93d"
        const val WATCH = "73be8fe4"
    }
}
