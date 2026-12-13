package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openbridge.datalayer.session.HandshakeConfig
import org.openbridge.datalayer.session.KeyValueStore
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.NodeIdentityStore
import org.openbridge.datalayer.session.NodeIds
import org.openbridge.datalayer.session.PersistedRpcSequence
import org.openbridge.datalayer.session.ReconnectPolicy
import org.openbridge.datalayer.session.SeqIdStore
import org.openbridge.transport.RpcSequence
import org.openbridge.transport.SeqIdProvider

/**
 * The developer settings: who this phone is on the data layer, the handshake values, the sequence ids
 * and the switches that change what each connection publishes. The Developer screen edits them; most
 * apply on the next connect.
 *
 * Three stores with their own files, as before: [store] is the app settings, [nodeStore] keeps the node
 * id (`cw_node`) and [seqStore] the sequence ids and the RPC generation (`openbridge_seq`, written
 * synchronously so a value is never handed out twice after a crash).
 */
class DeveloperOptions(
    private val store: SettingsStore,
    nodeStore: KeyValueStore,
    seqStore: KeyValueStore,
    private val log: LogStore,
) {
    /** Sequence ids of the data items this node publishes; advertised for the node in our `SyncStart`. */
    val seqIds: SeqIdStore = SeqIdStore(seqStore)

    /**
     * The generation and request ids of our RPCs, one per process. The stock watch drops an id below the
     * one it waits for, so a connection must not count from 1 again under a generation it has seen.
     */
    val rpcSequence: RpcSequence = PersistedRpcSequence(seqStore)

    private val identityStore = NodeIdentityStore(
        nodeStore,
        onMigrated = { old, new -> log.info("Node id migrated from non-hex \"$old\" to $new") },
    )

    private val _identity = MutableStateFlow(identityStore.load())
    val identity: StateFlow<NodeIdentity> = _identity.asStateFlow()

    private val _handshake = MutableStateFlow(loadHandshake(store))
    val handshake: StateFlow<HandshakeConfig> = _handshake.asStateFlow()

    private val _seqIdStart = MutableStateFlow(store.getString(KEY_SEQ_ID_START)?.toLongOrNull() ?: 0L)
    val seqIdStart: StateFlow<Long> = _seqIdStart.asStateFlow()

    /** Per-node sync positions ("node=seq,node=seq"), so a reused node id never rewinds the watch's table. */
    val seqOverrides: Map<String, Long> = parseSeqOverrides(store.getString(KEY_SEQ_OVERRIDES))

    /** Whether each session advertises the Samsung plugin identity (docs/samsung/companion-identity.md). */
    private val _companionIdentity = MutableStateFlow(store.getBoolean(KEY_COMPANION_IDENTITY, true))
    val companionIdentity: StateFlow<Boolean> = _companionIdentity.asStateFlow()

    /**
     * Whether each connection sends the opening burst of the stock plugin, which tells the watch the
     * name of this phone (docs/samsung/companion-identity.md, section 8).
     */
    private val _pluginHandshake = MutableStateFlow(store.getBoolean(KEY_PLUGIN_HANDSHAKE, true))
    val pluginHandshake: StateFlow<Boolean> = _pluginHandshake.asStateFlow()

    /** The name the watch shows for this phone. Empty means the model of the phone ([phoneNameOnWatch]). */
    private val _phoneName = MutableStateFlow(store.getString(KEY_PHONE_NAME).orEmpty())
    val phoneName: StateFlow<String> = _phoneName.asStateFlow()

    /** End a session whose first reconnect fails, instead of retrying with backoff. Off by default. */
    private val _singleAttempt = MutableStateFlow(store.getString(KEY_HS_SINGLE_ATTEMPT)?.toBooleanStrictOrNull() == true)
    val singleAttempt: StateFlow<Boolean> = _singleAttempt.asStateFlow()

    /** The accounts entered for the last phone-switching connect, one per line. Prefills the next dialog. */
    private val _lastTransferAccounts = MutableStateFlow(store.getString(KEY_LAST_TRANSFER_ACCOUNTS).orEmpty())
    val lastTransferAccounts: StateFlow<String> = _lastTransferAccounts.asStateFlow()

    /**
     * Whether every frame goes to the app log and to a CSV file per session under files/sessions, in
     * the testserver dump format. Off by default since 2026-12-13: decoding each frame and flushing it to
     * disk ran on every message of every session, for a debugging aid. The key is new, so builds that had
     * it on by default start with it off.
     */
    private val _frameDumps = MutableStateFlow(store.getBoolean(KEY_FRAME_DUMPS, false))
    val frameDumps: StateFlow<Boolean> = _frameDumps.asStateFlow()

    /** Whether the user unlocked the Developer screen (seven taps on the version line). Kept. */
    private val _developerMode = MutableStateFlow(store.getBoolean(KEY_DEVELOPER_MODE, false))
    val developerMode: StateFlow<Boolean> = _developerMode.asStateFlow()

    fun unlockDeveloper() {
        _developerMode.value = true
        store.putBoolean(KEY_DEVELOPER_MODE, true)
    }

    /**
     * The sequence id a connection advertises for a node in its `SyncStart`: the configured override,
     * else the last id handed out, else the configured start value.
     */
    fun seqIdProvider(): SeqIdProvider = SeqIdProvider { nodeId ->
        // A published record raises the stored id above the configured start; the stored value then wins.
        seqOverrides[nodeId] ?: seqIds.current(nodeId).takeIf { it > 0 } ?: _seqIdStart.value
    }

    /** The reconnect backoff of the session: with backoff up to a minute, or a single try with the single-attempt switch. */
    fun reconnectPolicy(): ReconnectPolicy =
        if (_singleAttempt.value) ReconnectPolicy(maxAttempts = 1) else ReconnectPolicy()

    fun updateIdentity(identity: NodeIdentity) {
        _identity.value = identityStore.save(identity)
        log.info("Identity saved: node ${identity.nodeId} \"${identity.name}\" (applies on next connect)")
    }

    /** Forgets the node id and generates a new one of [hexLength] hex chars. Returns the new identity. */
    fun regenerateNodeId(hexLength: Int = NodeIds.DEFAULT_HEX_LENGTH): NodeIdentity {
        _identity.value = identityStore.regenerateNodeId(hexLength)
        log.info("New node id ${_identity.value.nodeId} (applies on next connect)")
        return _identity.value
    }

    fun updateSeqIdStart(value: Long) {
        _seqIdStart.value = value
        store.putString(KEY_SEQ_ID_START, value.toString())
        log.info("Sync-table seq-id start set to $value (applies on next connect)")
    }

    fun updateHandshake(config: HandshakeConfig) {
        _handshake.value = config
        saveHandshake(store, config)
        log.info("Handshake config saved: $config (applies on next connect)")
    }

    /** Advertise the Samsung plugin identity on the next connection (each connection publishes once). */
    fun setCompanionIdentity(enabled: Boolean) {
        _companionIdentity.value = enabled
        store.putBoolean(KEY_COMPANION_IDENTITY, enabled)
        log.info("Samsung companion identity ${if (enabled) "enabled" else "disabled"} (applies on next connect)")
    }

    fun setSingleAttempt(enabled: Boolean) {
        _singleAttempt.value = enabled
        store.putString(KEY_HS_SINGLE_ATTEMPT, enabled.toString())
        log.info(if (enabled) "A session ends after its first failed reconnect" else "A session reconnects with backoff")
    }

    /** Send the opening burst of the stock plugin on the next connection (each connection sends it once). */
    fun setPluginHandshake(enabled: Boolean) {
        _pluginHandshake.value = enabled
        store.putBoolean(KEY_PLUGIN_HANDSHAKE, enabled)
        log.info("Plugin handshake ${if (enabled) "enabled" else "disabled"} (applies on next connect)")
    }

    /** The name the watch shows for this phone. A blank name means the model of the phone. Applies on the next connect. */
    fun setPhoneName(name: String) {
        _phoneName.value = name.trim()
        store.putString(KEY_PHONE_NAME, _phoneName.value)
        log.info("Phone name on the watch: ${_phoneName.value.ifEmpty { "the model of the phone" }} (applies on next connect)")
    }

    /** The name the burst tells the watch: the setting, else the [model] of the phone (`Build.MODEL`). */
    fun phoneNameOnWatch(model: String): String = _phoneName.value.ifEmpty { model }

    fun setLastTransferAccounts(accounts: Set<String>) {
        _lastTransferAccounts.value = accounts.joinToString("\n")
        store.putString(KEY_LAST_TRANSFER_ACCOUNTS, _lastTransferAccounts.value)
    }

    fun setFrameDumps(enabled: Boolean) {
        _frameDumps.value = enabled
        store.putBoolean(KEY_FRAME_DUMPS, enabled)
    }
}

