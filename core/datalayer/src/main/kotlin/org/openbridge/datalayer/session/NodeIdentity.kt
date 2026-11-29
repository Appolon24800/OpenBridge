// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.session

import java.security.SecureRandom

/**
 * Who we are on the data layer: the fields of our `Connect` that identify the node.
 *
 * - [nodeId]: lowercase hex. The real Wear OS format is UNKNOWN (message-catalog.md "Node ID format");
 *   we generate [NodeIds.DEFAULT_HEX_LENGTH] hex chars and accept any non-empty hex string, so H2 can
 *   also try the original stock phone's node id.
 * - [peerAndroidId]: microG fills `Connect.peerAndroidId` from the GSF check-in Android id. A device with
 *   no Play Services has no check-in id, so the default is `0` — the same value
 *   `TransportConfig.microgConnect` uses when none is given. Override it (e.g. with the stock phone's
 *   value) if the watch turns out to check it.
 * - [networkId]: `null` means "same as [nodeId]" (microgConnect's default).
 */
public data class NodeIdentity(
    val nodeId: String,
    val name: String = DEFAULT_NAME,
    val peerAndroidId: Long = NO_ANDROID_ID,
    val networkId: String? = null,
) {
    init {
        require(NodeIds.isValid(nodeId)) { "nodeId must be a non-empty lowercase hex string, was \"$nodeId\"" }
        require(name.isNotEmpty()) { "name must not be empty" }
    }

    /** The network id actually sent. */
    val effectiveNetworkId: String get() = networkId ?: nodeId

    public companion object {
        public const val DEFAULT_NAME: String = "OpenBridge"

        /** No GSF check-in id exists without Play Services. */
        public const val NO_ANDROID_ID: Long = 0L
    }
}

/** Node id helpers. */
public object NodeIds {
    /** 8 hex chars (32 bits). Assumption; the stock format is UNKNOWN until H1/H2 captures exist. */
    public const val DEFAULT_HEX_LENGTH: Int = 8
    private const val MAX_HEX_LENGTH = 64
    private val HEX = Regex("^[0-9a-f]+$")

    public fun isValid(id: String): Boolean = id.length in 1..MAX_HEX_LENGTH && HEX.matches(id)

    /** A fresh random node id of [hexLength] lowercase hex chars. */
    public fun random(random: java.util.Random = SecureRandom(), hexLength: Int = DEFAULT_HEX_LENGTH): String {
        require(hexLength in 1..MAX_HEX_LENGTH)
        val chars = CharArray(hexLength) { "0123456789abcdef"[random.nextInt(16)] }
        return String(chars)
    }

    /** Lowercases and trims user input; returns null if it is not a valid node id. */
    public fun normalize(input: String): String? = input.trim().lowercase().takeIf(::isValid)
}

/** Minimal persistent string store, so identity persistence needs no Android imports (the app backs it with SharedPreferences). */
public interface KeyValueStore {
    public fun getString(key: String): String?
    public fun putString(key: String, value: String?)
}

/** In-memory [KeyValueStore] for tests and tools. */
public class MemoryKeyValueStore(initial: Map<String, String> = emptyMap()) : KeyValueStore {
    private val map = java.util.concurrent.ConcurrentHashMap(initial)
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

/**
 * Loads and persists the [NodeIdentity]. The node id is generated once (first [load]) and then kept, so the
 * watch sees the same node across app restarts. Keys: [KEY_NODE_ID] is microG's `ClockworkNodePreferences`
 * key (the app stores it in prefs file `cw_node`), so a later port of that class takes it over unchanged.
 *
 * A stored id that is not hex (S1.1 stored a random UUID that was never sent on the wire) is replaced by a
 * fresh hex id; [load] reports that through [onMigrated].
 */
public class NodeIdentityStore(
    private val store: KeyValueStore,
    private val random: java.util.Random = SecureRandom(),
    private val onMigrated: (old: String, new: String) -> Unit = { _, _ -> },
) {
    private val lock = Any()

    public fun load(): NodeIdentity = synchronized(lock) {
        val stored = store.getString(KEY_NODE_ID)
        val nodeId = stored?.let(NodeIds::normalize) ?: NodeIds.random(random).also { fresh ->
            store.putString(KEY_NODE_ID, fresh)
            if (stored != null) onMigrated(stored, fresh)
        }
        if (stored != null && stored != nodeId && NodeIds.normalize(stored) == nodeId) store.putString(KEY_NODE_ID, nodeId)
        NodeIdentity(
            nodeId = nodeId,
            name = store.getString(KEY_NAME)?.takeIf { it.isNotEmpty() } ?: NodeIdentity.DEFAULT_NAME,
            peerAndroidId = store.getString(KEY_PEER_ANDROID_ID)?.toLongOrNull() ?: NodeIdentity.NO_ANDROID_ID,
            networkId = store.getString(KEY_NETWORK_ID)?.takeIf { it.isNotEmpty() },
        )
    }

    /** Persists every field of [identity] (e.g. edited in the debug UI) and returns it. */
    public fun save(identity: NodeIdentity): NodeIdentity = synchronized(lock) {
        store.putString(KEY_NODE_ID, identity.nodeId)
        store.putString(KEY_NAME, identity.name)
        store.putString(KEY_PEER_ANDROID_ID, identity.peerAndroidId.toString())
        store.putString(KEY_NETWORK_ID, identity.networkId)
        identity
    }

    /** Forgets the node id and generates a new one of [hexLength] hex chars (`NODE_ID_HEX_LEN`, §2.3). */
    public fun regenerateNodeId(hexLength: Int = NodeIds.DEFAULT_HEX_LENGTH): NodeIdentity = synchronized(lock) {
        save(load().copy(nodeId = NodeIds.random(random, hexLength)))
    }

    public companion object {
        public const val KEY_NODE_ID: String = "node_id"
        public const val KEY_NAME: String = "node_name"
        public const val KEY_PEER_ANDROID_ID: String = "peer_android_id"
        public const val KEY_NETWORK_ID: String = "network_id"
    }
}
