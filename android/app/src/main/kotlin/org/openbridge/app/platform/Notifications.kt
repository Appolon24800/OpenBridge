package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.app.Notification
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONObject
import org.openbridge.app.Native

/**
 * The phone's notifications on their way to Rust, and the dismissals on their way back.
 *
 * Reading one draws up to four images, so it happens on a thread of its own, in the order Android
 * reports them. Rust says for each whether it wants it before anything is drawn.
 */
@SuppressLint("StaticFieldLeak") // the listener is let go when Android unbinds it
internal object Notifications {
    private const val TAG = "OpenBridge"
    private const val MAX_DEFERRED = 200

    /** Between two steps of a progress bar on the watch, in ms. */
    private const val PROGRESS_PAUSE = 15_000L

    private val worker by lazy { Handler(HandlerThread("openbridge-notifications").apply { start() }.looper) }

    /** The bound listener, while there is one. */
    @Volatile
    private var listener: NotificationListenerService? = null

    /** Keys dismissed on the watch while no listener was bound. The oldest go first when there are too many. */
    private val deferred = LinkedHashSet<String>()

    /** The keys Rust knows. The end of any other notification says nothing to it. Only the worker uses these. */
    private val reported = HashSet<String>()

    /** When the last step of a progress bar went to Rust, and the newest step that waits. */
    private val stepped = HashMap<String, Long>()
    private val waiting = HashMap<String, Runnable>()

    fun connected(service: NotificationListenerService) {
        val waiting = synchronized(deferred) {
            listener = service
            deferred.toList().also { deferred.clear() }
        }
        waiting.forEach(service::cancelNotification)
        refresh()
        // Android lists the media sessions only to an app with notification access.
        MediaSessions.accessGranted()
    }

    fun disconnected(service: NotificationListenerService) {
        if (listener !== service) return
        listener = null
        worker.post { Native.listenerGone() }
    }

    fun refresh() {
        worker.post { listener?.let(::reportAll) }
    }

    fun posted(sbn: StatusBarNotification, ranking: RankingMap?) {
        worker.post { report(sbn, ranking) }
    }

    fun removed(sbn: StatusBarNotification) {
        worker.post { forget(sbn) }
    }

    fun cancel(key: String) {
        val service = synchronized(deferred) { listener.also { if (it == null) defer(key) } }
        service?.cancelNotification(key)
    }

    /** At once, and never kept for a listener that is not bound: the next alarm of the app has the same key. */
    fun cancelNow(key: String) {
        synchronized(deferred) { listener }?.cancelNotification(key)
    }

    private fun defer(key: String) {
        if (deferred.size >= MAX_DEFERRED) deferred.remove(deferred.first())
        deferred += key
    }

    private fun reportAll(service: NotificationListenerService) {
        val images = Images()
        // The listener can lose its access between the two lines.
        val active = runCatching { service.activeNotifications }.getOrNull() ?: return
        val ranking = runCatching { service.currentRanking }.getOrNull()
        waiting.values.forEach(worker::removeCallbacks)
        waiting.clear()
        stepped.clear()
        reported.clear()
        val notifications = active.filter(::wanted).mapNotNull { sbn ->
            read(sbn, ranking, images)?.also { reported += sbn.key }
        }
        Native.listenerConnected(jsonArray(notifications).toString(), images.all())
    }

    private fun report(sbn: StatusBarNotification, ranking: RankingMap?) {
        // An update can turn a wanted notification into one that is not, such as an ongoing one.
        if (!wanted(sbn)) return forget(sbn)
        if (waits(sbn, ranking)) return
        val images = Images()
        val notification = read(sbn, ranking, images) ?: return
        reported += sbn.key
        Native.notificationPosted(notification.toString(), images.all())
    }

    /**
     * True for a step of a progress bar that comes soon after the last one. The newest step goes when the
     * pause is over. Anything else the app posts, such as the end of a download, goes at once.
     */
    private fun waits(sbn: StatusBarNotification, ranking: RankingMap?): Boolean {
        val key = sbn.key
        waiting.remove(key)?.let(worker::removeCallbacks)
        if (!hasProgress(sbn.notification)) {
            stepped.remove(key)
            return false
        }
        val now = SystemClock.uptimeMillis()
        val left = stepped[key]?.let { it + PROGRESS_PAUSE - now } ?: 0
        if (left <= 0 || key !in reported) {
            stepped[key] = now
            return false
        }
        val step = Runnable { report(sbn, ranking) }
        waiting[key] = step
        worker.postDelayed(step, left)
        return true
    }

    private fun hasProgress(notification: Notification): Boolean {
        val extras = notification.extras ?: return false
        return extras.getInt(Notification.EXTRA_PROGRESS_MAX) > 0 || extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)
    }

    private fun forget(sbn: StatusBarNotification) {
        waiting.remove(sbn.key)?.let(worker::removeCallbacks)
        stepped.remove(sbn.key)
        if (!reported.remove(sbn.key)) return
        NotificationActions.forget(sbn.key)
        val name = jsonObject("package" to sbn.packageName, "id" to sbn.id, "tag" to sbn.tag, "key" to sbn.key)
        Native.notificationRemoved(name.toString())
    }

    private fun wanted(sbn: StatusBarNotification): Boolean = Native.wantsNotification(
        sbn.packageName,
        sbn.notification.flags,
        sbn.notification.extras?.getString(Notification.EXTRA_TEMPLATE),
        sbn.notification.category,
    )

    /** Null when the content of the other app cannot be read: it must not stop the listener. */
    private fun read(sbn: StatusBarNotification, ranking: RankingMap?, images: Images): JSONObject? = try {
        val notification = NotificationReader(sbn, ranking, images).read()
        NotificationActions.remember(sbn)
        notification
    } catch (e: RuntimeException) {
        Log.w(TAG, "Cannot read a notification of ${sbn.packageName}", e)
        null
    }
}

/** The images of one call to Rust. The JSON names each by its index. */
internal class Images {
    private val images = ArrayList<ByteArray>()

    /** The indexes of the images that several notifications share. */
    private val shared = HashMap<String, Int?>()

    fun add(image: ByteArray?): Int? {
        if (image == null) return null
        images += image
        return images.lastIndex
    }

    fun shared(name: String, image: () -> ByteArray?): Int? {
        if (name !in shared) shared[name] = add(image())
        return shared[name]
    }

    fun all(): Array<ByteArray> = images.toTypedArray()
}
