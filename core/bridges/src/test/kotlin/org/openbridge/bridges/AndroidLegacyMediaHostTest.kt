package org.openbridge.bridges

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.openbridge.datalayer.media.LegacyApp

/** The mapping of a session snapshot to the messages of the legacy media control. */
class AndroidLegacyMediaHostTest {
    private val app = LegacyApp("com.juananzzz.resonus", "Resonus", "1.9.4", "iVBORw0K")

    private val state = MediaState(
        playing = false,
        title = "Waited All Night",
        artist = "Jamie xx",
        album = "In Colour",
        positionMillis = 33277,
        durationMillis = 208334,
        packageName = "com.juananzzz.resonus",
        applicationLabel = "Resonus",
        playbackState = PlaybackState.STATE_PAUSED,
        actions = 950,
        customActions = listOf(CustomActionInfo("Skip Next", "expo.modules.audio.action.SKIP_NEXT", showOnWear = "1")),
        mediaId = "m1",
        queueItemId = 12,
        speed = 0f,
        reserveSlotPrevious = true,
        artwork = byteArrayOf(0xff.toByte(), 0xd8.toByte()),
    )

    @Test
    fun aSnapshotBecomesTheAppTheTrackAndThePlaybackState() {
        assertEquals(app, toLegacyApp(state, "1.9.4", "iVBORw0K"))

        val track = toLegacyTrack(state, app)
        assertEquals("m1", track.mediaId)
        assertEquals("Waited All Night", track.title)
        assertEquals("Jamie xx", track.artist)
        assertEquals("In Colour", track.album)
        assertEquals(208334L, track.durationMillis)
        // The stock plugin sends the art as base64 without line breaks.
        assertEquals("/9g=", track.albumArt)

        val playback = toLegacyPlayback(state, app)
        assertEquals(PlaybackState.STATE_PAUSED, playback.state)
        assertEquals(33277L, playback.positionMillis)
        assertEquals(950L, playback.actions)
        assertEquals(0f, playback.speed)
        assertEquals(12L, playback.queueItemId)
        assertEquals(true, playback.reserveSlotPrev)
        assertEquals(false, playback.reserveSlotNext)
        val action = playback.customActions.single()
        assertEquals(0, action.index)
        assertEquals("Skip Next", action.name)
        assertEquals("expo.modules.audio.action.SKIP_NEXT", action.action)
        assertEquals("1", action.showOnWear)
        assertEquals("", action.icon)
    }

    @Test
    fun whatThePlayerLeftOutIsSentAsTheStockPluginSendsIt() {
        val bare = MediaState(playing = false, packageName = "org.example.player", positionMillis = -1, durationMillis = -1, artwork = null)

        val track = toLegacyTrack(bare, toLegacyApp(bare))
        assertEquals("", track.mediaId)
        assertEquals(0L, track.durationMillis)
        assertEquals("", track.albumArt)
        assertEquals("", track.app.appVersion)
        assertEquals("", track.app.icon)

        val playback = toLegacyPlayback(bare, app)
        assertEquals(0, playback.state)
        assertEquals(0L, playback.positionMillis)
        assertEquals(1f, playback.speed)
        assertEquals(-1L, playback.queueItemId)
        assertEquals(0L, playback.actions)
        assertEquals(emptyList<org.openbridge.datalayer.media.LegacyCustomAction>(), playback.customActions)
    }

    @Test
    fun theQueueKeepsItsItems() {
        val queue = toLegacyQueue(app, listOf(QueueItemInfo(12, "m1", "Waited All Night"), QueueItemInfo(13, mediaId = "m2", title = "Loud Places", subtitle = "Jamie xx")))

        assertEquals(2, queue.items.size)
        assertEquals("Loud Places", queue.items[1].title)
        assertEquals("Jamie xx", queue.items[1].subtitle)
        assertEquals("", queue.title)
    }
}
