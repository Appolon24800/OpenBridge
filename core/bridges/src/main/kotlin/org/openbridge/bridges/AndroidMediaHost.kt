// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import android.media.session.PlaybackState
import org.openbridge.datalayer.media.DeviceVolume
import org.openbridge.datalayer.media.MediaBridge
import org.openbridge.datalayer.media.MediaCommand
import org.openbridge.datalayer.media.MediaMessages
import org.openbridge.datalayer.media.MediaMetadata
import org.openbridge.datalayer.media.MediaSessionInfo
import org.openbridge.datalayer.media.PlayerCommands

/**
 * The phone's side of the media bridge: the active media session as the watch shows it, and the
 * commands of the watch on it. The mapping of the player's actions and state is pure Kotlin, so it is
 * tested; [active] is what [ActiveMediaSession] follows.
 */
public class AndroidMediaHost(private val active: () -> MediaControllerPort?) : MediaBridge.Host {
    override fun sessions(): List<MediaSessionInfo> = active()?.let { listOf(toSessionInfo(it.snapshot())) } ?: emptyList()

    override fun apply(sessionId: String?, command: MediaCommand): Boolean {
        val port = active() ?: return false
        val wanted = sessionId
        if (wanted != null && wanted != port.snapshot().sessionId) return false
        return applyCommand(port, command)
    }
}

/** One session of the phone in the words of the protocol (`C0015h`). */
public fun toSessionInfo(state: MediaState): MediaSessionInfo = MediaSessionInfo(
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
    ),
    playerCommands = playerCommands(state.actions),
    mediaNotificationActive = null,
    isPlaying = state.playing,
)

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

/** What the watch may show as buttons, from the actions the player supports. The volume is the phone's, so it is always offered. */
public fun playerCommands(actions: Long): PlayerCommands = PlayerCommands(
    playPause = actions and (PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE) != 0L,
    seekInCurrentMediaItem = actions and PlaybackState.ACTION_SEEK_TO != 0L,
    seekToPreviousMediaItem = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
    seekToPrevious = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
    seekToNextMediaItem = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
    seekToNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
    seekBack = false,
    seekForward = false,
    setDeviceVolume = true,
    adjustDeviceVolume = true,
)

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