/** Reads the handshake overrides. A missing or empty value leaves the field at its default. */
internal fun loadHandshake(store: SettingsStore): HandshakeConfig {
    val defaults = HandshakeConfig()
    fun intOrDefault(key: String, default: Int?): Int? {
        val raw = store.getString(key) ?: return default
        return if (raw.isEmpty()) null else raw.toIntOrNull() ?: default
    }
    fun longOrDefault(key: String, default: Long?): Long? {
        val raw = store.getString(key) ?: return default
        return if (raw.isEmpty()) null else raw.toLongOrNull() ?: default
    }
    fun boolOrDefault(key: String, default: Boolean): Boolean = store.getString(key)?.toBooleanStrictOrNull() ?: default
    val timeout = store.getString(KEY_HS_TIMEOUT)
    return runCatching {
        defaults.copy(
            syncStartVersion = intOrDefault(KEY_HS_SYNC_VERSION, defaults.syncStartVersion) ?: defaults.syncStartVersion,
            unknown4 = intOrDefault(KEY_HS_UNKNOWN4, defaults.unknown4),
            peerVersion = intOrDefault(KEY_HS_PEER_VERSION, defaults.peerVersion),
            peerMinimumVersion = intOrDefault(KEY_HS_PEER_MIN_VERSION, defaults.peerMinimumVersion),
            sendConnectFirst = boolOrDefault(KEY_HS_SEND_CONNECT_FIRST, defaults.sendConnectFirst),
            isMigrating = boolOrDefault(KEY_HS_IS_MIGRATING, defaults.isMigrating),
            sendSyncStart = boolOrDefault(KEY_HS_SEND_SYNC_START, defaults.sendSyncStart),
            heartbeatAfterHandshake = boolOrDefault(KEY_HS_HEARTBEAT_AFTER_HANDSHAKE, defaults.heartbeatAfterHandshake),
            cloudSeqId = longOrDefault(KEY_HS_CLOUD_SEQ_ID, defaults.cloudSeqId),
            heartbeatAfterRpc = boolOrDefault(KEY_HS_HEARTBEAT_AFTER_RPC, defaults.heartbeatAfterRpc),
            heartbeatIntervalMillis = longOrDefault(KEY_HS_HEARTBEAT_MS, defaults.heartbeatIntervalMillis),
            peerTimeoutMillis = longOrDefault(KEY_HS_PEER_TIMEOUT_MS, defaults.peerTimeoutMillis),
            rpcGeneration = intOrDefault(KEY_HS_RPC_GENERATION, defaults.rpcGeneration) ?: defaults.rpcGeneration,
            maxOutboundPieceSize = intOrDefault(KEY_HS_MAX_PIECE, defaults.maxOutboundPieceSize),
            handshakeTimeoutMillis = when {
                timeout == null -> defaults.handshakeTimeoutMillis
                timeout.isEmpty() -> null
                else -> timeout.toLongOrNull()?.takeIf { it > 0 } ?: defaults.handshakeTimeoutMillis
            },
        )
    }.getOrDefault(defaults)
}

