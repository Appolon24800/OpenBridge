// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.bridger

import okio.ByteString.Companion.toByteString
import org.openbridge.datalayer.companion.AppIdentity
import org.openbridge.datalayer.session.KeyValueStore
import org.openbridge.datalayer.session.SeqIdStore
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** One phone notification ready for the wire: its item path and its `DataBundle` payload. */
public class BridgerItem(
    public val path: String,
    public val packageName: String,
    /** The phone notification's system key, for the log and for matching a dismissal. */
    public val key: String?,
    public val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is BridgerItem && other.path == path && other.packageName == packageName && other.payload.contentEquals(payload)

    override fun hashCode(): Int = 31 * (31 * path.hashCode() + packageName.hashCode()) + payload.contentHashCode()

    override fun toString(): String = "BridgerItem($path, ${payload.size} bytes)"
}

/**
 * Keeps the phone's notifications on the watch, as data items of Google's notification bridge.
 *
 * The watch's WearServices posts one notification for every data item under `/bridger/stream_item:` that
 * our node created, updates it when the item changes, and removes it when the item is deleted. With the
 * handshake the watch reports, in its `SyncStart`, the newest sequence id it holds of ours; whatever is
 * newer than that, and every deletion it has not seen, is sent again.
 *
 * Sources: the item format was read from both ends of the stock system on 2026-11-29 (plugin SDK `zzewl`,
 * `C0374Rq`, `K7.q`; watch `WatchNotificationBridger`, `WatchBridgedItemsController`).
 *
 * Threading: [listenerReady], [posted] and [removed] are called from any thread (the notification listener
 * in the app); the transport callbacks run on the connection's reader thread. Sends only queue frames, so
 * nothing here blocks, except the store write of [seqIds] for each item sent.
 *
 * This is a [TransportListener] that forwards every callback to [delegate] and adds its own handling of
 * `onSyncStart`, `onDataItem` and `onRpcRequest`.
 */
