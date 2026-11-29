package org.openbridge.app.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.openbridge.app.bridge.LogKind
import org.openbridge.app.bridge.TransportMode
import org.openbridge.app.bridge
import java.util.concurrent.ConcurrentHashMap

/**
 * Notification capture for the bridges. Enabled by the user in system settings (see the Settings screen
 * shortcut).
 *
 * To the real watch, every notification goes through the bridger ([org.openbridge.bridges.AndroidBridger]):
 * one data item per notification, which the watch's WearServices turns into a notification there. What
 * the watch sends back (dismissals, actions) is handled there too.
 *
 * The loopback payload of the Dev TCP mode (the fake watch of the test server) is sent in that mode only.
 */
class WatchNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
        bridge.log(LogKind.INFO, "Notification listener connected")
        if (bridge.bridgerEnabled.value) bridge.bridger.listenerConnected(this)
        // Keys dismissed on the watch while no listener was bound: dismiss them now that we can.
        val deferred = deferredDismissals.toList()
        deferredDismissals.clear()
        deferred.forEach(::cancelNotification)
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        bridge.log(LogKind.INFO, "Notification listener disconnected")
    }

    @Deprecated("Deprecated in Java")
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        onNotificationPosted(sbn, null)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        if (sbn.packageName == packageName) return
        if (bridge.bridgerEnabled.value) bridge.bridger.posted(sbn, rankingMap)
        if (bridge.mode.value == TransportMode.DEV_TCP) bridge.notificationBridge.onPosted(sbn)
        bridge.log(LogKind.INFO, "NLS posted: ${sbn.packageName} id=${sbn.id}")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        if (bridge.bridgerEnabled.value) bridge.bridger.removed(sbn)
        if (bridge.mode.value == TransportMode.DEV_TCP) bridge.notificationBridge.onRemoved(sbn)
        bridge.log(LogKind.INFO, "NLS removed: ${sbn.packageName} id=${sbn.id}")
    }

    /** Dismissal reasons for which the notification is gone for good, so it must go on the watch too. */
    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) {
        onNotificationRemoved(sbn)
    }

    companion object {
        /** The bound listener, while there is one. */
        @Volatile
        private var instance: WatchNotificationListener? = null

        /** Keys of notifications dismissed on the watch while no listener was bound. */
        private val deferredDismissals: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Dismisses the phone notification with this key, for a notification the user dismissed on the watch. */
        fun cancel(key: String) {
            val listener = instance
            if (listener != null) listener.cancelNotification(key) else deferredDismissals += key
        }
    }
}
