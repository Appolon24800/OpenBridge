package org.openbridge.app.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.openbridge.app.service.ConnectionService
import org.openbridge.app.service.WatchNotificationListener
import org.openbridge.bridges.AndroidBridger
import org.openbridge.bridges.AndroidMediaSessionSource
import org.openbridge.bridges.BridgePaths
import org.openbridge.bridges.BridgeSession
import org.openbridge.bridges.LoopbackCodec
import org.openbridge.bridges.MediaBridge
import org.openbridge.bridges.NotificationBridge
import org.openbridge.datalayer.bridger.BridgerPublisher
import org.openbridge.datalayer.companion.CompanionAdvertiser
import org.openbridge.datalayer.companion.CompanionProfile
import org.openbridge.datalayer.session.CsvFrameDump
import org.openbridge.datalayer.session.FrameDirection
import org.openbridge.datalayer.session.FrameListener
import org.openbridge.datalayer.session.HandshakeConfig
import org.openbridge.datalayer.session.KeyValueStore
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.NodeIdentityStore
import org.openbridge.datalayer.session.NodeIds
import org.openbridge.datalayer.session.ReconnectPolicy
import org.openbridge.datalayer.session.SeqIdStore
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.TcpStreamPairFactory
import org.openbridge.datalayer.session.isActive
import org.openbridge.transport.SeqIdProvider
import org.openbridge.transport.TransportLogger
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportListener
import org.openbridge.transport.bt.SamsungAdvertisement
import org.openbridge.transport.proto.Request
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * App-wide state shared by the UI and the services: the [SessionManager] (one per process), transport
 * selection, node identity, handshake overrides, target device and the frame log.
 * TODO(:core:datalayer): hand the established TransportConnection to the DataLayerEngine once it exists.
 */
