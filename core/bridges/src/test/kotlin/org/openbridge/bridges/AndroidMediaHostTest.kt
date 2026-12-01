package org.openbridge.bridges

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.media.DeviceVolume
import org.openbridge.datalayer.media.MediaCommand
import org.openbridge.datalayer.media.MediaMessages
import org.junit.Assert.assertArrayEquals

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
        override fun skipToQueueItem(queueId: Long) { calls += "item:$queueId" }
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
    fun nextAndPreviousCountWhenThePlayerDeclaresThemOrOffersACustomActionForThem() {
        // resonus on the Pixel 10a, 2026-11-29: actions 7339981, no SKIP_TO_NEXT or SKIP_TO_PREVIOUS bit.
        val resonus = listOf(
            CustomActionInfo("Skip Previous", "expo.modules.audio.action.SKIP_PREVIOUS"),
            CustomActionInfo("Skip Next", "expo.modules.audio.action.SKIP_NEXT"),
            CustomActionInfo("Add to favorites", "expo.modules.audio.action.FAVORITE"),
        )

        val byCustomAction = playerCommands(7339981L, resonus)
        assertTrue(byCustomAction.seekToNext)
        assertTrue(byCustomAction.seekToNextMediaItem)
        assertTrue(byCustomAction.seekToPrevious)
        assertTrue(byCustomAction.seekToPreviousMediaItem)
        assertFalse("fast-forward and rewind are not offered as seek buttons", byCustomAction.seekForward)
        assertFalse(byCustomAction.seekBack)

        val neither = playerCommands(PlaybackState.ACTION_PLAY_PAUSE, resonus.takeLast(1))
        assertFalse(neither.seekToNext)
        assertFalse(neither.seekToPrevious)
    }

    @Test
    fun aCustomActionForASkipIsFoundByItsIdOrItsName() {
        assertTrue(isSkipNext(CustomActionInfo("Suivant", "com.example.player.action.NEXT_TRACK")))
        assertTrue(isSkipNext(CustomActionInfo("Next", "custom-7")))
        assertTrue(isSkipNext(CustomActionInfo("skip next", "custom-7")))
        assertTrue(isSkipPrevious(CustomActionInfo("Précédent", "track.previous")))
        assertTrue(isSkipPrevious(CustomActionInfo("Previous track", "custom-8")))
        assertFalse(isSkipNext(CustomActionInfo("Next up", "queue.open")))
        assertFalse(isSkipNext(CustomActionInfo("Add to favorites", "expo.modules.audio.action.FAVORITE")))
        assertFalse(isSkipPrevious(CustomActionInfo("Add to favorites", "expo.modules.audio.action.FAVORITE")))
    }

    @Test
    fun artworkNamesAnAssetByTheHashOfItsImageAndTheHostHandsTheImageOver() {
        val image = byteArrayOf(1, 2, 3)
        val controller = FakeController(state().copy(artwork = image))
        val host = AndroidMediaHost { listOf(controller) }

        val info = host.sessions().single()

        assertEquals("7037807198c22a7d2b0807371d763779a84fdfcf", info.metadata?.artwork)
        assertArrayEquals(image, host.asset("7037807198c22a7d2b0807371d763779a84fdfcf"))
        assertNull(host.asset("another image"))
        assertNull(toSessionInfo(state()).metadata?.artwork)
    }

    @Test
    fun everyCommandReachesThePlayer() {
        val controller = FakeController(state().copy(queue = List(4) { QueueItemInfo(id = 100L + it) }, queueItemId = 100L))
        val host = AndroidMediaHost { listOf(controller) }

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
            listOf("pause", "play", "next", "previous", "seekTo:90000", "seekForward", "seekBack", "setVolume:25", "raise", "lower", "muted:true", "custom:thumbs_up", "item:103"),
            controller.calls,
        )
    }

    @Test
    fun theQueueGoesWithTheIndexOfItsCurrentItem() {
        fun item(id: Long, title: String) = QueueItemInfo(id = id, title = title, subtitle = "Artist")
        val queue = List(30) { item(100L + it, "Track ${it + 1}") }

        val shown = toSessionInfo(state().copy(queue = queue, queueItemId = 104L))
        assertEquals(4, shown.currentMediaItemIndex)
        assertEquals(List(30) { "Track ${it + 1}" }, shown.queue.map { it.title })
        assertEquals("Artist", shown.queue[0].subtitle)

        // No item named by the playback state: nothing goes, and the watch shows the current track alone.
        val none = toSessionInfo(state().copy(queue = queue, queueItemId = -1L))
        assertNull(none.currentMediaItemIndex)
        assertTrue(none.queue.isEmpty())

        // A long queue is cut to a window around the current item, and the index follows.
        val long = List(1000) { item(it.toLong(), "T$it") }
        val (window, index) = queueWindow(state().copy(queue = long, queueItemId = 900L))
        assertEquals(100, window.size)
        assertEquals("T850", window.first().title)
        assertEquals(50, index)
        val nearTop = queueWindow(state().copy(queue = long, queueItemId = 3L))
        assertEquals(0L, nearTop.first.first().id)
        assertEquals(3, nearTop.second)
    }

    @Test
    fun aQueueSelectionUsesTheIndexWithinTheWindowSentToTheWatch() {
        val queue = List(1_000) { QueueItemInfo(id = 10_000L + it) }
        val controller = FakeController(state().copy(queue = queue, queueItemId = 10_900L))
        val host = AndroidMediaHost { listOf(controller) }

        assertTrue(host.apply(null, MediaCommand.SeekToItem(3)))
        assertFalse(host.apply(null, MediaCommand.SeekToItem(100)))
        assertEquals(listOf("item:10853"), controller.calls)
    }

    @Test
    fun theSessionThatPlaysWinsOverTheOthers() {
        // Resonus and YouTube both active and paused, 2026-11-29. Android's list puts YouTube first.
        val resonus = FakeController(state(PlaybackState.STATE_PAUSED))
        val youtube = FakeController(state(PlaybackState.STATE_PAUSED))
        fun candidate(port: FakeController, playing: Boolean, lastChange: Long, rank: Int) =
            SessionCandidate(port, playing, lastChange, rank)

        // None plays: the one that changed last.
        assertEquals(
            resonus,
            chooseSession(listOf(candidate(youtube, false, 10L, 0), candidate(resonus, false, 20L, 1))),
        )
        // YouTube starts: it wins, whatever changed last and wherever it sits in the list.
        assertEquals(
            youtube,
            chooseSession(listOf(candidate(youtube, true, 30L, 0), candidate(resonus, false, 40L, 1))),
        )
        // Two play: the one that changed last.
        assertEquals(
            resonus,
            chooseSession(listOf(candidate(youtube, true, 30L, 0), candidate(resonus, true, 50L, 1))),
        )
        // Nothing changed yet: Android's order.
        assertEquals(youtube, chooseSession(listOf(candidate(youtube, false, 0L, 0), candidate(resonus, false, 0L, 1))))
        assertNull(chooseSession(emptyList()))

        assertTrue(isSessionPlaying(PlaybackState.STATE_PLAYING))
        assertTrue(isSessionPlaying(PlaybackState.STATE_BUFFERING))
        assertFalse(isSessionPlaying(PlaybackState.STATE_PAUSED))
        assertFalse(isSessionPlaying(null))
    }

    @Test
    fun everyActiveSessionGoesToTheWatchAndACommandFindsItsOwn() {
        val first = FakeController(state().copy(artwork = byteArrayOf(1, 2, 3)))
        val second = FakeController(state().copy(sessionId = "phone:org.youtube", packageName = "org.youtube", applicationLabel = "YouTube", artwork = byteArrayOf(9, 9)))
        val host = AndroidMediaHost { listOf(first, second) }

        val sessions = host.sessions()
        assertEquals(listOf("phone:org.example.player", "phone:org.youtube"), sessions.map { it.sessionId })
        assertEquals("YouTube", sessions[1].applicationLabel)
        // Only the first session carries its art: one message holds everything.
        assertNotNull(sessions[0].metadata?.artwork)
        assertNull(sessions[1].metadata?.artwork)

        assertTrue(host.apply("phone:org.youtube", MediaCommand.Play(true)))
        assertEquals(listOf("play"), second.calls)
        assertTrue(first.calls.isEmpty())
        assertFalse(host.apply("phone:org.other", MediaCommand.Play(true)))
    }

    @Test
    fun aCommandForAnotherSessionOrWithoutASessionDoesNothing() {
        var current: MediaControllerPort? = null
        val host = AndroidMediaHost { listOf(current) }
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
