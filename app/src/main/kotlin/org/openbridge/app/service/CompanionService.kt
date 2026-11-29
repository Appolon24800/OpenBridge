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
import kotlinx.coroutines.launch
import org.openbridge.app.OpenBridgeApp
import org.openbridge.app.R
import org.openbridge.app.engine.CompanionDecision
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.app.engine.LogKind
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
 * The engine and this service are in one process, so the screens command the running service through
 * [instance] and start it through [start] when it is not running.
 */
class CompanionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null
    private var transferClient: TransferGattClient? = null
    /** A resume arrived while an earlier session was still ending: connect once the session is idle. */
    private var connectWhenIdle = false

    /** stopSelf was called and the instance is going away: a new request must start a new service. */
    @Volatile
    var stopping: Boolean = false
        private set

    private lateinit var engine: CompanionEngine

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        engine = applicationContext.engine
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
        engine.stopFrameDump()
        // The system stopped us, or a session was left behind: a session never runs without this service.
        if (engine.connection.state.value.isActive) engine.connection.endSession()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ starts

    /** The user tapped Connect. With [transferAccounts], the session is a phone-switching one. */
    fun connect(transferAccounts: Set<String>?) {
        if (!goForeground()) return
        engine.connection.connect(transferAccounts)
        sessionUp()
    }

    /** After a boot, an app update or a system restart: connect when the connection setting is on. */
    private fun resume() {
        if (!goForeground()) return
        if (engine.connection.resume() == CompanionDecision.CONNECT) {
            // A run of a moment ago may still be ending; there is room for the new one once it is idle.
            connectWhenIdle = !engine.connection.startSession() && engine.connection.state.value.isActive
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
        engine.startFrameDump()
        observe()
    }

    /** Mirrors the session state into the notification. A session that ends or gives up stops the service. */
    private fun observe() {
        if (observer != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            engine.connection.state.collect { state ->
                engine.connection.noteState(state)
                when {
                    state.isActive -> updateNotification()
                    state is SessionState.Failed -> {
                        engine.log.error("Session failed: ${state.reason}")
                        engine.connection.sessionFailed()
                        stopNow()
                    }
                    connectWhenIdle -> {
                        connectWhenIdle = false
                        if (engine.connection.startSession() && engine.connection.state.value.isActive) {
                            updateNotification()
                        } else {
                            stopNow()
                        }
                    }
                    else -> stopNow()
                }
            }
        }
        observer = job
        job.start()
    }

    private fun stopNow() {
        connectWhenIdle = false
        stopping = true
        engine.proxy.serviceStopped()
        engine.stopNetworkMonitor()
        engine.stopFrameDump()
        observer?.cancel()
        observer = null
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
        true
    } catch (e: RuntimeException) {
        // SecurityException (missing FGS-type prerequisites) or ForegroundServiceStartNotAllowedException.
        engine.log.error("Cannot start foreground service: ${e.message}")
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
                context.engine.log.error("Cannot start the companion service: ${e.message}")
            }
        }
    }
}