class BridgeController(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** DEV-TCP is available only in debug builds. */
    val devTcpAvailable: Boolean = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    // ---- log (declared first: the identity store may log a migration while loading)
    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    val log: StateFlow<List<LogEntry>> = _log.asStateFlow()
    private val logIds = AtomicLong()

    // ---- identity: prefs file cw_node, key node_id (microG ClockworkNodePreferences)
    private val identityStore = NodeIdentityStore(
        PrefsKeyValueStore(appContext.getSharedPreferences(NODE_PREFS, Context.MODE_PRIVATE)),
        onMigrated = { old, new -> log(LogKind.INFO, "Node id migrated from non-hex \"$old\" to $new") },
    )
    private val _identity = MutableStateFlow(identityStore.load())
    val identity: StateFlow<NodeIdentity> = _identity.asStateFlow()

    // ---- handshake + sync-seq overrides (§3.4 / §2.3 variables, all overridable in the debug UI)
    private val _handshake = MutableStateFlow(loadHandshake())
    val handshake: StateFlow<HandshakeConfig> = _handshake.asStateFlow()

    private val _seqIdStart = MutableStateFlow(prefs.getString(KEY_SEQ_ID_START, null)?.toLongOrNull() ?: 0L)
    val seqIdStart: StateFlow<Long> = _seqIdStart.asStateFlow()

    /** Per-node sync positions ("node=seq,node=seq"), so a reused node id never rewinds the watch's table. */
    private val seqOverrides: Map<String, Long> = parseSeqOverrides(prefs.getString(KEY_SEQ_OVERRIDES, null))

    /** Sequence ids of the data items we publish; advertised for our node in `SyncStart` and kept across restarts. */
    private val seqIdStore: SeqIdStore = SeqIdStore(
        PrefsKeyValueStore(appContext.getSharedPreferences(SEQ_PREFS, Context.MODE_PRIVATE), synchronous = true),
    )

    /** Whether each session advertises the Samsung plugin identity (docs/samsung/companion-identity.md). */
    private val _companionIdentity = MutableStateFlow(prefs.getBoolean(KEY_COMPANION_IDENTITY, true))
    val companionIdentity: StateFlow<Boolean> = _companionIdentity.asStateFlow()

    /** Whether the phone's notifications are bridged to the watch (Google's "bridger" data items). */
    private val _bridgerEnabled = MutableStateFlow(prefs.getBoolean(KEY_BRIDGER_ENABLED, true))
    val bridgerEnabled: StateFlow<Boolean> = _bridgerEnabled.asStateFlow()

    private lateinit var bridgeSession: BridgeSession
    private lateinit var notificationBridgeInternal: NotificationBridge
    private lateinit var mediaBridgeInternal: MediaBridge
    val notificationBridge: NotificationBridge get() = notificationBridgeInternal
    val mediaBridge: MediaBridge get() = mediaBridgeInternal

    /** Upper-layer RPC handling below the bridger (the loopback media command of the Dev TCP mode). */
    private val rpcDelegate = object : TransportListener {
        override fun onRpcRequest(connection: TransportConnection, request: Request) {
            when (request.path) {
                BridgePaths.MEDIA_COMMAND -> mediaBridge.onCommand(request.rawData?.toByteArray() ?: return)
            }
        }
    }

    /**
     * The phone's notifications on the watch. It is in the listener chain below the companion advertiser,
     * so it syncs after the capability records, as the stock plugin sends its items after its records.
     */
    val bridgerPublisher: BridgerPublisher = BridgerPublisher(
        owner = CompanionProfile.SAMSUNG_PLUGIN,
        seqIds = seqIdStore,
        store = PrefsKeyValueStore(appContext.getSharedPreferences(BRIDGER_PREFS, Context.MODE_PRIVATE)),
        nodeId = { _identity.value.nodeId },
        delegate = rpcDelegate,
        log = { log(LogKind.INFO, it) },
    )

    val bridger: AndroidBridger = AndroidBridger(
        context = appContext,
        publisher = bridgerPublisher,
        nodeId = { _identity.value.nodeId },
        ownPackage = appContext.packageName,
        dismiss = { key -> WatchNotificationListener.cancel(key) },
        log = { log(LogKind.INFO, it) },
    )

    // ---- session
    val session: SessionManager = SessionManager(
        identity = { _identity.value },
        handshake = _handshake.value,
        reconnect = if (prefs.getString(KEY_HS_SINGLE_ATTEMPT, null)?.toBooleanStrictOrNull() == true) {
            ReconnectPolicy(maxAttempts = 1)
        } else {
            ReconnectPolicy()
        },
        seqIds = SeqIdProvider { nodeId ->
            // A published record raises the stored id above the configured start; the stored value then wins.
            seqOverrides[nodeId] ?: seqIdStore.current(nodeId).takeIf { it > 0 } ?: _seqIdStart.value
        },
        listener = CompanionAdvertiser(
            profile = CompanionProfile.SAMSUNG_WATCH6_PLUGIN,
            seqIds = seqIdStore,
            delegate = bridgerPublisher,
            enabled = { _companionIdentity.value },
            onRecord = { record -> log(LogKind.INFO, "Companion record published: $record") },
        ),
        logger = TransportLogger { level, message, error ->
            when (level) {
                TransportLogger.Level.DEBUG -> Unit
                TransportLogger.Level.INFO -> log(LogKind.INFO, message + (error?.let { " ($it)" } ?: ""))
                TransportLogger.Level.WARN -> log(LogKind.ERROR, message + (error?.let { " ($it)" } ?: ""))
            }
        },
    )
    val sessionState: StateFlow<SessionState> = session.state

    init {
        bridgeSession = BridgeSession { path, payload ->
            if (session.state.value !is SessionState.Connected) {
                false
            } else session.connection?.let { connection ->
                if (!connection.isOpen) return@BridgeSession false
                runCatching {
                    connection.sendRpc(path, payload, appContext.packageName, null)
                    true
                }.getOrDefault(false)
            } ?: false
        }
        notificationBridgeInternal = NotificationBridge(bridgeSession, appContext.packageName, LoopbackCodec())
        mediaBridgeInternal = MediaBridge(
            bridgeSession,
            AndroidMediaSessionSource(appContext, ComponentName(appContext, WatchNotificationListener::class.java)),
            LoopbackCodec(),
        )
    }

    private val sessionsDir = File(appContext.filesDir, "sessions")
    private var dump: CsvFrameDump? = null

    // ---- transport selection
    private val _mode = MutableStateFlow(
        prefs.getString(KEY_MODE, null)?.let { runCatching { TransportMode.valueOf(it) }.getOrNull() }
            ?.takeIf { it != TransportMode.DEV_TCP || devTcpAvailable } ?: TransportMode.REAL,
    )
    val mode: StateFlow<TransportMode> = _mode.asStateFlow()

    private var proxyPreference = prefs.getBoolean(KEY_PROXY_ENABLED, true)
    private val _proxyEnabled = MutableStateFlow(_mode.value == TransportMode.REAL && proxyPreference)
    val proxyEnabled: StateFlow<Boolean> = _proxyEnabled.asStateFlow()

    private val _proxyStatus = MutableStateFlow(ProxyStatus.disabled())
    val proxyStatus: StateFlow<ProxyStatus> = _proxyStatus.asStateFlow()

    private val _transferRunning = MutableStateFlow(false)
    val transferRunning: StateFlow<Boolean> = _transferRunning.asStateFlow()

    private val _devEndpoint = MutableStateFlow(
        prefs.getString(KEY_DEV_ENDPOINT, null) ?: "${TcpStreamPairFactory.DEFAULT_HOST}:${TcpStreamPairFactory.DEFAULT_PORT}",
    )
    val devEndpoint: StateFlow<String> = _devEndpoint.asStateFlow()

    private val _target = MutableStateFlow(loadTarget())
    val target: StateFlow<TargetDevice?> = _target.asStateFlow()

    init {
        // Every frame, both directions, in the testserver's two-line console format.
        session.addFrameListener(
            FrameListener { e ->
                val kind = if (e.direction == FrameDirection.TX) LogKind.OUT else LogKind.IN
                log(kind, e.headerLine(HEX_CAP) + "\n    " + e.describe().take(DESCRIBE_CAP))
            },
        )
    }

    fun setMode(mode: TransportMode) {
        if (mode == TransportMode.DEV_TCP && !devTcpAvailable) return
        if (session.state.value.isActive || _transferRunning.value) {
            log(LogKind.INFO, "Disconnect before changing transport mode")
            return
        }
        _mode.value = mode
        _proxyEnabled.value = mode == TransportMode.REAL && proxyPreference
        prefs.edit { putString(KEY_MODE, mode.name) }
        requestProxyReconcile()
    }

    fun setProxyEnabled(enabled: Boolean) {
        if (_mode.value != TransportMode.REAL) {
            _proxyEnabled.value = false
            return
        }
        _proxyEnabled.value = enabled
        proxyPreference = enabled
        prefs.edit { putBoolean(KEY_PROXY_ENABLED, enabled) }
        requestProxyReconcile()
    }

    fun updateProxyStatus(status: ProxyStatus) {
        _proxyStatus.value = status
    }

    /** Advertise the Samsung plugin identity on the next connection (each connection publishes once). */
    fun setCompanionIdentity(enabled: Boolean) {
        _companionIdentity.value = enabled
        prefs.edit { putBoolean(KEY_COMPANION_IDENTITY, enabled) }
        log(LogKind.INFO, "Samsung companion identity ${if (enabled) "enabled" else "disabled"} (applies on next connect)")
    }

    /**
     * Bridges the phone's notifications to the watch, or stops doing that. Stopping forgets what was
     * sent: the notifications already on the watch stay there until they are dismissed on the phone or on
     * the watch.
     */
    fun setBridgerEnabled(enabled: Boolean) {
        if (_bridgerEnabled.value == enabled) return
        _bridgerEnabled.value = enabled
        prefs.edit { putBoolean(KEY_BRIDGER_ENABLED, enabled) }
        if (!enabled) bridgerPublisher.clear()
        log(LogKind.INFO, if (enabled) "Phone notifications go to the watch" else "Phone notifications no longer go to the watch")
    }

    fun setTransferRunning(running: Boolean) {
        _transferRunning.value = running
    }

    fun setDevEndpoint(text: String) {
        _devEndpoint.value = text
        prefs.edit { putString(KEY_DEV_ENDPOINT, text) }
    }

    fun updateIdentity(identity: NodeIdentity) {
        _identity.value = identityStore.save(identity)
        log(LogKind.INFO, "Identity saved: node ${identity.nodeId} \"${identity.name}\" (applies on next connect)")
    }

    fun regenerateNodeId(hexLength: Int = NodeIds.DEFAULT_HEX_LENGTH) {
        _identity.value = identityStore.regenerateNodeId(hexLength)
        log(LogKind.INFO, "New node id ${_identity.value.nodeId} (applies on next connect)")
    }

    fun updateSeqIdStart(value: Long) {
        _seqIdStart.value = value
        prefs.edit { putString(KEY_SEQ_ID_START, value.toString()) }
        log(LogKind.INFO, "Sync-table seq-id start set to $value (applies on next connect)")
    }

    fun updateHandshake(config: HandshakeConfig) {
        _handshake.value = config
        session.handshake = config
        prefs.edit {
            putString(KEY_HS_SYNC_VERSION, config.syncStartVersion.toString())
            putString(KEY_HS_UNKNOWN4, config.unknown4?.toString() ?: "")
            putString(KEY_HS_PEER_VERSION, config.peerVersion?.toString() ?: "")
            putString(KEY_HS_PEER_MIN_VERSION, config.peerMinimumVersion?.toString() ?: "")
            putString(KEY_HS_SEND_CONNECT_FIRST, config.sendConnectFirst.toString())
            putString(KEY_HS_IS_MIGRATING, config.isMigrating.toString())
            putString(KEY_HS_SEND_SYNC_START, config.sendSyncStart.toString())
            putString(KEY_HS_HEARTBEAT_AFTER_HANDSHAKE, config.heartbeatAfterHandshake.toString())
            putString(KEY_HS_CLOUD_SEQ_ID, config.cloudSeqId?.toString() ?: "")
            putString(KEY_HS_HEARTBEAT_AFTER_RPC, config.heartbeatAfterRpc.toString())
            putString(KEY_HS_HEARTBEAT_MS, config.heartbeatIntervalMillis?.toString() ?: "")
            putString(KEY_HS_PEER_TIMEOUT_MS, config.peerTimeoutMillis?.toString() ?: "")
            putString(KEY_HS_RPC_GENERATION, config.rpcGeneration.toString())
            putString(KEY_HS_MAX_PIECE, config.maxOutboundPieceSize?.toString() ?: "")
            putString(KEY_HS_TIMEOUT, config.handshakeTimeoutMillis?.toString() ?: "")
        }
        log(LogKind.INFO, "Handshake config saved: $config (applies on next connect)")
    }

    fun selectTarget(device: TargetDevice?) {
        if (session.state.value.isActive || _transferRunning.value) {
            log(LogKind.INFO, "Disconnect before changing the target watch")
            return
        }
        _target.value = device
        prefs.edit {
            if (device == null) {
                remove(KEY_ADDRESS); remove(KEY_LABEL); remove(KEY_SOURCE)
            } else {
                putString(KEY_ADDRESS, device.address)
                putString(KEY_LABEL, device.label)
                putString(KEY_SOURCE, device.source)
            }
        }
        log(LogKind.INFO, if (device == null) "Target cleared" else "Target: ${device.label} (${device.address})")
    }

    fun log(kind: LogKind, text: String) {
        val entry = LogEntry(logIds.incrementAndGet(), System.currentTimeMillis(), kind, text)
        _log.update { (it + entry).takeLast(MAX_LOG) }
    }

    fun clearLog() {
        _log.value = emptyList()
    }

    /** Whether Connect can be pressed for the current mode. */
    fun canConnect(mode: TransportMode, target: TargetDevice?, endpoint: String): Boolean = when (mode) {
        TransportMode.REAL -> target != null
        TransportMode.DEV_TCP -> devTcpAvailable && TcpStreamPairFactory.parseHostPort(endpoint) != null
    }

    /** The accounts entered for the last phone-switching connect, one per line. Prefills the next dialog. */
    private val _lastTransferAccounts = MutableStateFlow(prefs.getString(KEY_LAST_TRANSFER_ACCOUNTS, null).orEmpty())
    val lastTransferAccounts: StateFlow<String> = _lastTransferAccounts.asStateFlow()

    fun connect(transferAccounts: Set<String>? = null) {
        if (transferAccounts != null) {
            prefs.edit { putString(KEY_LAST_TRANSFER_ACCOUNTS, transferAccounts.joinToString("\n")) }
            _lastTransferAccounts.value = transferAccounts.joinToString("\n")
        }
        if (_transferRunning.value) {
            log(LogKind.ERROR, "Cannot connect while a BLE transfer is running")
            return
        }
        val intent = Intent(appContext, ConnectionService::class.java).setAction(ConnectionService.ACTION_CONNECT)
        session.handshake = _handshake.value
        when (_mode.value) {
            TransportMode.REAL -> {
                val device = _target.value ?: run {
                    log(LogKind.ERROR, "Pick a target device first")
                    return
                }
                intent.putExtra(ConnectionService.EXTRA_MODE, TransportMode.REAL.name)
                    .putExtra(ConnectionService.EXTRA_ADDRESS, device.address)
                transferAccounts?.let {
                    intent.putStringArrayListExtra(ConnectionService.EXTRA_TRANSFER_ACCOUNTS, ArrayList(it))
                }
            }
            TransportMode.DEV_TCP -> {
                val (host, port) = TcpStreamPairFactory.parseHostPort(_devEndpoint.value) ?: run {
                    log(LogKind.ERROR, "Bad host:port \"${_devEndpoint.value}\"")
                    return
                }
                intent.putExtra(ConnectionService.EXTRA_MODE, TransportMode.DEV_TCP.name)
                    .putExtra(ConnectionService.EXTRA_HOST, host)
                    .putExtra(ConnectionService.EXTRA_PORT, port)
            }
        }
        ContextCompat.startForegroundService(appContext, intent)
    }

    /**
     * Host-adoption rule SR-1: the transfer channel is opened only while a live advert shows
     * DeviceMode 3 or 4. Any other or unknown mode fails closed.
     */
    fun transferWatch(advertisement: SamsungAdvertisement?, leAddress: String? = null) {
        val device = _target.value ?: run {
            log(LogKind.ERROR, "Pick a watch first")
            return
        }
        if (!canTransfer()) {
            log(LogKind.INFO, "Watch transfer requires Bluetooth mode and an idle connection")
            return
        }
        val mode = advertisement?.mode
        val legacyPurpose = advertisement?.legacyPurpose
        val transferCapable = mode == SamsungAdvertisement.DeviceMode.AC_SUPPORT_PHONE_SWITCHING ||
            mode == SamsungAdvertisement.DeviceMode.AC_AUTO_SWITCHING ||
            legacyPurpose == 3 ||
            legacyPurpose == 4
        if (!transferCapable) {
            log(
                LogKind.ERROR,
                "BLE transfer blocked: watch must advertise mode 3 or 4, current advert: " +
                    (advertisement?.describe() ?: "none, tap Scan with the watch nearby"),
            )
            return
        }
        // Do not leave a previous RFCOMM failure displayed while the independent
        // BLE transfer session is running.
        session.disconnect(awaitMillis = 0)
        appContext.startService(
            Intent(appContext, ConnectionService::class.java)
                .setAction(ConnectionService.ACTION_TRANSFER)
                .putExtra(ConnectionService.EXTRA_ADDRESS, leAddress ?: device.address),
        )
    }

    fun canTransfer(): Boolean =
        _mode.value == TransportMode.REAL &&
            _target.value != null &&
            !sessionState.value.isActive &&
            !_transferRunning.value

    @SuppressLint("MissingPermission")
    fun pairTransferWatch() {
        if (_transferRunning.value) {
            log(LogKind.INFO, "BLE transfer already running")
            return
        }
        val address = _target.value?.address ?: return
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            log(LogKind.ERROR, "Nearby devices permission is required to pair the watch")
            return
        }
        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            log(LogKind.ERROR, "Turn on Bluetooth to pair the watch")
            return
        }
        val watch = try {
            adapter.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            log(LogKind.ERROR, "Invalid watch address: $address")
            return
        }
        val requested = try {
            if (watch.bondState != BluetoothDevice.BOND_NONE) {
                log(LogKind.INFO, "Forget the existing watch bond in Android Settings before pairing again")
                return
            }
            if (Build.VERSION.SDK_INT >= 37) {
                watch.createBond(BluetoothDevice.TRANSPORT_BREDR)
            } else {
                watch.createBond()
            }
        } catch (e: SecurityException) {
            log(LogKind.ERROR, "Watch pairing permission denied: ${e.message}")
            return
        }
        log(
            if (requested) LogKind.INFO else LogKind.ERROR,
            if (requested) "Pairing requested. Compare the code on both devices." else "Could not start watch pairing",
        )
    }

    fun disconnect() {
        appContext.startService(
            Intent(appContext, ConnectionService::class.java).setAction(ConnectionService.ACTION_DISCONNECT),
        )
    }

    private fun requestProxyReconcile() {
        if (session.state.value.isActive || _proxyStatus.value.kind != ProxyStatusKind.DISABLED) {
            appContext.startService(
                Intent(appContext, ConnectionService::class.java).setAction(ConnectionService.ACTION_PROXY_CHANGED),
            )
        }
    }

    /** Starts the bridges for the listener/session lifetime. No existing notification or media state is replayed. */
    fun startBridges() {
        notificationBridge.start()
        mediaBridge.start()
    }

    /** Stops the bridges and drops pending state. */
    fun stopBridges() {
        mediaBridge.stop()
        notificationBridge.stop()
    }

    /** Starts a new per-session CSV dump (testserver `--replay` format) under files/sessions/. */
    fun startFrameDump(mode: TransportMode) {
        dump?.let { session.removeFrameListener(it); it.close() }
        dump = CsvFrameDump(sessionsDir, mode.tag) { log(LogKind.ERROR, "Frame dump failed: ${it.message}") }
            .also(session::addFrameListener)
    }

    /** Closes the current frame dump and removes its listener. */
    fun stopFrameDump() {
        dump?.let {
            session.removeFrameListener(it)
            it.close()
        }
        dump = null
    }

    private fun loadHandshake(): HandshakeConfig {
        val d = HandshakeConfig()
        fun intOrDefault(key: String, default: Int?): Int? {
            val raw = prefs.getString(key, null) ?: return default
            return if (raw.isEmpty()) null else raw.toIntOrNull() ?: default
        }
        fun longOrDefault(key: String, default: Long?): Long? {
            val raw = prefs.getString(key, null) ?: return default
            return if (raw.isEmpty()) null else raw.toLongOrNull() ?: default
        }
        fun boolOrDefault(key: String, default: Boolean): Boolean =
            prefs.getString(key, null)?.toBooleanStrictOrNull() ?: default
        val timeout = prefs.getString(KEY_HS_TIMEOUT, null)
        return runCatching {
            d.copy(
                syncStartVersion = intOrDefault(KEY_HS_SYNC_VERSION, d.syncStartVersion) ?: d.syncStartVersion,
                unknown4 = intOrDefault(KEY_HS_UNKNOWN4, d.unknown4),
                peerVersion = intOrDefault(KEY_HS_PEER_VERSION, d.peerVersion),
                peerMinimumVersion = intOrDefault(KEY_HS_PEER_MIN_VERSION, d.peerMinimumVersion),
                sendConnectFirst = boolOrDefault(KEY_HS_SEND_CONNECT_FIRST, d.sendConnectFirst),
                isMigrating = boolOrDefault(KEY_HS_IS_MIGRATING, d.isMigrating),
                sendSyncStart = boolOrDefault(KEY_HS_SEND_SYNC_START, d.sendSyncStart),
                heartbeatAfterHandshake = boolOrDefault(KEY_HS_HEARTBEAT_AFTER_HANDSHAKE, d.heartbeatAfterHandshake),
                cloudSeqId = longOrDefault(KEY_HS_CLOUD_SEQ_ID, d.cloudSeqId),
                heartbeatAfterRpc = boolOrDefault(KEY_HS_HEARTBEAT_AFTER_RPC, d.heartbeatAfterRpc),
                heartbeatIntervalMillis = longOrDefault(KEY_HS_HEARTBEAT_MS, d.heartbeatIntervalMillis),
                peerTimeoutMillis = longOrDefault(KEY_HS_PEER_TIMEOUT_MS, d.peerTimeoutMillis),
                rpcGeneration = intOrDefault(KEY_HS_RPC_GENERATION, d.rpcGeneration) ?: d.rpcGeneration,
                maxOutboundPieceSize = intOrDefault(KEY_HS_MAX_PIECE, d.maxOutboundPieceSize),
                handshakeTimeoutMillis = when {
                    timeout == null -> d.handshakeTimeoutMillis
                    timeout.isEmpty() -> null
                    else -> timeout.toLongOrNull()?.takeIf { it > 0 } ?: d.handshakeTimeoutMillis
                },
            )
        }.getOrDefault(d)
    }

    private fun loadTarget(): TargetDevice? {
        val address = prefs.getString(KEY_ADDRESS, null) ?: return null
        return TargetDevice(address, prefs.getString(KEY_LABEL, null) ?: address, prefs.getString(KEY_SOURCE, null) ?: "saved")
    }

    /**
     * With [synchronous] set, a value is on disk when [putString] returns. Sequence ids need that: an id
     * handed out for a record must not be handed out again after a crash. Everything else uses apply().
     */
    private class PrefsKeyValueStore(private val prefs: SharedPreferences, private val synchronous: Boolean = false) : KeyValueStore {
        override fun getString(key: String): String? = prefs.getString(key, null)

        @SuppressLint("ApplySharedPref") // the commit is the point, see the class comment
        override fun putString(key: String, value: String?) {
            prefs.edit(commit = synchronous) { if (value == null) remove(key) else putString(key, value) }
        }
    }

    private companion object {
        const val PREFS = "openbridge"
        const val NODE_PREFS = "cw_node"
        const val KEY_ADDRESS = "target_address"
        const val KEY_LABEL = "target_label"
        const val KEY_SOURCE = "target_source"
        const val KEY_MODE = "transport_mode"
        const val KEY_PROXY_ENABLED = "proxy_enabled"
        const val KEY_DEV_ENDPOINT = "dev_tcp_endpoint"
        const val KEY_HS_SYNC_VERSION = "hs_sync_start_version"
        const val KEY_HS_UNKNOWN4 = "hs_unknown4"
        const val KEY_HS_PEER_VERSION = "hs_peer_version"
        const val KEY_HS_PEER_MIN_VERSION = "hs_peer_min_version"
        const val KEY_HS_SEND_CONNECT_FIRST = "hs_send_connect_first"
        const val KEY_HS_IS_MIGRATING = "hs_is_migrating"
        const val KEY_HS_SEND_SYNC_START = "hs_send_sync_start"
        const val KEY_HS_HEARTBEAT_AFTER_HANDSHAKE = "hs_heartbeat_after_handshake"
        const val KEY_HS_CLOUD_SEQ_ID = "hs_cloud_seq_id"
        const val KEY_HS_HEARTBEAT_AFTER_RPC = "hs_heartbeat_after_rpc"
        const val KEY_HS_HEARTBEAT_MS = "hs_heartbeat_interval_ms"
        const val KEY_HS_PEER_TIMEOUT_MS = "hs_peer_timeout_ms"
        const val KEY_HS_RPC_GENERATION = "hs_rpc_generation"
        const val KEY_HS_MAX_PIECE = "hs_max_outbound_piece"
        const val KEY_HS_TIMEOUT = "hs_handshake_timeout_ms"
        const val KEY_HS_SINGLE_ATTEMPT = "hs_single_attempt"
        const val KEY_SEQ_ID_START = "sync_seq_id_start"
        const val KEY_SEQ_OVERRIDES = "seq_overrides"
        const val KEY_COMPANION_IDENTITY = "companion_identity"
        const val KEY_BRIDGER_ENABLED = "bridger_enabled"
        const val KEY_LAST_TRANSFER_ACCOUNTS = "last_transfer_accounts"
        const val SEQ_PREFS = "openbridge_seq"
        const val BRIDGER_PREFS = "openbridge_bridger"
        const val MAX_LOG = 500
        const val HEX_CAP = 48
        const val DESCRIBE_CAP = 600

        fun parseSeqOverrides(text: String?): Map<String, Long> =
            text.orEmpty().split(',').mapNotNull { entry ->
                val parts = entry.trim().split('=')
                val seq = parts.getOrNull(1)?.toLongOrNull()
                if (parts.size == 2 && parts[0].isNotEmpty() && seq != null && seq >= 0) parts[0] to seq else null
            }.toMap()
    }
}
