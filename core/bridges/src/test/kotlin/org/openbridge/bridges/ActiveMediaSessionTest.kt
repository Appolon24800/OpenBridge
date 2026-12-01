package org.openbridge.bridges

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveMediaSessionTest {
    private class FakeSource : MediaSessionSource {
        var listener: ((List<MediaControllerPort>) -> Unit)? = null
        var starts = 0
        var stops = 0

        override fun start(listener: (List<MediaControllerPort>) -> Unit) {
            starts++
            this.listener = listener
        }

        override fun stop() {
            stops++
            listener = null
        }
    }

    private class FakeController : MediaControllerPort {
        override fun snapshot(): MediaState = MediaState(true, title = "Song")
        override fun play() = Unit
        override fun pause() = Unit
        override fun next() = Unit
        override fun previous() = Unit
        override fun dispatchMediaKey(keyCode: Int) = Unit
        override fun volume(): Int = 5
        override fun maxVolume(): Int = 15
        override fun setVolume(volume: Int) = Unit
        override fun increaseVolume() = Unit
        override fun decreaseVolume() = Unit
        override fun setMuted(muted: Boolean) = Unit
        override fun isMuted(): Boolean = false
        override fun seekTo(positionMillis: Long) = Unit
        override fun seekForward() = Unit
        override fun seekBack() = Unit
        override fun customAction(action: String) = Unit
        override fun skipToQueueItem(queueId: Long) = Unit
    }

    @Test
    fun everyReportIsPublishedWithANewRevision() {
        val source = FakeSource()
        val sessions = ActiveMediaSession(source)
        val player = FakeController()
        assertEquals(ActiveMedia(null, 0L), sessions.media.value)
        assertFalse(sessions.running.value)

        sessions.start()
        sessions.start()
        assertEquals("started once", 1, source.starts)
        assertTrue(sessions.running.value)

        val other = FakeController()
        source.listener!!.invoke(listOf(player, other))
        assertEquals(ActiveMedia(player, 1L, listOf(other)), sessions.media.value)
        // The same session reports a change of playback: the port stays, the revision rises.
        source.listener!!.invoke(listOf(player))
        assertEquals(ActiveMedia(player, 2L), sessions.media.value)
        source.listener!!.invoke(emptyList())
        assertEquals(ActiveMedia(null, 3L), sessions.media.value)

        sessions.stop()
        sessions.stop()
        assertEquals("stopped once", 1, source.stops)
        assertEquals(ActiveMedia(null, 4L), sessions.media.value)
        assertFalse(sessions.running.value)
    }

    @Test
    fun aReportAfterStopIsIgnored() {
        val source = FakeSource()
        val sessions = ActiveMediaSession(source)
        val player = FakeController()
        sessions.start()
        val late = source.listener!!
        sessions.stop()

        late.invoke(listOf(player))

        assertNull(sessions.media.value.port)
    }
}
