package org.openbridge.app.engine

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.openbridge.app.service.CompanionService
import org.openbridge.app.service.WatchNotificationListener
import org.openbridge.bridges.ActiveMediaSession
import org.openbridge.bridges.AndroidBridger
import org.openbridge.bridges.AndroidLegacyMediaHost
import org.openbridge.bridges.AndroidMediaHost
import org.openbridge.bridges.AndroidMediaSessionSource
import org.openbridge.bridges.AudioChanges
import org.openbridge.bridges.NotificationAppRules
import org.openbridge.datalayer.bridger.BridgerPublisher
import org.openbridge.datalayer.companion.CompanionAdvertiser
import org.openbridge.datalayer.companion.CompanionProfile
import org.openbridge.datalayer.companion.PluginHandshake
import org.openbridge.datalayer.companion.PluginInfo
import org.openbridge.datalayer.health.HealthCapability
import org.openbridge.datalayer.health.HealthEnvelope
import org.openbridge.datalayer.health.SamsungHealth
import org.openbridge.datalayer.health.SamsungHealthSync
import org.openbridge.app.health.HealthImport
import org.openbridge.datalayer.media.LegacyMediaControl
import org.openbridge.datalayer.media.MediaBridge
import org.openbridge.datalayer.media.MediaCommand
import org.openbridge.datalayer.session.CsvFrameDump
import org.openbridge.datalayer.session.FrameDirection
import org.openbridge.datalayer.session.FrameListener
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.isActive
import org.openbridge.transport.TransportConnection
import org.openbridge.transport.TransportLogger
import org.openbridge.transport.TransportListener
import org.openbridge.transport.bt.SamsungAdvertisement
import java.io.File
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Wires the owners to the data layer. There is one per process (OpenBridgeApp).
 *
 * The listener chain of the session is [CompanionAdvertiser] (the Samsung companion identity, first),
 * then [pluginHandshake] (the opening burst of the stock plugin), then [BridgerPublisher] (the phone's
 * notifications), then [mediaBridge] and [legacyMediaControl] for media, then [healthSync]. The proxy
 * listener is [proxy]. The companion service starts and stops the session through [connection] and
 * keeps the process alive.
 *
 * The commands at the end are what the screens call. They go to the service, which is in this process
 * too, or start it.
 */
class CompanionEngine(context: Context) {
    private val appContext = context.applicationContext

    val log = LogStore()

    /** The app settings file `openbridge`. */
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val settings: SettingsStore = PrefsSettingsStore(prefs)

    val developer = DeveloperOptions(
        settings,
        PrefsKeyValueStore(appContext.getSharedPreferences(NODE_PREFS, Context.MODE_PRIVATE)),
        PrefsKeyValueStore(appContext.getSharedPreferences(SEQ_PREFS, Context.MODE_PRIVATE), synchronous = true),
        log,
    )

    val notification = NotificationSettings(
        settings,
        log,
        // The per-app switches live in the same file. A change applies to what is on the phone now.
        rules = NotificationAppRules(PrefsKeyValueStore(prefs)) { _, _ -> bridger.refresh() },
        onEnabledChanged = { enabled -> if (enabled) bridger.refresh() else bridgerPublisher.clear() },
    )

    val mediaSettings = MediaSettings(settings, log)

    val healthSettings = HealthSettings(settings, log)

    /**
     * The watch's health data on its way into Health Connect (docs/health/samsung-health-sync.md):
     * the chunks the sync receives, what was written of them, and the time the next run asks from.
     */
    val healthImport = HealthImport(
        appContext,
        writeEnabled = { healthSettings.write.value },
        appLog = log.infoLine(),
        syncEnabled = { healthSettings.enabled.value },
    )

    /** What the health sync did since the process started, for the Watch screen. */
    private val _health = MutableStateFlow(HealthStatus())
    val health: StateFlow<HealthStatus> = _health.asStateFlow()

    /** Every exchange of the health sync, in `files/health`. */
    private val healthCapture = HealthCaptureLog(File(appContext.filesDir, "health"))

    /** The active media sessions and their controls. */
    val mediaHost = AndroidMediaHost {
        val sessions = media.media.value
        listOf(sessions.port) + sessions.others
    }

    /** The phone's side of the older media control: the volume, the outputs and the same session. */
    val legacyHost = AndroidLegacyMediaHost(appContext, active = { media.media.value.port }, log = log.infoLine())

