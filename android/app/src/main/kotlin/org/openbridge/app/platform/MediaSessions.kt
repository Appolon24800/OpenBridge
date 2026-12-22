package org.openbridge.app.platform

import android.content.ComponentName
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.os.Handler
import android.os.Looper
import org.openbridge.app.Native
import org.openbridge.app.Platform
import org.openbridge.app.service.WatchNotificationListener

/**
 * The active media sessions of the phone. Android announces when the list gains or loses a member, and
 * each session announces its own changes; both reach Rust as `Native.mediaChanged`, which then reads
 * [describe]. Rust chooses the session the watch shows.
 *
 * The list is followed on the main thread and read from any.
 */
internal object MediaSessions {
    private val handler = Handler(Looper.getMainLooper())
    private val manager: MediaSessionManager?
        get() = Platform.context.getSystemService(MediaSessionManager::class.java)

    /** Rust asked to follow. Only the main thread reads and writes it and [listening]. */
    private var following = false
    private var listening = false

    /** The followed sessions, in Android's order. */
    @Volatile
    private var sessions: List<FollowedSession> = emptyList()

    /** The number of each session. Android gives a new controller each time; the token stays the same. */
    private val numbers = HashMap<MediaSession.Token, Long>()

    private val listChanged = MediaSessionManager.OnActiveSessionsChangedListener { list -> replace(list.orEmpty()) }

    fun follow(on: Boolean) {
        handler.post {
            if (following == on) return@post
            following = on
            if (on) start() else stop()
        }
    }

    /**
     * The notification listener is bound: a list that Android refused before is there now. Android also
     * drops the listener of an app that loses its access, without a word, so it is registered again.
     */
    fun accessGranted() {
        handler.post {
            if (!following) return@post
            stopListening()
            listen()
        }
    }

    fun describe(): String = jsonArray(sessions.map { it.describe() }).toString()

    /** False when the session is gone or the command is not known. */
    fun command(token: Long, command: String, value: String?): Boolean =
        sessions.firstOrNull { it.number == token }?.command(command, value) ?: false

    private fun start() {
        AudioReports.start(Platform.context)
        listen()
    }

    private fun stop() {
        AudioReports.stop(Platform.context)
        stopListening()
        replace(emptyList())
    }

    private fun stopListening() {
        if (listening) manager?.removeOnActiveSessionsChangedListener(listChanged)
        listening = false
    }

    private fun listen() {
        val manager = manager ?: return
        if (listening) return
        val component = ComponentName(Platform.context, WatchNotificationListener::class.java)
        try {
            manager.addOnActiveSessionsChangedListener(listChanged, component, handler)
            listening = true
            replace(manager.getActiveSessions(component))
        } catch (_: SecurityException) {
            // No notification access yet: accessGranted tries again.
        }
    }

    /** Follows these sessions and no other. One that stays keeps its number, its last change and its art. */
    private fun replace(controllers: List<MediaController>) {
        val before = sessions.associateBy { it.controller.sessionToken }
        val after = controllers.map { controller ->
            before[controller.sessionToken]
                ?: FollowedSession(numberOf(controller), controller).also { it.controller.registerCallback(it, handler) }
        }
        for (gone in sessions - after.toSet()) gone.controller.unregisterCallback(gone)
        sessions = after
        Native.mediaChanged()
    }

    private fun numberOf(controller: MediaController): Long =
        numbers.getOrPut(controller.sessionToken) { numbers.size + 1L }
}