/** Writes every field of [config]. `null` is an empty value, so the field returns to its default when read back. */
internal fun saveHandshake(store: SettingsStore, config: HandshakeConfig) {
    store.putString(KEY_HS_SYNC_VERSION, config.syncStartVersion.toString())
    store.putString(KEY_HS_UNKNOWN4, config.unknown4?.toString() ?: "")
    store.putString(KEY_HS_PEER_VERSION, config.peerVersion?.toString() ?: "")
    store.putString(KEY_HS_PEER_MIN_VERSION, config.peerMinimumVersion?.toString() ?: "")
    store.putString(KEY_HS_SEND_CONNECT_FIRST, config.sendConnectFirst.toString())
    store.putString(KEY_HS_IS_MIGRATING, config.isMigrating.toString())
    store.putString(KEY_HS_SEND_SYNC_START, config.sendSyncStart.toString())
    store.putString(KEY_HS_HEARTBEAT_AFTER_HANDSHAKE, config.heartbeatAfterHandshake.toString())
    store.putString(KEY_HS_CLOUD_SEQ_ID, config.cloudSeqId?.toString() ?: "")
    store.putString(KEY_HS_HEARTBEAT_AFTER_RPC, config.heartbeatAfterRpc.toString())
    store.putString(KEY_HS_HEARTBEAT_MS, config.heartbeatIntervalMillis?.toString() ?: "")
    store.putString(KEY_HS_PEER_TIMEOUT_MS, config.peerTimeoutMillis?.toString() ?: "")
    store.putString(KEY_HS_RPC_GENERATION, config.rpcGeneration.toString())
    store.putString(KEY_HS_MAX_PIECE, config.maxOutboundPieceSize?.toString() ?: "")
    store.putString(KEY_HS_TIMEOUT, config.handshakeTimeoutMillis?.toString() ?: "")
}