    /**
     * Samsung Health's sync (docs/health/samsung-health-sync.md): the watch's health data on its way
     * to this phone. It is the last link of the listener chain and answers the watch's capability
     * request as the phone's Samsung Health, when the Health switch is on. A chunk goes to
     * [healthImport] before it is answered.
     */
    val healthSync = SamsungHealthSync(
        nodeId = { developer.identity.value.nodeId },
        capability = { if (healthSettings.enabled.value) healthCapability() else null },
        enabled = { healthSettings.enabled.value },
        acknowledge = { healthImport.acknowledge },
        lastSyncTime = { healthImport.lastSyncTime() },
        capture = healthCapture,
        log = log.infoLine(),
    ).apply {
        host = object : SamsungHealthSync.Host {
            override fun onCapability(connection: TransportConnection, source: String?, capability: HealthCapability) {
                _health.value = _health.value.described(capability)
                healthImport.describeWatch(capability.modelNumber)
            }

            override fun onMessage(connection: TransportConnection, source: String?, envelope: HealthEnvelope) {
                _health.value = _health.value.received(envelope)
                healthImport.onMessage(envelope)
            }
        }
    }

    /**
     * The plugin's older media control (docs/samsung/media-bridge.md, section 5), under the media bridge
     * in the listener chain. The watch's media controller sends its volume changes, its ask for the
     * phone's audio outputs and the "resume playback" of its source picker here.
     */
    val legacyMediaControl = LegacyMediaControl(
        owner = CompanionProfile.SAMSUNG_PLUGIN,
        host = legacyHost,
        enabled = { mediaSettings.enabled.value },
        log = log.infoLine(),
        delegate = healthSync,
    )

    /**
     * Media control from the watch (docs/samsung/media-bridge.md). The older media control is below it
     * in the listener chain, and Samsung Health's sync below that: the companion advertiser and the
     * notification bridge look at a request first.
     */
    val mediaBridge = MediaBridge(
        owner = CompanionProfile.SAMSUNG_PLUGIN,
        host = mediaHost,
        delegate = legacyMediaControl,
        enabled = { mediaSettings.enabled.value },
        log = log.infoLine(),
    )

    /**
     * The phone's notifications on the watch. It is in the listener chain below the companion advertiser,
     * so it syncs after the capability records, as the stock plugin sends its items after its records.
     */
    val bridgerPublisher: BridgerPublisher = BridgerPublisher(
        owner = CompanionProfile.SAMSUNG_PLUGIN,
        seqIds = developer.seqIds,
        store = PrefsKeyValueStore(appContext.getSharedPreferences(BRIDGER_PREFS, Context.MODE_PRIVATE)),
        nodeId = { developer.identity.value.nodeId },
        // The watch's extension reads the items, so the images are its assets too, or Play services there
        // refuses them to it and the notifications keep the default icon.
        readers = listOf(CompanionProfile.SAMSUNG_WATCH_EXTENSION),
        delegate = mediaBridge,
        log = log.infoLine(),
    )

    /**
     * The opening burst of the stock plugin (docs/samsung/companion-identity.md, section 8). It is in the
     * listener chain below the companion advertiser and sends once the handshake completed. Its messages
     * tell the watch the name, the locale and the time zone of this phone. The switch and the name are
     * Developer settings; both apply on the next connect.
     */
    val pluginHandshake: PluginHandshake = PluginHandshake(
        info = { pluginInfo() },
        delegate = bridgerPublisher,
        enabled = { developer.pluginHandshake.value },
        watchBluetoothAddress = { connection.target.value?.address },
        onMessage = { message -> log.info("Plugin handshake: $message") },
    )

    val bridger: AndroidBridger = AndroidBridger(
        context = appContext,
        publisher = bridgerPublisher,
        nodeId = { developer.identity.value.nodeId },
        ownPackage = appContext.packageName,
        dismiss = { key -> WatchNotificationListener.cancel(key) },
        filter = notification.rules,
        log = log.infoLine(),
    )

    val session: SessionManager = SessionManager(
        identity = { developer.identity.value },
        handshake = developer.handshake.value,
        reconnect = developer.reconnectPolicy(),
        seqIds = developer.seqIdProvider(),
        rpcSequence = developer.rpcSequence,
        listener = CompanionAdvertiser(
            profile = CompanionProfile.SAMSUNG_WATCH6_PLUGIN,
            seqIds = developer.seqIds,
            delegate = pluginHandshake,
            enabled = { developer.companionIdentity.value },
            extras = { if (healthSettings.enabled.value) CompanionProfile.SAMSUNG_HEALTH else CompanionProfile() },
            onRecord = { record -> log.info("Companion record published: $record") },
        ),
        logger = TransportLogger { level, message, error ->
            val text = message + (error?.let { " ($it)" } ?: "")
            when (level) {
                TransportLogger.Level.DEBUG -> Unit
                TransportLogger.Level.INFO -> log.info(text)
                TransportLogger.Level.WARN -> log.error(text)
            }
        },
    )

