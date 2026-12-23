package org.openbridge.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.openbridge.app.Native
import org.openbridge.app.OpenBridgeApp
import org.openbridge.app.R
import org.openbridge.app.platform.NetworkReports
import org.openbridge.app.platform.mayNotify
import org.openbridge.app.ui.MainActivity

/**
 * The one foreground service (type connectedDevice) of OpenBridge. It keeps the process alive while Rust
 * holds the link to the watch, and shows the state of that link. Rust starts and stops it through
 * [ServiceControl].
 *
 * START_STICKY: when the system ends the process, the service comes back with a null intent, and Rust
 * applies the same rule as after a boot. Swiping the app away does not stop it.
 */
class CompanionService : Service() {
    private lateinit var network: NetworkReports
    private var foreground = false
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        network = NetworkReports(this)
        ServiceControl.service = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val restarted = intent == null
        if (restarted) ServiceControl.wanted = true
        if (!goForeground()) return START_NOT_STICKY
        if (!ServiceControl.wanted) {
            leave()
            return START_NOT_STICKY
        }
        network.start()
        Native.serviceUp()
        if (restarted) Native.resume()
        return START_STICKY
    }

    override fun onDestroy() {
        if (ServiceControl.service === this) ServiceControl.service = null
        network.stop()
        Native.serviceGone()
        super.onDestroy()
    }

    /** Ends the service. The start id keeps it when Rust asked for a new start that has not arrived yet. */
    fun leave() {
        if (!foreground) return
        foreground = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    fun showText() {
        if (!foreground || !mayNotify(this)) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
    }

    /** Must be the first thing on every start. */
    private fun goForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        foreground = true
        true
    } catch (e: RuntimeException) {
        // SecurityException: a permission of the service type is missing. Or ForegroundServiceStartNotAllowedException.
        Native.serviceFailed("Cannot start the foreground service: ${e.message}")
        stopSelf()
        false
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, OpenBridgeApp.CHANNEL_CONNECTION)
            .setSmallIcon(R.drawable.ic_status)
            .setContentTitle(ServiceControl.notice?.first ?: getString(R.string.app_name))
            .setContentText(ServiceControl.notice?.second ?: getString(R.string.connecting))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private companion object {
        const val NOTIFICATION_ID = 1
    }
}
