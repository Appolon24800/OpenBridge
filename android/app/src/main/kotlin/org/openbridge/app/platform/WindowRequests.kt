package org.openbridge.app.platform

import android.Manifest
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import org.openbridge.app.ui.MainActivity
import java.lang.ref.WeakReference

/** What only a window can ask or show. Without one, each of these does nothing. */
internal object WindowRequests {
    private const val TAG = "OpenBridge"
    private const val HEALTH_CONNECT_SETTINGS = "android.health.connect.action.HEALTH_CONNECT_SETTINGS"

    @Volatile
    private var window = WeakReference<MainActivity>(null)

    fun attach(activity: MainActivity) {
        window = WeakReference(activity)
    }

    fun detach(activity: MainActivity) {
        if (window.get() === activity) window.clear()
    }

    /** Runs [action] on the main thread with the window, when there is one. */
    fun onWindow(action: MainActivity.() -> Unit) {
        val activity = window.get() ?: return
        activity.runOnUiThread { if (!activity.isDestroyed) activity.action() }
    }

    fun nearby() = onWindow { askNearby(nearbyPermissions()) }

    fun postNotifications() = onWindow {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) askNotifications(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun healthPermissions() = onWindow { askHealth(Health.permissions()) }

    fun showAssociation(dialog: IntentSender) = onWindow { showAssociation(dialog) }

    fun openNotificationAccess() = onWindow { open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }

    fun openBluetoothSettings() = onWindow { open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }

    fun share(chooser: Intent) = onWindow { open(chooser) }

    fun openHealthSettings() = onWindow {
        if (!open(HealthConnectClient.getHealthConnectManageDataIntent(this))) open(Intent(HEALTH_CONNECT_SETTINGS))
    }

    private fun nearbyPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /** Opens a page of the system. False when this phone does not have it. */
    fun MainActivity.open(page: Intent): Boolean = try {
        startActivity(page)
        true
    } catch (e: RuntimeException) {
        // ActivityNotFoundException, or SecurityException for a page this phone keeps to itself.
        Log.w(TAG, "Cannot open ${page.action}: $e")
        false
    }
}
