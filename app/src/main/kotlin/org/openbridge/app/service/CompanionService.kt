package org.openbridge.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.openbridge.app.OpenBridgeApp
import org.openbridge.app.R
import org.openbridge.app.engine.CompanionDecision
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.app.engine.LogKind
import org.openbridge.app.engine.ProxyStatusKind
import org.openbridge.app.engine.ProxyWatchdog
import org.openbridge.app.engine.SessionAction
import org.openbridge.app.engine.SessionFollowUp
import org.openbridge.app.engine.engine
import org.openbridge.app.engine.hasConnectPermission
import org.openbridge.app.ui.MainActivity
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.isActive

/**
 * The one foreground service (type connectedDevice) of OpenBridge. It owns the data-layer session: it
 * keeps the process alive while the session runs, reconnects by itself to the saved watch while the
 * connection setting is on, and starts after a boot and after an app update ([StartReceiver]). The
 * proxy listener and the frame dump run as long as it does.
 *
 * START_STICKY: when the system kills the process, the service comes back with a null intent and
 * [onStartCommand] applies the same rule as after a boot. Swiping the app away does not stop it.
 *
 * [SessionFollowUp] decides what each session state means for the service (keep it, or stop it); the
 * rules are tested there.
 *
 * The engine and this service are in one process, so the screens command the running service through
 * [instance] and start it through [start] when it is not running.
 */
class CompanionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null
    private var transferClient: TransferGattClient? = null
    private var mediaHeld = false
    /** Turns the session state into the service's next step. */
    private lateinit var followUp: SessionFollowUp

    /** stopSelf was called and the instance is going away: a new request must start a new service. */
    @Volatile
    var stopping: Boolean = false
        private set

    private lateinit var engine: CompanionEngine

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        engine = applicationContext.engine
        followUp = SessionFollowUp(engine.connection, engine.log)
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent is the system restarting the service: the same rule as after a boot.
        when (intent?.action ?: ACTION_RESUME) {
            ACTION_CONNECT -> connect(null)
            ACTION_PHONE_SWITCHING -> connect(intent?.getStringArrayListExtra(EXTRA_TRANSFER_ACCOUNTS)?.toSet())
            ACTION_RESUME -> resume()
            ACTION_DISCONNECT -> userDisconnect()
            ACTION_TRANSFER -> transfer(intent?.getStringExtra(EXTRA_ADDRESS))
            else -> stopNow()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        scope.cancel()
        transferClient?.close()
        transferClient = null
        engine.connection.setTransferRunning(false)
        engine.proxy.serviceStopped()
        engine.stopNetworkMonitor()
        if (mediaHeld) {
            engine.releaseMedia()
            mediaHeld = false
        }
        engine.stopFrameDump()
        engine.stopHealthCapture()
        // The system stopped us, or a session was left behind: a session never runs without this service.
        if (engine.connection.state.value.isActive) engine.connection.endSession()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ starts

    /** The user tapped Connect. With [transferAccounts], the session is a phone-switching one. */
    fun connect(transferAccounts: Set<String>?) {
        if (!goForeground()) return
        if (!engine.connection.connect(transferAccounts) && engine.connection.state.value.isActive) {
            followUp.connectOnceIdle()
        }
        sessionUp()
    }

    /** After a boot, an app update or a system restart: connect when the connection setting is on. */
    private fun resume() {
        if (!goForeground()) return
        if (engine.connection.resume() == CompanionDecision.CONNECT) {
            // A run of a moment ago may still be ending; there is room for the new one once it is idle.
            if (!engine.connection.startSession() && engine.connection.state.value.isActive) followUp.connectOnceIdle()
            sessionUp()
        } else {
            stopNow()
        }
    }

    /** The user tapped Disconnect. */
    fun userDisconnect() {
        engine.connection.disconnect()
        stopNow()
    }

    /** The session is starting: everything that lives as long as the service starts with it. */
    private fun sessionUp() {
        engine.proxy.serviceStarted()
        engine.startNetworkMonitor()
        if (!mediaHeld) {
            engine.acquireMedia()
            mediaHeld = true
        }
        engine.startFrameDump()
        engine.startHealthCapture()
        observe()
    }

    /** Mirrors the session state into the notification. A session that ends or gives up stops the service. */
    private fun observe() {
        if (observer != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            engine.connection.state.collect { state ->
                when (followUp.onState(state)) {
                    SessionAction.UPDATE_NOTIFICATION -> updateNotification()
                    SessionAction.STOP -> stopNow()
                    SessionAction.RECONNECT -> reconnectAfterBounce()
                }
            }
        }
        observer = job
        job.start()
        watchProxy()
    }

    // ------------------------------------------------------------------ the watch's proxy

    private val watchdog = ProxyWatchdog()

    /** The collector that feeds the watchdog, while the service is up. */
    private var proxyWatcher: Job? = null

    /** The job waiting for the watchdog's deadline; replaced whenever the deadline moves. */
    private var proxyCheck: Job? = null

    /** Said once each time the watchdog uses its bounces and the watch still attaches nothing. */
    private var proxyGaveUp = false

    /**
     * Feeds the proxy watchdog ([ProxyWatchdog]) with the session state and the proxy status, and keeps
     * one timer on its deadline. The watchdog bounces the data-layer link when the watch is connected
     * and never attaches its internet proxy.
     */
    private fun watchProxy() {
        if (proxyWatcher != null) return
        proxyWatcher = scope.launch {
            // Only what the watchdog reads; the byte counter changes the status many times a second.
            val proxyState = engine.proxy.status
                .map { ProxyWatch(listening = it.kind == ProxyStatusKind.LISTENING, attached = it.activeSessions > 0) }
                .distinctUntilChanged()
            combine(engine.connection.state, proxyState) { state, proxy ->
                if (state is SessionState.Connected) watchdog.sessionUp() else watchdog.sessionDown()
                if (proxy.listening) watchdog.listening() else watchdog.notListening()
                if (proxy.attached) {
                    watchdog.proxySession()
                    proxyGaveUp = false
                }
                watchdog.deadline()
            }.collect { deadline ->
                proxyCheck?.cancel()
                proxyCheck = null
                if (deadline == null) {
                    noteWhenTheWatchdogGaveUp()
                    return@collect
                }
                proxyCheck = launch {
                    delay((deadline - System.currentTimeMillis()).coerceAtLeast(0L))
                    if (watchdog.takeBounce()) bounceLink() else noteWhenTheWatchdogGaveUp()
                }
            }
        }
    }

    private fun noteWhenTheWatchdogGaveUp() {
        if (proxyGaveUp || !watchdog.gaveUp()) return
        proxyGaveUp = true
        engine.log.error(
            "Internet: the watch still opens no proxy session after ${ProxyWatchdog.DEFAULT_MAX_BOUNCES} reconnects. " +
                "Turn the watch's Bluetooth off and on, or restart the watch.",
        )
    }

    /**
     * Ends the data-layer session so that the watch sees a new link and starts its proxy again
     * ([ProxyWatchdog]). The pause lets the watch drop its Bluetooth link first: it does so about half a
     * second after the data-layer socket closes, and a session opened before that dies with the link.
     */
    private fun bounceLink() {
        engine.log.error(
            "Internet: the watch opened no proxy session in ${ProxyWatchdog.DEFAULT_GRACE_MILLIS / 1000} s. " +
                "Reconnecting, so the watch restarts its proxy.",
        )
        followUp.bounceLink()
    }

    private fun reconnectAfterBounce() {
        updateNotification()
        scope.launch {
            delay(BOUNCE_PAUSE_MILLIS)
            if (stopping) return@launch
            if (!engine.connection.startSession()) stopNow()
        }
    }

    private fun stopNow() {
        followUp.reset()
        stopping = true
        engine.proxy.serviceStopped()
        engine.stopNetworkMonitor()
        if (mediaHeld) {
            engine.releaseMedia()
            mediaHeld = false
        }
        engine.stopFrameDump()
        engine.stopHealthCapture()
        observer?.cancel()
        observer = null
        proxyWatcher?.cancel()
        proxyWatcher = null
        proxyCheck?.cancel()
        proxyCheck = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------ phone switching over GATT

    fun transfer(address: String?) {
        val connection = engine.connection
        if (address.isNullOrBlank() || !hasConnectPermission(this)) {
            engine.log.error("GATT transfer requires a saved watch and BLUETOOTH_CONNECT")
            if (!connection.state.value.isActive) stopNow()
            return
        }
        if (transferClient != null) {
            engine.log.info("GATT transfer already running")
            return
        }
        if (connection.state.value.isActive) {
            engine.log.error("Disconnect the watch before asking for a transfer")
            return
        }
        if (!goForeground("Phone switching request to the watch")) return
        engine.log.info("Starting Samsung transfer-channel GATT session to $address")
        connection.setTransferRunning(true)
        lateinit var client: TransferGattClient
        client = TransferGattClient(this, address, { text -> logTransfer(LogKind.INFO, text) }) { result ->
            if (transferClient === client) transferClient = null
            connection.setTransferRunning(false)
            logTransfer(if (result.success) LogKind.INFO else LogKind.ERROR, result.message)
            // The service stays only while a session runs.
            if (connection.state.value.isActive) updateNotification() else stopNow()
        }
        transferClient = client
        client.start()
    }

    private fun logTransfer(kind: LogKind, message: String) {
        engine.log.log(kind, message)
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            Log.println(if (kind == LogKind.ERROR) Log.WARN else Log.INFO, "OpenBridgeTransfer", message)
        }
    }

    // ------------------------------------------------------------------ notification

    private fun notificationText(): String {
        val watch = engine.connection.target.value?.label ?: "the watch"
        return when (val state = engine.connection.state.value) {
            is SessionState.Connected -> "Connected to $watch"
            is SessionState.Reconnecting -> "Reconnecting to $watch in ${state.delayMillis / 1000} s"
            else -> "Connecting to $watch"
        }
    }

    private fun notificationFor(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, OpenBridgeApp.CHANNEL_CONNECTION)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    /** Must be the first thing on every start: the service is started with startForegroundService. */
    private fun goForeground(text: String? = null): Boolean = try {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notificationFor(text ?: notificationText()), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        engine.noteForegroundStarted()
        true
    } catch (e: RuntimeException) {
        // SecurityException (missing FGS-type prerequisites) or ForegroundServiceStartNotAllowedException.
        val message = "Cannot start foreground service: ${e.message}"
        engine.log.error(message)
        engine.noteForegroundStartFailure(message)
        stopSelf()
        false
    }

    private fun updateNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notificationFor(notificationText()))
    }

    companion object {
        const val ACTION_CONNECT = "org.openbridge.action.CONNECT"
        const val ACTION_PHONE_SWITCHING = "org.openbridge.action.PHONE_SWITCHING"
        const val ACTION_RESUME = "org.openbridge.action.RESUME"
        const val ACTION_DISCONNECT = "org.openbridge.action.DISCONNECT"
        const val ACTION_TRANSFER = "org.openbridge.action.TRANSFER"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_TRANSFER_ACCOUNTS = "transferAccounts"
        private const val NOTIFICATION_ID = 1

        /** Between the end of a bounced session and the next one: the watch drops its link about half a second later. */
        private const val BOUNCE_PAUSE_MILLIS = 2_500L

        /** The running service, while there is one. */
        @Volatile
        var instance: CompanionService? = null
            private set

        /** Starts the service in the foreground. It calls startForeground on arrival, whatever the action. */
        fun start(context: Context, action: String, configure: (Intent.() -> Unit)? = null) {
            try {
                val intent = Intent(context, CompanionService::class.java).setAction(action)
                if (configure != null) intent.configure()
                ContextCompat.startForegroundService(context, intent)
            } catch (e: RuntimeException) {
                // ForegroundServiceStartNotAllowedException: the app is in the background and no exemption applies.
                val message = "Cannot start the companion service: ${e.message}"
                context.engine.log.error(message)
                context.engine.noteForegroundStartFailure(message)
            }
        }
    }
}

/** The part of the proxy status that the watchdog reads. */
private data class ProxyWatch(val listening: Boolean, val attached: Boolean)
