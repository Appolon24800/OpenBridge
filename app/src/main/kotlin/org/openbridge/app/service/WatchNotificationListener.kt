package org.openbridge.app.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.openbridge.app.engine.LogKind
import org.openbridge.app.engine.engine
import java.util.LinkedHashSet

/**
 * Notification capture for the notification bridge. Enabled by the user in the system settings
 * (notification access).
 *
 * Every notification goes through the bridger ([org.openbridge.bridges.AndroidBridger]): one data item
 * per notification, which the watch's WearServices turns into a notification there. What the watch sends
 * back (dismissals, actions) is handled there too. The items only go out while a data-layer session is
 * up; the listener feeds the bridger whenever it is bound, so the bridger knows what is on the phone
 * when a session comes up.
 */
class WatchNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
        engine.log.info("Notification listener connected")
        // The apps with a notification now are the first ones the Notifications screen offers.
        engine.notification.noteActive(activeNotifications.map { it.packageName })
        if (engine.notification.enabled.value) engine.bridger.listenerConnected(this)
        // Keys dismissed on the watch while no listener was bound: dismiss them now that we can.
        val deferred = synchronized(deferredDismissals) {
            val copy = deferredDismissals.toList()
            deferredDismissals.clear()
            copy
        }
        deferred.forEach(::cancelNotification)
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        engine.bridger.listenerDisconnected()
        engine.log.info("Notification listener disconnected")
    }

    @Deprecated("Deprecated in Java")
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        onNotificationPosted(sbn, null)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        if (sbn.packageName == packageName) return
        engine.notification.notePosted(sbn.packageName)
        if (engine.notification.enabled.value) engine.bridger.posted(sbn, rankingMap)
        engine.log.info("NLS posted: ${sbn.packageName} id=${sbn.id}")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        if (engine.notification.enabled.value) engine.bridger.removed(sbn)
        engine.log.info("NLS removed: ${sbn.packageName} id=${sbn.id}")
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
        private const val MAX_DEFERRED_DISMISSALS = 200
        private val deferredDismissals = LinkedHashSet<String>()

        /** Dismisses the phone notification with this key, for a notification the user dismissed on the watch. */
        fun cancel(key: String) {
            val listener = instance
            if (listener != null) {
                listener.cancelNotification(key)
            } else {
                synchronized(deferredDismissals) {
                    if (deferredDismissals.size >= MAX_DEFERRED_DISMISSALS) {
                        deferredDismissals.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
                    }
                    deferredDismissals += key
                }
            }
        }
    }
}
