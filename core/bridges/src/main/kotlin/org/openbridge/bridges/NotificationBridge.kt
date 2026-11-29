package org.openbridge.bridges

import android.app.Notification
import android.os.Build
import android.service.notification.StatusBarNotification
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Sends notification listener events to the peer.
 *
 * The bridge intentionally has no replay step. It remembers only notifications observed during this
 * listener instance, which lets a removal match the UID assigned to its post.
 */
public class NotificationBridge(
    private val session: BridgeSession,
    private val ownPackageName: String,
    private val codec: BridgeCodec = LoopbackCodec(),
    private val minSendIntervalMillis: Long = 50L,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "openbridge-notifications").apply { isDaemon = true }
    },
) : AutoCloseable {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private var nextUid = 1
    private var lastSendMillis = Long.MIN_VALUE
    private var pending: Pending? = null
    private var pendingFuture: ScheduledFuture<*>? = null
    private var running = false

    /** Enables event forwarding for this listener instance. It does not replay existing notifications. */
    public fun start() {
        synchronized(lock) {
            running = true
        }
    }

    /** Stops forwarding and drops pending work. It does not synthesize removal events. */
    public fun stop() {
        synchronized(lock) {
            running = false
            pending = null
            pendingFuture?.cancel(false)
            pendingFuture = null
            entries.clear()
        }
    }

    public fun onPosted(event: NotificationEvent) {
        if (event.packageName == ownPackageName || event.ongoing || event.noClear) return
        synchronized(lock) {
            if (!running) return
            val entry = entries[event.key] ?: Entry(nextUid++)
            val contentHash = event.contentHash()
            if (entry.contentHash == contentHash) return
            entries[event.key] = entry.copy(contentHash = contentHash)
            enqueueLocked(Posted(entry.uid, event))
        }
    }

    public fun onRemoved(key: String) {
        synchronized(lock) {
            if (!running) return
            val entry = entries.remove(key) ?: return
            if (pending?.matches(key) == true) {
                pending = null
                pendingFuture?.cancel(false)
                pendingFuture = null
            }
            enqueueLocked(Removed(entry.uid, key))
        }
    }

    /** Convenience adapter entry point for Android's NotificationListenerService. */
    public fun onPosted(sbn: StatusBarNotification) {
        onPosted(sbn.toBridgeEvent())
    }

    /** Convenience adapter entry point for Android's NotificationListenerService. */
    public fun onRemoved(sbn: StatusBarNotification) {
        onRemoved(sbn.key)
    }

    override fun close() {
        stop()
        scheduler.shutdownNow()
    }

    private fun enqueueLocked(item: Pending) {
        val now = clockMillis()
        val wait = if (lastSendMillis == Long.MIN_VALUE) 0L
        else (minSendIntervalMillis - (now - lastSendMillis)).coerceAtLeast(0L)
        if (wait == 0L) {
            pending = null
            pendingFuture?.cancel(false)
            pendingFuture = null
            sendLocked(item)
        } else {
            pending = item
            if (pendingFuture == null || pendingFuture?.isDone == true) {
                pendingFuture = scheduler.schedule({ flushPending() }, wait, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun flushPending() {
        synchronized(lock) {
            pendingFuture = null
            val item = pending ?: return
            pending = null
            if (running) sendLocked(item)
        }
    }

    private fun sendLocked(item: Pending) {
        val payload = when (item) {
            is Posted -> codec.encodeNotificationPosted(item.uid, item.event)
            is Removed -> codec.encodeNotificationRemoved(item.uid, item.key)
        }
        if (session.send(BridgePaths.NOTIFICATION, payload)) lastSendMillis = clockMillis()
    }

    private data class Entry(val uid: Int, val contentHash: Int? = null)
    private sealed interface Pending {
        fun matches(key: String): Boolean
    }
    private data class Posted(val uid: Int, val event: NotificationEvent) : Pending {
        override fun matches(key: String): Boolean = event.key == key
    }
    private data class Removed(val uid: Int, val key: String) : Pending {
        override fun matches(key: String): Boolean = this.key == key
    }
}

private fun NotificationEvent.contentHash(): Int =
    listOf(packageName, key, title, text, actionTitles).hashCode()

private fun StatusBarNotification.toBridgeEvent(): NotificationEvent {
    val notification = notification
    val extras = notification.extras
    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    val text = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
        ?: extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
    val actions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
        notification.actions?.map { it.title?.toString().orEmpty() }.orEmpty()
    } else {
        emptyList()
    }
    return NotificationEvent(
        packageName = packageName,
        key = key,
        title = title,
        text = text,
        postTimeMillis = postTime,
        actionTitles = actions,
        ongoing = notification.flags and Notification.FLAG_ONGOING_EVENT != 0,
        noClear = notification.flags and Notification.FLAG_NO_CLEAR != 0,
    )
}
