// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.session

/**
 * Persistent sequence ids for the data items this node publishes.
 *
 * The peer keeps the newest version of each data item it holds, and "newest" means the largest `seqId`
 * for that URI and source node. So every record we send needs an id above every id we sent before, also
 * across app restarts and reconnects. [current] is the value to advertise for the node in our `SyncStart`
 * table; every new record takes [next].
 *
 * Keys are `seq_id:<nodeId>` in [store]. The app backs the store with SharedPreferences and writes it
 * synchronously, so an id is never handed out twice after a crash.
 */
public class SeqIdStore(private val store: KeyValueStore) {
    private val lock = Any()

    /**
     * Stores and returns the next id for [nodeId]: `max(current(nodeId), floor) + 1`.
     *
     * [floor] is the value the current session advertised for the node in its `SyncStart`, which can be
     * above the stored value when the operator raised the configured start value. Pass it to keep new
     * records above what the peer was told.
     */
    public fun next(nodeId: String, floor: Long = 0L): Long = synchronized(lock) {
        val value = maxOf(current(nodeId), floor)
        check(value < Long.MAX_VALUE) { "Sequence ids for node $nodeId are exhausted" }
        (value + 1).also { store.putString(key(nodeId), it.toString()) }
    }

    /** The last id handed out for [nodeId], or 0 if there was none. Never negative, even if the store was edited. */
    public fun current(nodeId: String): Long = store.getString(key(nodeId))?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L

    private companion object {
        const val PREFIX = "seq_id:"

        fun key(nodeId: String) = PREFIX + nodeId
    }
}
