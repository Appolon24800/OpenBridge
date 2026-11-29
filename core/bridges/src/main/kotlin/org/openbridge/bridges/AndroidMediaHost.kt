// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import android.graphics.Bitmap
import android.media.session.PlaybackState
import org.openbridge.datalayer.media.DeviceVolume
import org.openbridge.datalayer.media.MediaBridge
import org.openbridge.datalayer.media.MediaCommand
import org.openbridge.datalayer.media.MediaMessages
import org.openbridge.datalayer.media.MediaMetadata
import org.openbridge.datalayer.media.MediaSessionInfo
import org.openbridge.datalayer.media.PlayerCommands
import org.openbridge.datalayer.media.QueueItem
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * The phone's side of the media bridge: the active media session as the watch shows it, and the
 * commands of the watch on it. The mapping of the player's actions and state is pure Kotlin, so it is
 * tested; [active] is what [ActiveMediaSession] follows.
 */
public class AndroidMediaHost(private val all: () -> List<MediaControllerPort?>) : MediaBridge.Host {
    /**
     * The album art of the last snapshots, by its key on the wire, for [asset]. The largest message
     * the Wear API takes is 100 KB and every image goes in the same update as every session, so only the
     * first session, the one the watch shows, carries its art. The others name none.
     */
    @Volatile
    private var artwork: Map<String, ByteArray> = emptyMap()

    override fun sessions(): List<MediaSessionInfo> {
        val ports = all().filterNotNull()
        val states = ports.map { it.snapshot() }
        artwork = states.firstOrNull()?.artwork?.let { mapOf(assetKey(it) to it) }.orEmpty()
        val art = artwork.keys.firstOrNull()
        return states.mapIndexed { index, state -> toSessionInfo(state, artworkKey = if (index == 0) art else null) }
    }

    override fun asset(key: String): ByteArray? = artwork[key]

    override fun apply(sessionId: String?, command: MediaCommand): Boolean {
        val ports = all().filterNotNull()
        // A null session id means the first, the one the watch shows.
        val port = if (sessionId == null) ports.firstOrNull() else ports.firstOrNull { it.snapshot().sessionId == sessionId }
        port ?: return false
        return applyCommand(port, command)
    }
}

/** One session of the phone in the words of the protocol (`C0015h`). */
public fun toSessionInfo(state: MediaState, artworkKey: String? = state.artwork?.let(::assetKey)): MediaSessionInfo = MediaSessionInfo(
    sessionId = state.sessionId,
    packageName = state.packageName,
    applicationLabel = state.applicationLabel.takeIf { it.isNotEmpty() },
    volume = if (state.maxVolume > 0) DeviceVolume(0, state.maxVolume, state.volume, state.muted) else null,
    playWhenReady = state.playing,
    playbackState = protocolPlaybackState(state.playbackState),
    positionMillis = state.positionMillis.takeIf { it >= 0L },
    speed = null,
    metadata = MediaMetadata(
        title = state.title.takeIf { it.isNotEmpty() },
        artist = state.artist.takeIf { it.isNotEmpty() },
        durationMillis = state.durationMillis.takeIf { it > 0L },
        artwork = artworkKey,
    ),
    playerCommands = playerCommands(state.actions, state.customActions),
    mediaNotificationActive = null,
    isPlaying = state.playing,
    currentMediaItemIndex = queueWindow(state).second,
    queue = queueWindow(state).first.map { item ->
        QueueItem(
            title = item.title.ifEmpty { null },
            subtitle = item.subtitle.ifEmpty { null },
            description = item.description.ifEmpty { null },
            mediaUri = item.mediaUri.ifEmpty { null },
        )
    },
)

/**
 * The part of the session's queue that goes on the wire, and the index of the current item in it.
 *
 * The watch shows a list only when the index lies inside it (`p081j2.E.o`). The current item is the one
 * whose queue id is the `activeQueueItemId` of the playback state. Without such an item nothing goes, and
 * the watch shows the current track alone. At most [QUEUE_MAX_ITEMS] go, in a window centred on the
 * current item: a Wear message takes 100 KB, and the update carries the album art as well.
 */
public fun queueWindow(state: MediaState): Pair<List<QueueItemInfo>, Int?> {
    val current = state.queue.indexOfFirst { it.id == state.queueItemId }
    if (current < 0) return emptyList<QueueItemInfo>() to null
    val start = (current - QUEUE_MAX_ITEMS / 2).coerceIn(0, (state.queue.size - QUEUE_MAX_ITEMS).coerceAtLeast(0))
    val end = minOf(start + QUEUE_MAX_ITEMS, state.queue.size)
    return state.queue.subList(start, end) to (current - start)
}

/** The most queue items in one update. A choice of OpenBridge, not a captured value. */
public const val QUEUE_MAX_ITEMS: Int = 100

/** The largest side of the album art on the wire, in pixels. The watch face is 480 pixels. */
public const val ARTWORK_MAX_SIDE: Int = 400

/**
 * The largest album art on the wire, in bytes. Inferred: the Wear message API takes 100 KB in one message,
 * and the largest message of the stock phone in the capture of 2026-11-27 is 14.5 KB. What the watch's
 * reader takes in one message is unknown, so the art stays small.
 */
public const val ARTWORK_MAX_BYTES: Int = 32 * 1024

/**
 * The album art as a JPEG for the wire: at most [maxSide] pixels on a side and [maxBytes] bytes. Null when
 * it fits neither.
 */
public fun encodeArtwork(bitmap: Bitmap, maxSide: Int = ARTWORK_MAX_SIDE, maxBytes: Int = ARTWORK_MAX_BYTES): ByteArray? {
    var side = maxSide
    while (side >= 64) {
        val scaled = fit(bitmap, side)
        for (quality in intArrayOf(88, 72, 56)) {
            val out = ByteArrayOutputStream()
            if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= maxBytes) return out.toByteArray()
        }
        side /= 2
    }
    return null
}

