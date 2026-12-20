package org.openbridge.bridges

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.view.KeyEvent

/**
 * A custom action of the player: what it is called on the buttons, and the id the session knows it by.
 * [showOnWear] is whether the player said a watch shows it: "1", "0", or null when it said nothing.
 */
public data class CustomActionInfo(val name: String, val action: String, val showOnWear: String? = null)

/** One item of a queue as the session lists it. [id] is `QueueItem.getQueueId()`. */
public data class QueueItemInfo(
    val id: Long,
    val mediaId: String = "",
    val title: String = "",
    val subtitle: String = "",
    val description: String = "",
    val mediaUri: String = "",
)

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
    /** `MediaMetadata.METADATA_KEY_MEDIA_ID`, empty when the player sets none. */
    public val mediaId: String = "",
    /** `PlaybackState.getActiveQueueItemId()`, -1 when the player names none. */
    public val queueItemId: Long = -1L,
    /** `PlaybackState.getPlaybackSpeed()`, 1 when the player has no state. */
    public val speed: Float = 1f,
    /** `PlaybackInfo.getPlaybackType()`: 1 the phone itself, 2 a remote group such as a cast speaker. */
    public val playbackType: Int = 1,
    /** The player asked a watch to keep a button free for skipping back, whatever its actions say. */
    public val reserveSlotPrevious: Boolean = false,
    public val reserveSlotNext: Boolean = false,
    /** The queue as the session lists it. Empty when it lists none. */
    public val queue: List<QueueItemInfo> = emptyList(),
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

    /** `PlaybackInfo.getPlaybackType()`: 2 when the session plays to a remote group, else 1. */
    public fun playbackType(): Int = 1

    public fun seekTo(positionMillis: Long)

    /** One step forward or back in the current item. */
    public fun seekForward()

    public fun seekBack()

    public fun customAction(action: String)

    public fun skipToQueueItem(queueId: Long)

    /** The queue as the session lists it. Empty when it lists none or the port does not read it. */
    public fun queue(): List<QueueItemInfo> = emptyList()
}

/** Source of the phone's active media sessions, replaceable by a JVM fake in tests. */
public interface MediaSessionSource {
    /**
     * Calls [listener] with the active sessions, the one the watch shows first, now and on every change of
     * any of them. Empty when there is none.
     */
    public fun start(listener: (List<MediaControllerPort>) -> Unit)
    public fun stop()
}

/**
 * One active session of the phone, as [chooseSession] compares them.
 *
 * @property playing it plays, buffers, fast-forwards or rewinds now.
 * @property lastChange when its playback or metadata changed last, in ms, from any common origin.
 * @property rank its place in Android's list, which puts the session that was active last first.
 */
public data class SessionCandidate(val port: MediaControllerPort, val playing: Boolean, val lastChange: Long, val rank: Int)

/**
 * The session the watch shows, among the phone's active ones: one that plays now, else the one that
 * changed last, else the first of Android's list. Several players can be active at once and stay so
 * while paused (2026-11-29: Resonus and YouTube both `active=true`), and Android announces a change
 * of the list's members only, not that one of them started to play.
 */
public fun chooseSession(candidates: List<SessionCandidate>): MediaControllerPort? =
    (candidates.filter { it.playing }.maxByOrNull { it.lastChange }
        ?: candidates.maxByOrNull { it.lastChange })?.port
        ?: candidates.firstOrNull()?.port

/** Whether a `PlaybackState` state means the session plays now. */
public fun isSessionPlaying(state: Int?): Boolean = state != null && (
    state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING ||
        state == PlaybackState.STATE_FAST_FORWARDING || state == PlaybackState.STATE_REWINDING ||
        state == PlaybackState.STATE_SKIPPING_TO_NEXT || state == PlaybackState.STATE_SKIPPING_TO_PREVIOUS
    )

/**
 * Android adapter around MediaSessionManager and the active MediaControllers. It follows every active
 * session, and reports again when any of them changes its playback or metadata, with the session
 * [chooseSession] picks.
 */