    /** The phone's active media session, followed while the companion service is up. */
    val media = ActiveMediaSession(
        AndroidMediaSessionSource(appContext, android.content.ComponentName(appContext, WatchNotificationListener::class.java)),
    )

    /** The latest media snapshot, read from the media listener off the main thread. */
    private val _mediaState = MutableStateFlow<org.openbridge.bridges.MediaState?>(null)
    val mediaState: StateFlow<org.openbridge.bridges.MediaState?> = _mediaState.asStateFlow()

    /** The phone's media volume and outputs, followed while the companion service is up. */
    val audioChanges = AudioChanges(appContext) {
        outputs ->
        scheduleAudioPush(outputs)
        refreshMediaState()
    }

    val connection = ConnectionController(
        store = settings,
        session = session,
        link = WatchLinkFactory(appContext),
        handshake = { developer.handshake.value },
        log = log,
        reconnectPolicy = developer::reconnectPolicy,
    )

    val proxy = ProxyController(
        store = settings,
        lifecycleFactory = AndroidProxyLifecycle(appContext) { connection.target.value?.address },
        log = log,
        logcat = { error, message -> Log.println(if (error) Log.WARN else Log.INFO, ProxyController.TAG, message) },
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mediaLock = Any()
    private var mediaReferences = 0
    private val mediaPusher = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "openbridge-media-push").apply { isDaemon = true }
    }
    private var mediaPush: ScheduledFuture<*>? = null
    private var volumePush: ScheduledFuture<*>? = null
    private var outputsPush: ScheduledFuture<*>? = null

    init {
        // The health import asks the watch through the sync, on the session's connection.
        healthImport.connection = { session.connection }
        healthImport.requester = { connection, since ->
            healthSync.request(connection, SamsungHealth.ACTION_REQUEST_DATA, since)
        }
        // A change of the phone's media session goes to the watch, 250 ms after the last of a burst.
        scope.launch { media.media.drop(1).collect { scheduleMediaPush() } }
        scope.launch {
            media.media.collect { active -> updateMediaState(active.port) }
        }
        // Every frame, both directions, in the testserver's two-line console format, while the developer
        // switch for frames is on.
        session.addFrameListener(
            FrameListener { e ->
                if (!developer.frameDumps.value) return@FrameListener
                val kind = if (e.direction == FrameDirection.TX) LogKind.OUT else LogKind.IN
                log.log(kind, e.headerLine(HEX_CAP) + "\n    " + e.describe().take(DESCRIBE_CAP))
            },
        )
    }

    // ------------------------------------------------------------------ media

    private fun scheduleMediaPush() {
        synchronized(mediaPusher) {
            mediaPush?.cancel(false)
            // The volume names the app of the active session, so it follows a change of session too.
            mediaPush = mediaPusher.schedule(
                { session.connection?.let { mediaBridge.push(it); legacyMediaControl.pushVolume(it) } },
                MEDIA_DEBOUNCE_MILLIS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    /**
     * The phone's volume changed, and with [outputs] true its outputs too: the watch hears of it after
     * the last of a burst. Plugging a headset in changes both, so each has its own wait.
     */
    private fun scheduleAudioPush(outputs: Boolean) {
        synchronized(mediaPusher) {
            volumePush?.cancel(false)
            volumePush = mediaPusher.schedule(
                { session.connection?.let(legacyMediaControl::pushVolume) },
                MEDIA_DEBOUNCE_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            if (!outputs) return
            outputsPush?.cancel(false)
            outputsPush = mediaPusher.schedule(
                { session.connection?.let(legacyMediaControl::pushAudioOutputs) },
                MEDIA_DEBOUNCE_MILLIS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    /** Holds one media-following reference. The source runs while at least one owner holds it. */
    fun acquireMedia() {
        val start = synchronized(mediaLock) {
            mediaReferences++
            mediaReferences == 1
        }
        if (start) {
            media.start()
            audioChanges.start()
        }
    }

    /** Releases a media-following reference. Extra releases are ignored. */
    fun releaseMedia() {
        val stop = synchronized(mediaLock) {
            if (mediaReferences == 0) false else {
                mediaReferences--
                mediaReferences == 0
            }
        }
        if (stop) {
            media.stop()
            audioChanges.stop()
            _mediaState.value = null
        }
    }

    /** The companion service is up: follow the phone's media session, volume and outputs. */
    fun startMedia() = acquireMedia()

    fun stopMedia() = releaseMedia()

    private fun updateMediaState(port: org.openbridge.bridges.MediaControllerPort?) {
        val snapshot = port?.let { runCatching { it.snapshot() }.getOrNull() }
        val current = media.media.value.port
        if (synchronized(mediaLock) { mediaReferences > 0 && current === port }) {
            _mediaState.value = snapshot
        }
    }

    /** Refreshes the current media snapshot on the background dispatcher. */
    fun refreshMediaState() {
        scope.launch(Dispatchers.Default) { updateMediaState(media.media.value.port) }
    }

    private val _foregroundStartError = MutableStateFlow<String?>(null)
    /** The last foreground-service start failure, or null after a successful foreground start. */
    val foregroundStartError: StateFlow<String?> = _foregroundStartError.asStateFlow()

    fun noteForegroundStartFailure(message: String) {
        _foregroundStartError.value = message
    }

    fun noteForegroundStarted() {
        _foregroundStartError.value = null
    }

    /**
     * Runs a media command on the phone's session, the way the watch's does, and tells the watch. The
     * buttons of the Media screen use it to check the bridge.
     */
    fun mediaCommand(command: MediaCommand): Boolean {
        val ok = runCatching { mediaHost.apply(null, command) }.onFailure { log.error("Media command failed: $it") }.getOrDefault(false)
        scheduleMediaPush()
        return ok
    }

    // ------------------------------------------------------------------ health

    /** The session is starting: the health capture opens its file. */
    fun startHealthCapture() {
        healthCapture.start()?.let { log.info("Health capture: ${it.name}") }
    }

    /** The session ended: the health capture closes its file. */
    fun stopHealthCapture() = healthCapture.stop()

    /**
     * This phone as the Samsung Health of the watch, read when the watch asks. The node is the id of
     * this phone on the data layer, as the watch identifies its phone by it.
     */
    private fun healthCapability(): HealthCapability = HealthCapability.phone(
        nodeId = developer.identity.value.nodeId,
        modelName = Build.MODEL.orEmpty(),
    )

    // ------------------------------------------------------------------ plugin handshake

    /**
     * This phone for the opening burst, read when a connection is made. The values come from Android as
     * the stock plugin reads them: model, brand, locale, time zone, Android version and build id.
     * inferred: the phone is not a tablet.
     */
    private fun pluginInfo(): PluginInfo {
        val model = Build.MODEL.orEmpty()
        return PluginInfo(
            deviceName = developer.phoneNameOnWatch(model),
            modelNumber = model,
            vendor = Build.BRAND.orEmpty(),
            isTablet = false,
            locale = Locale.getDefault(),
            timeZone = TimeZone.getDefault(),
            devicePlatformVersion = Build.VERSION.RELEASE.orEmpty(),
            sdkVersion = Build.VERSION.SDK_INT,
            swVersion = Build.ID.orEmpty(),
        )
    }

    // ------------------------------------------------------------------ commands from the screens

    /** The running service, when it is staying: commands go to it directly. */
    private val runningService: CompanionService?
        get() = CompanionService.instance?.takeIf { !it.stopping }

    /** The user tapped Connect. With accounts, the session is a phone-switching one. */
    fun connect(transferAccounts: Set<String>? = null) {
        if (transferAccounts != null) developer.setLastTransferAccounts(transferAccounts)
        runningService?.connect(transferAccounts)
            ?: CompanionService.start(appContext, CompanionService.ACTION_CONNECT) {
                transferAccounts?.let { putStringArrayListExtra(CompanionService.EXTRA_TRANSFER_ACCOUNTS, ArrayList(it)) }
            }
    }

    /** The user tapped Disconnect. */
    fun disconnect() {
        CompanionService.instance?.userDisconnect() ?: connection.disconnect()
    }

    /** After a boot, an app update, or when the app is opened: connect when the connection setting is on. */
    fun startIfEnabled() {
        if (runningService != null || connection.state.value.isActive) return
        if (connection.resume() == CompanionDecision.CONNECT) {
            CompanionService.start(appContext, CompanionService.ACTION_RESUME)
        }
    }

    /**
     * Asks the watch for its transfer popup over the Samsung transfer channel (GATT). The watch must
     * advertise mode 3 or 4 at that moment ([transferCapable]); [leAddress] is the address the advert
     * came from, when it differs from the bonded address.
     */
    fun requestTransfer(advertisement: SamsungAdvertisement?, leAddress: String? = null) {
        val device = connection.target.value ?: run {
            log.error("Pick a watch first")
            return
        }
        if (!connection.canTransfer()) {
            log.info("Phone switching requires a saved watch and an idle connection")
            return
        }
        if (!transferCapable(advertisement)) {
            log.error(
                "BLE transfer blocked: watch must advertise mode 3 or 4, current advert: " +
                    (advertisement?.describe() ?: "none, tap Scan with the watch nearby"),
            )
            return
        }
        // Do not leave a previous RFCOMM failure displayed while the independent BLE transfer session is running.
        connection.endSession()
        runningService?.transfer(leAddress ?: device.address)
            ?: CompanionService.start(appContext, CompanionService.ACTION_TRANSFER) {
                putExtra(CompanionService.EXTRA_ADDRESS, leAddress ?: device.address)
            }
    }

    /** Starts pairing with the saved watch from the phone (the passkey shows on both devices). */
    @SuppressLint("MissingPermission") // checked below
    fun pairWatch() {
        if (connection.transferRunning.value) {
            log.info("BLE transfer already running")
            return
        }
        val address = connection.target.value?.address ?: return
        if (!hasConnectPermission(appContext)) {
            log.error("Nearby devices permission is required to pair the watch")
            return
        }
        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) {
            log.error("Turn on Bluetooth to pair the watch")
            return
        }
        val watch = try {
            adapter.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            log.error("Invalid watch address: $address")
            return
        }
        val requested = try {
            if (watch.bondState != BluetoothDevice.BOND_NONE) {
                log.info("Forget the existing watch bond in Android Settings before pairing again")
                return
            }
            if (Build.VERSION.SDK_INT >= 37) {
                watch.createBond(BluetoothDevice.TRANSPORT_BREDR)
            } else {
                watch.createBond()
            }
        } catch (e: SecurityException) {
            log.error("Watch pairing permission denied: ${e.message}")
            return
        }
        log.log(
            if (requested) LogKind.INFO else LogKind.ERROR,
            if (requested) "Pairing requested. Compare the code on both devices." else "Could not start watch pairing",
        )
    }

    // ------------------------------------------------------------------ phone network

    private var networkMonitor: NetworkMonitor? = null

    /** The companion service is up: follow the phone's default network for the relay and the screens. */
    fun startNetworkMonitor() {
        if (networkMonitor != null) return
        networkMonitor = NetworkMonitor(appContext) { state -> proxy.networkChanged(state) }.also { it.start() }
    }

    fun stopNetworkMonitor() {
        networkMonitor?.stop()
        networkMonitor = null
        proxy.networkChanged(null)
    }

    // ------------------------------------------------------------------ frame dumps

    private val sessionsDir = File(appContext.filesDir, "sessions")
    private var dump: CsvFrameDump? = null

    /** The file of the session dump being written, when frame dumps are on and frames flowed. */
    val currentDumpFile: File? get() = dump?.currentFile

    /** Starts the per-session CSV dumps (testserver `--replay` format) under files/sessions. Nothing while a dump runs. */
    fun startFrameDump() {
        if (dump != null || !developer.frameDumps.value) return
        pruneFrameDumps(sessionsDir, KEEP_DUMPS)
        dump = CsvFrameDump(sessionsDir, DUMP_LABEL) { log.error("Frame dump failed: ${it.message}") }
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

    companion object {
        const val PREFS = "openbridge"
        const val NODE_PREFS = "cw_node"
        const val SEQ_PREFS = "openbridge_seq"
        const val BRIDGER_PREFS = "openbridge_bridger"
        const val DUMP_LABEL = "rfcomm"
        const val KEEP_DUMPS = 30
        const val HEX_CAP = 48
        const val DESCRIBE_CAP = 600
        const val MEDIA_DEBOUNCE_MILLIS = 250L

        /** Deletes the oldest dump files in [dir] so that at most [keep] remain. Returns what was deleted. */
        internal fun pruneFrameDumps(dir: File, keep: Int): List<File> {
            val files = dir.listFiles { file -> file.name.endsWith(".frames.csv") }?.sortedBy { it.name } ?: return emptyList()
            val stale = files.dropLast(keep.coerceAtLeast(0))
            stale.forEach { runCatching { it.delete() } }
            return stale
        }
    }
}

/** The one engine of the process. */
val Context.engine: CompanionEngine
    get() = (applicationContext as org.openbridge.app.OpenBridgeApp).engine