/** "node=seq,node=seq". Bad entries are dropped. */
internal fun parseSeqOverrides(text: String?): Map<String, Long> =
    text.orEmpty().split(',').mapNotNull { entry ->
        val parts = entry.trim().split('=')
        val seq = parts.getOrNull(1)?.toLongOrNull()
        if (parts.size == 2 && parts[0].isNotEmpty() && seq != null && seq >= 0) parts[0] to seq else null
    }.toMap()

/** The keys in the app settings file. The names are the ones the first builds stored, so their values carry over. */
private const val KEY_SEQ_ID_START = "sync_seq_id_start"
private const val KEY_SEQ_OVERRIDES = "seq_overrides"
private const val KEY_COMPANION_IDENTITY = "companion_identity"
private const val KEY_PLUGIN_HANDSHAKE = "plugin_handshake"
private const val KEY_PHONE_NAME = "phone_name"
private const val KEY_HS_SINGLE_ATTEMPT = "hs_single_attempt"
private const val KEY_LAST_TRANSFER_ACCOUNTS = "last_transfer_accounts"
private const val KEY_FRAME_DUMPS = "frame_log"
private const val KEY_DEVELOPER_MODE = "developer_mode"
private const val KEY_HS_SYNC_VERSION = "hs_sync_start_version"
private const val KEY_HS_UNKNOWN4 = "hs_unknown4"
private const val KEY_HS_PEER_VERSION = "hs_peer_version"
private const val KEY_HS_PEER_MIN_VERSION = "hs_peer_min_version"
private const val KEY_HS_SEND_CONNECT_FIRST = "hs_send_connect_first"
private const val KEY_HS_IS_MIGRATING = "hs_is_migrating"
private const val KEY_HS_SEND_SYNC_START = "hs_send_sync_start"
private const val KEY_HS_HEARTBEAT_AFTER_HANDSHAKE = "hs_heartbeat_after_handshake"
private const val KEY_HS_CLOUD_SEQ_ID = "hs_cloud_seq_id"
private const val KEY_HS_HEARTBEAT_AFTER_RPC = "hs_heartbeat_after_rpc"
private const val KEY_HS_HEARTBEAT_MS = "hs_heartbeat_interval_ms"
private const val KEY_HS_PEER_TIMEOUT_MS = "hs_peer_timeout_ms"
private const val KEY_HS_RPC_GENERATION = "hs_rpc_generation"
private const val KEY_HS_MAX_PIECE = "hs_max_outbound_piece"
private const val KEY_HS_TIMEOUT = "hs_handshake_timeout_ms"