public class AndroidMediaSessionSource(
    context: Context,
    private val listenerComponent: ComponentName,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : MediaSessionSource {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(MediaSessionManager::class.java)
    private val audio = appContext.getSystemService(AudioManager::class.java)
    private val packages = appContext.packageManager
    private var activeListener: MediaSessionManager.OnActiveSessionsChangedListener? = null

    /** Every active session, by controller, in the order Android lists them. */
    private val followed = LinkedHashMap<MediaController, Followed>()
    private val changed = HashMap<MediaController, Long>()
    private var stateListener: ((List<MediaControllerPort>) -> Unit)? = null

    override fun start(listener: (List<MediaControllerPort>) -> Unit) {
        stateListener = listener
        val msm = manager ?: return
        val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { sessions -> follow(sessions.orEmpty()) }
        activeListener = sessionsListener
        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent)
            follow(runCatching { msm.getActiveSessions(listenerComponent) }.getOrDefault(emptyList()))
        } catch (_: SecurityException) {
            follow(emptyList())
        }
    }

    override fun stop() {
        manager?.let { msm ->
            activeListener?.let { runCatching { msm.removeOnActiveSessionsChangedListener(it) } }
        }
        follow(emptyList())
        activeListener = null
        stateListener = null
    }

    /** Follows the sessions in [sessions] and no other, then reports the one that is picked. */
    private fun follow(sessions: List<MediaController>) {
        for (controller in followed.keys.filter { it !in sessions }.toList()) {
            runCatching { controller.unregisterCallback(followed.getValue(controller).callback) }
            followed.remove(controller)
            changed.remove(controller)
        }
        val now = clock()
        // In the order Android lists them, so the list's first session stays the first followed.
        val order = LinkedHashMap<MediaController, Followed>()
        for (controller in sessions) {
            order[controller] = followed[controller] ?: Followed(controller, now).also { changed[controller] = now }
        }
        followed.clear()
        followed.putAll(order)
        report()
    }

    /** A session newly followed: its port and the callback that reports its changes. */
    private inner class Followed(controller: MediaController, now: Long) {
        val port: MediaControllerPort = AndroidMediaControllerPort(controller, appContext, audio, packages, appContext.packageName)
        val callback: MediaController.Callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) = changed(controller)
            override fun onMetadataChanged(metadata: android.media.MediaMetadata?) = changed(controller)
        }.also { runCatching { controller.registerCallback(it) } }
    }

    private fun changed(controller: MediaController) {
        changed[controller] = clock()
        report()
    }

    /** Reports the active sessions, the one [chooseSession] picks first, so that one is the watch's first. */
    private fun report() {
        val sessions = followed.entries.toList()
        val candidates = sessions.mapIndexed { rank, (controller, entry) ->
            SessionCandidate(entry.port, isSessionPlaying(runCatching { controller.playbackState?.state }.getOrNull()), changed[controller] ?: 0L, rank)
        }
        val picked = chooseSession(candidates)
        val ports = candidates.map { it.port }
        stateListener?.invoke(ports.sortedBy { it !== picked })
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

    /** The last album art, keyed by values that remain stable across metadata wrapper objects. */
    private var artworkCache: ArtworkCache? = null

    /**
     * Not the bitmap's identity or generation id: every getMetadata() call unparcels a new Bitmap with a
     * new id. Its size and the track's fields stay the same while the art does.
     */
    private data class ArtworkKey(
        val bitmapSize: Long?,
        val uri: String?,
        val mediaId: String,
        val title: String,
        val artist: String,
        val album: String,
    )

    private data class ArtworkCache(val key: ArtworkKey, val encoded: ByteArray?)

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
        val playing = isSessionPlaying(state)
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
            customActions = playback?.customActions.orEmpty().map { CustomActionInfo(it.name?.toString().orEmpty(), it.action, showOnWear(it)) },
            volume = volume(),
            maxVolume = max,
            muted = isMuted(),
            artwork = artworkOf(metadata),
            mediaId = metadata?.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty(),
            queueItemId = playback?.activeQueueItemId ?: -1L,
            speed = playback?.playbackSpeed ?: 1f,
            playbackType = playbackType(),
            reserveSlotPrevious = reserveSlot(playback, RESERVE_SLOT_PREVIOUS),
            reserveSlotNext = reserveSlot(playback, RESERVE_SLOT_NEXT),
            queue = queue(),
        )
    }

    /** Whether the player asked a watch to keep a button free for a skip (`android.media.playback.ALWAYS_RESERVE_SPACE_FOR.*`). */
    private fun reserveSlot(playback: PlaybackState?, key: String): Boolean =
        playback?.extras?.getBoolean(key, false) == true || playback?.extras?.getBoolean(LEGACY_RESERVE_SLOTS[key].orEmpty(), false) == true

    /** Whether the player said a watch shows a custom action (`android.support.wearable.media.extra.CUSTOM_ACTION_SHOW_ON_WEAR`). */
    private fun showOnWear(action: PlaybackState.CustomAction): String? {
        val extras = action.extras ?: return null
        if (!extras.containsKey(SHOW_ON_WEAR)) return null
        return if (extras.getBoolean(SHOW_ON_WEAR, false)) "1" else "0"
    }

    /** The album art of [metadata] as JPEG for the watch, encoded once per stable artwork key. */
    private fun artworkOf(metadata: android.media.MediaMetadata?): ByteArray? {
        if (metadata == null) return null
        val bitmap = metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART)
        val uri = metadata.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: metadata.getString(android.media.MediaMetadata.METADATA_KEY_ART_URI)
        val key = ArtworkKey(
            bitmapSize = bitmap?.let { (it.width.toLong() shl 32) or it.height.toLong() },
            uri = uri,
            mediaId = metadata.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty(),
            title = metadata.getText(android.media.MediaMetadata.METADATA_KEY_TITLE)?.toString().orEmpty(),
            artist = metadata.getText(android.media.MediaMetadata.METADATA_KEY_ARTIST)?.toString().orEmpty(),
            album = metadata.getText(android.media.MediaMetadata.METADATA_KEY_ALBUM)?.toString().orEmpty(),
        )
        artworkCache?.let { if (it.key == key) return it.encoded }
        val encoded = runCatching { readArtwork(metadata)?.let { encodeArtwork(it) } }.getOrNull()
        artworkCache = ArtworkCache(key, encoded)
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

    /** `PlaybackInfo.getPlaybackType()` of the session: 2 when it plays to a remote group, else 1. */
    override fun playbackType(): Int = runCatching { controller.playbackInfo?.playbackType }.getOrNull() ?: 1

    /** The queue as the session lists it. Reads it each time: it changes with the list the player shows. */
    override fun queue(): List<QueueItemInfo> = runCatching {
        controller.queue.orEmpty().map { item ->
            val description = item.description
            QueueItemInfo(
                id = item.queueId,
                mediaId = description.mediaId.orEmpty(),
                title = description.title?.toString().orEmpty(),
                subtitle = description.subtitle?.toString().orEmpty(),
                description = description.description?.toString().orEmpty(),
                mediaUri = description.mediaUri?.toString().orEmpty(),
            )
        }
    }.getOrDefault(emptyList())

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

    override fun skipToQueueItem(queueId: Long) = controller.transportControls.skipToQueueItem(queueId)
}

/** Where the watch's media app reads a player's request to keep a button free for a skip (`R3/f` of WearMediaSessions). */
private const val RESERVE_SLOT_PREVIOUS: String = "android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_PREVIOUS"
private const val RESERVE_SLOT_NEXT: String = "android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_NEXT"

/** The names the stock phone plugin reads the same request under (`SMediaConstants.EXTRA_RESERVE_SLOT_*`). */
private val LEGACY_RESERVE_SLOTS: Map<String, String> = mapOf(
    RESERVE_SLOT_PREVIOUS to "android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_PREVIOUS",
    RESERVE_SLOT_NEXT to "android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_NEXT",
)

/** The extra with which a player says a watch shows one of its custom actions (`SMediaConstants.EXTRA_CUSTOM_ACTION_SHOW_ON_WEAR`). */
private const val SHOW_ON_WEAR: String = "android.support.wearable.media.extra.CUSTOM_ACTION_SHOW_ON_WEAR"
