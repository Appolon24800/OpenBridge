package org.openbridge.app.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.openbridge.app.platform.Notifications

/**
 * The phone's notifications, for the notification bridge. The user enables it in the system settings
 * (notification access). It reports whenever it is bound, so Rust knows what is on the phone when a
 * session with the watch comes up.
 */
class WatchNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() = Notifications.connected(this)

    override fun onListenerDisconnected() = Notifications.disconnected(this)

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) =
        Notifications.posted(sbn, rankingMap)

    override fun onNotificationRemoved(sbn: StatusBarNotification) = Notifications.removed(sbn)
}