public class BridgerPublisher(
    /** The app the items belong to on the wire. */
    private val owner: AppIdentity,
    private val seqIds: SeqIdStore,
    /** Remembers what was sent, across app restarts. Null keeps everything in memory. */
    private val store: KeyValueStore? = null,
    private val nodeId: () -> String,
    private val delegate: TransportListener = object : TransportListener {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "openbridge-bridger-actions").apply { isDaemon = true }
    },
) : TransportListener by delegate {

    /** What the app does with what the watch asks for. Called on the publisher's action thread. */
    public interface Host {
        /** The user dismissed the notification of [dismissed] on the watch: dismiss it on the phone too. */
        public fun onDismissedByWatch(dismissed: Dismissed)

        /** The user tapped an action on the watch. Return true once the phone started it. */
        public fun onAction(request: BridgerPayloads.ActionRequest): Boolean
    }

    /** A notification the watch dismissed. [path] is its item path, [key] its phone key when the path has one. */
    public class Dismissed(public val path: String, public val packageName: String, public val id: Int, public val key: String?)

    public var host: Host? = null

    private class Entry(val path: String, var deleted: Boolean, var seq: Long, var item: BridgerItem?)

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private var loadedFor: String? = null

    /** The connection whose `SyncStart` arrived; items are only sent on such a connection. */
    @Volatile private var synced: TransportConnection? = null

    // ------------------------------------------------------------------ from the notification listener

    /**
     * The listener is connected and [items] are every notification to bridge. Notifications that were
     * bridged before and are not among them are removed on the watch; changed ones are sent again.
     */
    public fun listenerReady(items: List<BridgerItem>) {
        synchronized(lock) {
            loadLocked()
            val live = items.associateBy { it.path }
            for (entry in entries.values.toList()) {
                if (!entry.deleted && entry.path !in live) removeLocked(entry)
            }
            for (item in items) {
                val entry = entries.getOrPut(item.path) { Entry(item.path, deleted = false, seq = 0L, item = null) }
                if (entry.deleted) entry.deleted = false
                if (entry.item != item) entry.seq = 0L
                entry.item = item
            }
            flushLocked()
        }
    }

    /** A notification was posted or updated. */
    public fun posted(item: BridgerItem) {
        synchronized(lock) {
            loadLocked()
            val entry = entries.getOrPut(item.path) { Entry(item.path, deleted = false, seq = 0L, item = null) }
            if (entry.deleted) entry.deleted = false
            if (entry.item != item) entry.seq = 0L
            entry.item = item
            flushLocked()
        }
    }

    /** A notification was removed on the phone. */
    public fun removed(path: String) {
        synchronized(lock) {
            loadLocked()
            val entry = entries[path] ?: return
            if (entry.deleted) return
            removeLocked(entry)
            flushLocked()
        }
    }

    /** Forgets every notification without touching the watch. */
    public fun clear() {
        synchronized(lock) {
            entries.clear()
            loadedFor = nodeId()
            persistLocked()
        }
    }

    private fun removeLocked(entry: Entry) {
        entry.deleted = true
        entry.item = null
        entry.seq = 0L
    }

    // ------------------------------------------------------------------ transport callbacks

    override fun onSyncStart(connection: TransportConnection, syncStart: SyncStart) {
        synchronized(lock) {
            loadLocked()
            val nodeId = connection.localNodeId
            val known = syncStart.syncTable.firstOrNull { it.key == nodeId }?.value_?.takeIf { it >= 0L } ?: 0L
            val iterator = entries.values.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.seq in 1L..known) {
                    // The watch has this record. A deletion has done its job once it is there.
                    if (entry.deleted) iterator.remove()
                } else {
                    entry.seq = 0L
                }
            }
            synced = connection
            flushLocked()
        }
        delegate.onSyncStart(connection, syncStart)
    }

    override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
        synchronized(lock) { if (synced === connection) synced = null }
        delegate.onDisconnected(connection, cause)
    }

    override fun onDataItem(connection: TransportConnection, item: SetDataItem) {
        val uri = item.uri
        if (item.deleted == true && uri != null) {
            val path = BridgerPaths.pathOfUri(uri)
            val ref = path?.let(BridgerPaths::parse)
            val local = connection.localNodeId
            if (path != null && ref != null && ref.creatorNodeId == local) {
                val dismissed = synchronized(lock) {
                    loadLocked()
                    val entry = entries.remove(path)
                    persistLocked()
                    // Our own deletions are not dismissals; only a live item removed by the watch is one.
                    if (entry != null && !entry.deleted) Dismissed(path, ref.packageName, ref.id, ref.key) else null
                }
                if (dismissed != null) host?.onDismissedByWatch(dismissed)
            }
        }
        delegate.onDataItem(connection, item)
    }

    override fun onRpcRequest(connection: TransportConnection, request: Request) {
        if (request.path == BridgerPaths.RPC) {
            val parsed = BridgerPayloads.parseAction(request.rawData?.toByteArray() ?: ByteArray(0))
            if (parsed == null) {
                log("Ignoring ${BridgerPaths.RPC}: not a bridged action")
                return
            }
            val target = request.sourceNodeId ?: connection.peerNodeId
            val invocation = parsed
            executor.execute {
                val successful = runCatching { host?.onAction(invocation) ?: false }
                    .onFailure { log("Bridged action failed: $it") }
                    .getOrDefault(false)
                connection.sendRpc(
                    BridgerPaths.RESULT,
                    BridgerPayloads.actionResult(invocation, successful),
                    owner.packageName,
                    owner.signatureDigest,
                    target,
                )
            }
            return
        }
        delegate.onRpcRequest(connection, request)
    }

    // ------------------------------------------------------------------ sending and storing

    /** Sends every record that is waiting, on the synced connection. Caller holds [lock]. */
    private fun flushLocked() {
        val connection = synced ?: return
        if (!connection.isOpen) return
        val nodeId = connection.localNodeId
        for (entry in entries.values) {
            val item = entry.item
            if (entry.seq != 0L || (!entry.deleted && item == null)) continue
            val seq = seqIds.next(nodeId, connection.config.seqIds.currentSeqId(nodeId))
            connection.sendDataItem(
                SetDataItem(
                    packageName = owner.packageName,
                    uri = "wear://$nodeId${entry.path}",
                    data_ = (if (entry.deleted) ByteArray(0) else item!!.payload).toByteString(),
                    seqId = seq,
                    deleted = entry.deleted,
                    source = nodeId,
                    signatureDigest = owner.signatureDigest,
                    lastModified = clock(),
                ),
            )
            entry.seq = seq
            log(
                if (entry.deleted) "Notification removed on the watch: ${entry.path}"
                else "Notification sent to the watch: ${entry.path} (${item!!.payload.size} bytes, seq $seq)",
            )
        }
        persistLocked()
    }

    private fun loadLocked() {
        val nodeId = nodeId()
        if (loadedFor == nodeId) return
        entries.clear()
        store?.getString(recordKey(nodeId))?.lines()?.forEach { line ->
            val columns = line.split('\t')
            if (columns.size == 3) {
                val seq = columns[1].toLongOrNull() ?: return@forEach
                val deleted = when (columns[0]) {
                    "L" -> false
                    "D" -> true
                    else -> return@forEach
                }
                entries[columns[2]] = Entry(columns[2], deleted, seq, null)
            }
        }
        loadedFor = nodeId
    }

    /** Keeps the [MAX_TOMBSTONES] newest deletions, so the record cannot grow without end. */
    private fun pruneLocked() {
        var tombstones = entries.values.count { it.deleted }
        if (tombstones <= MAX_TOMBSTONES) return
        val iterator = entries.entries.iterator()
        while (tombstones > MAX_TOMBSTONES && iterator.hasNext()) {
            if (iterator.next().value.deleted) {
                iterator.remove()
                tombstones--
            }
        }
    }

    private fun persistLocked() {
        pruneLocked()
        val nodeId = nodeId()
        store?.putString(
            recordKey(nodeId),
            entries.values.joinToString("\n") { "${if (it.deleted) "D" else "L"}\t${it.seq}\t${it.path}" },
        )
    }

    private fun recordKey(nodeId: String): String = "bridger:$nodeId"

    private companion object {
        const val MAX_TOMBSTONES = 200
    }
}
