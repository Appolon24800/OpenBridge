package org.openbridge.bridges

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.view.KeyEvent

/** A custom action of the player: what it is called on the buttons, and the id the session knows it by. */
public data class CustomActionInfo(val name: String, val action: String)

/** A media session snapshot of the phone: what is playing, where, and what the player can do. */
public data class MediaState(
    /** It plays, buffers, fast-forwards or rewinds (not paused). */
    public val playing: Boolean,
    public val title: String = "",
    public val artist: String = "",
    public val album: String = "",
    public val positionMillis: Long = -1L,
    public val durationMillis: Long = -1L,
    /** A stable name of the session for the wire, empty when there is none. */
    public val sessionId: String = "",
    public val packageName: String = "",
    public val applicationLabel: String = "",
    /** `android.media.session.PlaybackState.getState()` of the session, 0 (none) when it has no state. */
    public val playbackState: Int = 0,
    /** The `PlaybackState.ACTION_*` bits the player supports. */
    public val actions: Long = 0L,
    /** The custom actions the player offers, in its order. */
    public val customActions: List<CustomActionInfo> = emptyList(),
    public val volume: Int = 0,
    public val maxVolume: Int = 0,
    public val muted: Boolean = false,
    /** The album art as a JPEG of at most [ARTWORK_MAX_BYTES] bytes, or null when the player shows none. */
    public val artwork: ByteArray? = null,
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

    /** Skips to the next item: the session's own action when it declares one, else its custom action for it, else the media key. */
    public fun next()

    /** Skips back to the previous item, found the same way as [next]. */
    public fun previous()

    public fun dispatchMediaKey(keyCode: Int)

    /** The media volume, from 0 to [maxVolume]. */
    public fun volume(): Int

    public fun maxVolume(): Int

    /** Sets the media volume, from 0 to [maxVolume]. Values outside are cut to the range. */
    public fun setVolume(volume: Int)

    public fun increaseVolume()

    public fun decreaseVolume()

    public fun setMuted(muted: Boolean)

    public fun isMuted(): Boolean

    public fun seekTo(positionMillis: Long)

    /** One step forward or back in the current item. */
    public fun seekForward()

    public fun seekBack()

    public fun customAction(action: String)

    public fun skipToQueueItem(index: Long)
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
    private val packages = appContext.packageManager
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
        val port = AndroidMediaControllerPort(controller, appContext, audio, packages, appContext.packageName)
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
    private val context: Context,
    private val audio: AudioManager?,
    private val packages: PackageManager,
    private val ownPackage: String,
) : MediaControllerPort {
    private val packageName: String = runCatching { controller.packageName }.getOrDefault("")

    /** The session's id for the wire: the package of its app. One session per app is bridged. */
    private val sessionId: String = "phone:$packageName"

    /** The last album art, with the metadata it came from. */
    private var artworkCache: Pair<android.media.MediaMetadata, ByteArray?>? = null

    /**
     * Skips to the next item: the session's own action when it has one, else its custom action for it, else
     * the media key. [matches] tells a custom action for this skip from the others.
     */
    private fun skip(actionFlag: Long, keyCode: Int, standard: () -> Unit, matches: (CustomActionInfo) -> Boolean) {
        val playback = runCatching { controller.playbackState }.getOrNull()
        val custom = playback?.customActions?.firstOrNull { matches(CustomActionInfo(it.name?.toString().orEmpty(), it.action)) }
        when {
            playback != null && playback.actions and actionFlag != 0L -> standard()
            custom != null -> controller.transportControls.sendCustomAction(custom.action, custom.extras)
            else -> dispatchMediaKey(keyCode)
        }
    }

    override fun next() = skip(
        actionFlag = PlaybackState.ACTION_SKIP_TO_NEXT,
        keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
        standard = controller.transportControls::skipToNext,
        matches = ::isSkipNext,
    )

    override fun previous() = skip(
        actionFlag = PlaybackState.ACTION_SKIP_TO_PREVIOUS,
        keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        standard = controller.transportControls::skipToPrevious,
        matches = ::isSkipPrevious,
    )

    override fun snapshot(): MediaState {
        val playback = runCatching { controller.playbackState }.getOrNull()
        val metadata = runCatching { controller.metadata }.getOrNull()
        val state = playback?.state ?: 0
        val playing = state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_FAST_FORWARDING ||
            state == PlaybackState.STATE_REWINDING ||
            state == PlaybackState.STATE_SKIPPING_TO_NEXT ||
            state == PlaybackState.STATE_SKIPPING_TO_PREVIOUS
        val max = maxVolume()
        return MediaState(
            playing = playing,
            title = metadata?.getText(android.media.MediaMetadata.METADATA_KEY_TITLE)?.toString().orEmpty(),
            artist = metadata?.getText(android.media.MediaMetadata.METADATA_KEY_ARTIST)?.toString().orEmpty(),
            album = metadata?.getText(android.media.MediaMetadata.METADATA_KEY_ALBUM)?.toString().orEmpty(),
            positionMillis = playback?.position ?: -1L,
            durationMillis = metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: -1L,
            sessionId = sessionId,
            packageName = packageName,
            applicationLabel = applicationLabel(packageName),
            playbackState = state,
            actions = playback?.actions ?: 0L,
            customActions = playback?.customActions.orEmpty().map { CustomActionInfo(it.name?.toString().orEmpty(), it.action) },
            volume = volume(),
            maxVolume = max,
            muted = isMuted(),
            artwork = artworkOf(metadata),
        )
    }

    /**
     * The album art of [metadata] as JPEG for the watch. The session's own bitmap when it carries one, else
     * the image its URI names when this app may open it. Encoded once per metadata object, since the
     * watch asks for a new snapshot after every change.
     */
    private fun artworkOf(metadata: android.media.MediaMetadata?): ByteArray? {
        if (metadata == null) return null
        artworkCache?.let { (source, encoded) -> if (source === metadata) return encoded }
        val encoded = runCatching { readArtwork(metadata)?.let { encodeArtwork(it) } }.getOrNull()
        artworkCache = metadata to encoded
        return encoded
    }

    private fun readArtwork(metadata: android.media.MediaMetadata): Bitmap? {
        metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)?.let { return it }
        metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART)?.let { return it }
        for (key in arrayOf(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART_URI, android.media.MediaMetadata.METADATA_KEY_ART_URI)) {
            // A URI is the player's to share: opening it may be refused.
            val uri = metadata.getString(key)?.let(Uri::parse) ?: continue
            val bitmap = runCatching { context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } }.getOrNull()
            if (bitmap != null) return bitmap
        }
        return null
    }

    private fun applicationLabel(name: String): String = runCatching {
        packages.getApplicationLabel(packages.getApplicationInfo(name, 0)).toString()
    }.getOrDefault(name)

    override fun play() = controller.transportControls.play()
    override fun pause() = controller.transportControls.pause()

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

    override fun increaseVolume() {
        audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
    }

    override fun decreaseVolume() {
        audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
    }

    override fun setMuted(muted: Boolean) {
        audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
    }

    override fun isMuted(): Boolean = audio?.isStreamMute(AudioManager.STREAM_MUSIC) ?: false

    override fun seekTo(positionMillis: Long) = controller.transportControls.seekTo(positionMillis)

    override fun seekForward() = dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)

    override fun seekBack() = dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_REWIND)

    override fun customAction(action: String) = controller.transportControls.sendCustomAction(action, null)

    override fun skipToQueueItem(index: Long) = controller.transportControls.skipToQueueItem(index)
}