private fun fit(bitmap: Bitmap, side: Int): Bitmap {
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= side) return bitmap
    val ratio = side.toDouble() / longest
    return Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1), (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
}

/** The key of an image on the wire: the SHA-1 of its bytes in hex, so the same image has the same key every time. */
public fun assetKey(image: ByteArray): String =
    MessageDigest.getInstance("SHA-1").digest(image).joinToString("") { "%02x".format(it) }

/**
 * The playback state of `android.media.session.PlaybackState` in the protocol's five states.
 *
 * Inferred, not captured: the stock plugin maps media3's Player states one to one (the enum is
 * media3's), and it reads a media3 MediaController. The framework states are placed by meaning: paused,
 * playing and seeking are READY (the protocol tells play from pause by `playWhenReady`), buffering and
 * connecting are BUFFERING, stopped is ENDED, none and error are IDLE.
 */
public fun protocolPlaybackState(state: Int): Int = when (state) {
    PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR -> MediaMessages.STATE_IDLE
    PlaybackState.STATE_STOPPED -> MediaMessages.STATE_ENDED
    PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> MediaMessages.STATE_BUFFERING
    else -> MediaMessages.STATE_READY
}

/**
 * What the watch may show as buttons, from what the player supports. The volume is the phone's, so it is
 * always offered.
 *
 * Next and previous count when the player declares the standard action or offers a custom action for
 * them ([isSkipNext], [isSkipPrevious]). Without them the watch turns its next and previous into a seek of
 * a few seconds (2026-11-29: `seekCurrentMediaItemToPosition` 10 s from the paused position), and with
 * them it sends [MediaCommand.SeekToNext] and [MediaCommand.SeekToPrevious]. Seek back and forward are
 * left out: the stock phone's use of them is not captured.
 */
public fun playerCommands(actions: Long, customActions: List<CustomActionInfo> = emptyList()): PlayerCommands = PlayerCommands(
    playPause = actions and (PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE) != 0L,
    seekInCurrentMediaItem = actions and PlaybackState.ACTION_SEEK_TO != 0L,
    seekToPreviousMediaItem = canSeekToPrevious(actions, customActions),
    seekToPrevious = canSeekToPrevious(actions, customActions),
    seekToNextMediaItem = canSeekToNext(actions, customActions),
    seekToNext = canSeekToNext(actions, customActions),
    seekBack = false,
    seekForward = false,
    setDeviceVolume = true,
    adjustDeviceVolume = true,
)

public fun canSeekToNext(actions: Long, customActions: List<CustomActionInfo>): Boolean =
    actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L || customActions.any(::isSkipNext)

public fun canSeekToPrevious(actions: Long, customActions: List<CustomActionInfo>): Boolean =
    actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L || customActions.any(::isSkipPrevious)

/** Whether a custom action skips to the next item, by its id or its name: `expo.modules.audio.action.SKIP_NEXT`, "Skip Next", "next_track". */
public fun isSkipNext(custom: CustomActionInfo): Boolean {
    val action = letters(custom.action)
    val name = letters(custom.name)
    return NEXT_ENDINGS.any { action.endsWith(it) } || action == "next" || NEXT_ENDINGS.any { name.endsWith(it) } || name == "next"
}

/** Whether a custom action skips back to the previous item, by its id or its name: `...SKIP_PREVIOUS`, "Skip Previous", "previous_track". */
public fun isSkipPrevious(custom: CustomActionInfo): Boolean {
    val action = letters(custom.action)
    val name = letters(custom.name)
    return PREVIOUS_ENDINGS.any { action.endsWith(it) } || action == "previous" || action == "prev" ||
        PREVIOUS_ENDINGS.any { name.endsWith(it) } || name == "previous" || name == "prev"
}

private val NEXT_ENDINGS = listOf("skipnext", "nexttrack", "tracknext")
private val PREVIOUS_ENDINGS = listOf("skipprevious", "previoustrack", "trackprevious")

/** Lower case, letters and digits only, so separators and case of either side do not matter. */
private fun letters(text: String): String = buildString { for (c in text) if (c.isLetterOrDigit()) append(c.lowercaseChar()) }

/** Runs a command of the watch on the phone's session. Returns false for a command that cannot run. */
public fun applyCommand(port: MediaControllerPort, command: MediaCommand): Boolean = when (command) {
    is MediaCommand.Play -> {
        if (command.play) port.play() else port.pause()
        true
    }
    MediaCommand.SeekToNext -> {
        port.next()
        true
    }
    MediaCommand.SeekToPrevious -> {
        port.previous()
        true
    }
    is MediaCommand.SeekToPosition -> {
        port.seekTo(command.positionMillis)
        true
    }
    MediaCommand.SeekForward -> {
        port.seekForward()
        true
    }
    MediaCommand.SeekBack -> {
        port.seekBack()
        true
    }
    is MediaCommand.SetDeviceVolume -> {
        port.setVolume(command.volume)
        true
    }
    MediaCommand.IncreaseDeviceVolume -> {
        port.increaseVolume()
        true
    }
    MediaCommand.DecreaseDeviceVolume -> {
        port.decreaseVolume()
        true
    }
    is MediaCommand.SetDeviceMuted -> {
        port.setMuted(command.muted)
        true
    }
    is MediaCommand.CustomAction -> {
        port.customAction(command.action)
        true
    }
    is MediaCommand.SeekToItem -> {
        port.skipToQueueItem(command.itemIndex.toLong())
        true
    }
    is MediaCommand.Unknown -> false
}

