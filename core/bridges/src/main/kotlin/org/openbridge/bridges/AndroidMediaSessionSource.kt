package org.openbridge.bridges

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.view.KeyEvent

/** A media session snapshot of the phone: what is playing and where. */
public data class MediaState(
    public val playing: Boolean,
    public val title: String = "",
    public val artist: String = "",
    public val album: String = "",
    public val positionMillis: Long = -1L,
    public val durationMillis: Long = -1L,
) {
    public companion object {
        public val EMPTY: MediaState = MediaState(false)
    }
}

/**
 * Snapshot and command operations on one media session, and the phone's media volume, which is the
 * stream the session plays on.
 */
public interface MediaControllerPort {
    public fun snapshot(): MediaState

    public fun play()

    public fun pause()

    public fun next()

    public fun previous()

    public fun dispatchMediaKey(keyCode: Int)

    /** The media volume, from 0 to [maxVolume]. */
    public fun volume(): Int

    public fun maxVolume(): Int

    /** Sets the media volume, from 0 to [maxVolume]. Values outside are cut to the range. */
    public fun setVolume(volume: Int)
}

/** Source of the phone's active media session, replaceable by a JVM fake in tests. */
public interface MediaSessionSource {
    /** Calls [listener] with the active session, or null when there is none, now and on every change. */
    public fun start(listener: (MediaControllerPort?) -> Unit)
    public fun stop()
}

/** Android adapter around MediaSessionManager and the active MediaController. */
public class AndroidMediaSessionSource(
    context: Context,
    private val listenerComponent: ComponentName,
) : MediaSessionSource {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(MediaSessionManager::class.java)
    private val audio = appContext.getSystemService(AudioManager::class.java)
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
        val port = AndroidMediaControllerPort(controller, audio)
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

private class AndroidMediaControllerPort(
    private val controller: MediaController,
    private val audio: AudioManager?,
) : MediaControllerPort {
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

    override fun volume(): Int = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0

    override fun maxVolume(): Int = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0

    override fun setVolume(volume: Int) {
        val manager = audio ?: return
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, volume.coerceIn(0, manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)), 0)
    }
}
