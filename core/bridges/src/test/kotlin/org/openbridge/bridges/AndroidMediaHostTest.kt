package org.openbridge.bridges

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.media.DeviceVolume
import org.openbridge.datalayer.media.MediaCommand
import org.openbridge.datalayer.media.MediaMessages

class AndroidMediaHostTest {
    private class FakeController(private var state: MediaState) : MediaControllerPort {
        val calls = mutableListOf<String>()
        override fun snapshot(): MediaState = state
        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun next() { calls += "next" }
        override fun previous() { calls += "previous" }
        override fun dispatchMediaKey(keyCode: Int) { calls += "key:$keyCode" }
        override fun volume(): Int = state.volume
        override fun maxVolume(): Int = state.maxVolume
        override fun setVolume(volume: Int) { calls += "setVolume:$volume" }
        override fun increaseVolume() { calls += "raise" }
        override fun decreaseVolume() { calls += "lower" }
        override fun setMuted(muted: Boolean) { calls += "muted:$muted" }
        override fun isMuted(): Boolean = state.muted
        override fun seekTo(positionMillis: Long) { calls += "seekTo:$positionMillis" }
        override fun seekForward() { calls += "seekForward" }
        override fun seekBack() { calls += "seekBack" }
        override fun customAction(action: String) { calls += "custom:$action" }
        override fun skipToQueueItem(index: Long) { calls += "item:$index" }
    }

    private fun state(state: Int = PlaybackState.STATE_PLAYING, actions: Long = 0L) = MediaState(
        playing = state == PlaybackState.STATE_PLAYING,
        title = "Song",
        artist = "Artist",
        album = "Album",
        positionMillis = 30_000L,
        durationMillis = 240_000L,
        sessionId = "phone:org.example.player",
        packageName = "org.example.player",
        applicationLabel = "Player",
        playbackState = state,
        actions = actions,
        volume = 7,
        maxVolume = 15,
        muted = false,
    )

    @Test
    fun aSessionBecomesTheFieldsTheWatchReads() {
        val info = toSessionInfo(state(actions = PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO))

        assertEquals("phone:org.example.player", info.sessionId)
        assertEquals("org.example.player", info.packageName)
        assertEquals("Player", info.applicationLabel)
        assertEquals(DeviceVolume(0, 15, 7, muted = false), info.volume)
        assertTrue(info.playWhenReady)
        assertEquals(MediaMessages.STATE_READY, info.playbackState)
        assertEquals(30_000L, info.positionMillis)
        assertEquals("Song", info.metadata?.title)
        assertEquals("Artist", info.metadata?.artist)
        assertEquals(240_000L, info.metadata?.durationMillis)
        val commands = info.playerCommands!!
        assertTrue(commands.playPause)
        assertTrue(commands.seekInCurrentMediaItem)
        assertTrue(commands.seekToNextMediaItem)
        assertTrue(commands.seekToPreviousMediaItem)
        assertFalse(commands.seekForward)
        assertTrue("the volume is the phone's, so the watch may set it", commands.setDeviceVolume)
        assertTrue(info.isPlaying == true)
    }

    @Test
    fun aSessionWithoutMediaAndWithoutVolumeStaysMinimal() {
        val info = toSessionInfo(MediaState(false, positionMillis = -1L, durationMillis = -1L, playbackState = PlaybackState.STATE_NONE))

        assertFalse(info.playWhenReady)
        assertEquals(MediaMessages.STATE_IDLE, info.playbackState)
        assertNull(info.positionMillis)
        assertNull(info.metadata?.title)
        assertNull(info.metadata?.durationMillis)
        assertNull(info.volume)
        assertNull(info.applicationLabel)
        assertFalse(info.playerCommands!!.playPause)
    }

    @Test
    fun theFrameworkStatesMapToTheFiveOfTheProtocol() {
        assertEquals(MediaMessages.STATE_IDLE, protocolPlaybackState(PlaybackState.STATE_NONE))
        assertEquals(MediaMessages.STATE_IDLE, protocolPlaybackState(PlaybackState.STATE_ERROR))
        assertEquals(MediaMessages.STATE_ENDED, protocolPlaybackState(PlaybackState.STATE_STOPPED))
        assertEquals(MediaMessages.STATE_READY, protocolPlaybackState(PlaybackState.STATE_PAUSED))
        assertEquals(MediaMessages.STATE_READY, protocolPlaybackState(PlaybackState.STATE_PLAYING))
        assertEquals(MediaMessages.STATE_BUFFERING, protocolPlaybackState(PlaybackState.STATE_BUFFERING))
        assertEquals(MediaMessages.STATE_BUFFERING, protocolPlaybackState(PlaybackState.STATE_CONNECTING))
    }

    @Test
    fun everyCommandReachesThePlayer() {
        val controller = FakeController(state())
        val host = AndroidMediaHost { controller }

        assertTrue(host.apply("phone:org.example.player", MediaCommand.Play(false)))
        assertTrue(host.apply(null, MediaCommand.Play(true)))
        assertTrue(host.apply(null, MediaCommand.SeekToNext))
        assertTrue(host.apply(null, MediaCommand.SeekToPrevious))
        assertTrue(host.apply(null, MediaCommand.SeekToPosition(90_000L)))
        assertTrue(host.apply(null, MediaCommand.SeekForward))
        assertTrue(host.apply(null, MediaCommand.SeekBack))
        assertTrue(host.apply(null, MediaCommand.SetDeviceVolume(25)))
        assertTrue(host.apply(null, MediaCommand.IncreaseDeviceVolume))
        assertTrue(host.apply(null, MediaCommand.DecreaseDeviceVolume))
        assertTrue(host.apply(null, MediaCommand.SetDeviceMuted(true)))
        assertTrue(host.apply(null, MediaCommand.CustomAction("thumbs_up")))
        assertTrue(host.apply(null, MediaCommand.SeekToItem(3)))

        assertEquals(
            listOf("pause", "play", "next", "previous", "seekTo:90000", "seekForward", "seekBack", "setVolume:25", "raise", "lower", "muted:true", "custom:thumbs_up", "item:3"),
            controller.calls,
        )
    }

    @Test
    fun aCommandForAnotherSessionOrWithoutASessionDoesNothing() {
        var current: MediaControllerPort? = null
        val host = AndroidMediaHost { current }
        assertFalse(host.apply(null, MediaCommand.Play(true)))
        assertTrue(host.sessions().isEmpty())

        val controller = FakeController(state())
        current = controller
        assertFalse(host.apply("phone:org.other", MediaCommand.Play(true)))
        assertTrue(controller.calls.isEmpty())
        assertFalse(host.apply(null, MediaCommand.Unknown(13)))
        assertEquals(listOf("phone:org.example.player"), host.sessions().map { it.sessionId })
    }
}
