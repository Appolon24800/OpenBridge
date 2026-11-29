package org.openbridge.bridges

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.view.KeyEvent
import androidx.annotation.RequiresApi
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Snapshot and command operations needed by [MediaBridge]. */
public interface MediaControllerPort {
    public fun snapshot(): MediaState
    public fun play()
    public fun pause()
    public fun next()
    public fun previous()
    public fun dispatchMediaKey(keyCode: Int)
}

/** Source adapter for Android media sessions, replaceable by a JVM fake in tests. */
public interface MediaSessionSource {
    public fun start(listener: (MediaControllerPort?) -> Unit)
    public fun stop()
}

/**
 * Debounces active-session updates and forwards media commands.
 *
 * The bridge sends only the update that caused a callback. It does not replay a state when a data-layer
 * connection reconnects.
 */
public class MediaBridge(
    private val session: BridgeSession,
    private val source: MediaSessionSource,
    private val codec: BridgeCodec = LoopbackCodec(),
    private val debounceMillis: Long = 250L,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "openbridge-media").apply { isDaemon = true }
    },
) : AutoCloseable {
    private val lock = Any()
    private var controller: MediaControllerPort? = null
    private var pending: MediaControllerPort? = null
    private var pendingFuture: ScheduledFuture<*>? = null
    private var running = false

    public fun start() {
        synchronized(lock) {
            if (running) return
            running = true
        }
        source.start { updateController(it) }
    }

    public fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
            controller = null
            pending = null
            pendingFuture?.cancel(false)
            pendingFuture = null
        }
        source.stop()
    }

    public fun onCommand(payload: ByteArray) {
        val command = codec.decodeMediaCommand(payload) ?: return
        val active = synchronized(lock) { controller } ?: return
        when (command) {
            MediaCommand.PLAY -> active.play()
            MediaCommand.PAUSE -> active.pause()
            MediaCommand.NEXT -> active.next()
            MediaCommand.PREVIOUS -> active.previous()
            MediaCommand.VOLUME_UP -> active.dispatchMediaKey(KeyEvent.KEYCODE_VOLUME_UP)
            MediaCommand.VOLUME_DOWN -> active.dispatchMediaKey(KeyEvent.KEYCODE_VOLUME_DOWN)
        }
    }

    override fun close() {
        stop()
        scheduler.shutdownNow()
    }

    private fun updateController(value: MediaControllerPort?) {
        synchronized(lock) {
            if (!running) return
            controller = value
            pending = value
            pendingFuture?.cancel(false)
            pendingFuture = scheduler.schedule({ flush() }, debounceMillis, TimeUnit.MILLISECONDS)
        }
    }

    private fun flush() {
        synchronized(lock) {
            pendingFuture = null
            if (!running || pending == null && controller != null) return
            val value = pending
            pending = null
            val state = value?.snapshot() ?: MediaState.EMPTY
            session.send(BridgePaths.MEDIA, codec.encodeMediaState(state))
        }
    }
}

/** Android adapter around MediaSessionManager and the active MediaController. */
@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
public class AndroidMediaSessionSource(
    context: Context,
    private val listenerComponent: ComponentName,
) : MediaSessionSource {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(MediaSessionManager::class.java)
    private var activeListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var callback: MediaController.Callback? = null
    private var attached: MediaController? = null
    private var stateListener: ((MediaControllerPort?) -> Unit)? = null

    override fun start(listener: (MediaControllerPort?) -> Unit) {
        stateListener = listener
        val msm = manager ?: return
        val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { sessions ->
            attach(sessions?.firstOrNull())
        }
        activeListener = sessionsListener
        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent)
            attach(msm.getActiveSessions(listenerComponent).firstOrNull())
        } catch (_: SecurityException) {
            attach(null)
        }
    }

    override fun stop() {
        manager?.let { msm ->
            activeListener?.let { runCatching { msm.removeOnActiveSessionsChangedListener(it) } }
        }
        detach()
        activeListener = null
        stateListener = null
    }

    private fun attach(controller: MediaController?) {
        detach()
        attached = controller
        if (controller == null) {
            stateListener?.invoke(null)
            return
        }
        val port = AndroidMediaControllerPort(controller)
        val controllerCallback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                stateListener?.invoke(port)
            }

            override fun onMetadataChanged(metadata: android.media.MediaMetadata?) {
                stateListener?.invoke(port)
            }

            override fun onSessionDestroyed() {
                stateListener?.invoke(null)
                detach()
            }
        }
        callback = controllerCallback
        controller.registerCallback(controllerCallback)
        stateListener?.invoke(port)
    }

    private fun detach() {
        attached?.let { controller ->
            callback?.let { runCatching { controller.unregisterCallback(it) } }
        }
        attached = null
        callback = null
    }
}

@RequiresApi(Build.VERSION_CODES.LOLLIPOP)
private class AndroidMediaControllerPort(private val controller: MediaController) : MediaControllerPort {
    override fun snapshot(): MediaState {
        val playback = controller.playbackState
        val metadata = controller.metadata
        val state = playback?.state
        val playing = state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_FAST_FORWARDING ||
            state == PlaybackState.STATE_REWINDING
        return MediaState(
            playing = playing,
            title = metadata?.getText(android.media.MediaMetadata.METADATA_KEY_TITLE)?.toString().orEmpty(),
            artist = metadata?.getText(android.media.MediaMetadata.METADATA_KEY_ARTIST)?.toString().orEmpty(),
            album = metadata?.getText(android.media.MediaMetadata.METADATA_KEY_ALBUM)?.toString().orEmpty(),
            positionMillis = playback?.position ?: -1L,
            durationMillis = metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: -1L,
        )
    }

    override fun play() = controller.transportControls.play()
    override fun pause() = controller.transportControls.pause()
    override fun next() = controller.transportControls.skipToNext()
    override fun previous() = controller.transportControls.skipToPrevious()
    override fun dispatchMediaKey(keyCode: Int) {
        controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }
}
