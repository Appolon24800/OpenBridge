package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The proxy watchdog on a clock that is moved by hand. */
class ProxyWatchdogTest {
    private var now = 10_000L
    private val watchdog = ProxyWatchdog(graceMillis = 20_000L, clock = { now })

    @Test
    fun aWatchThatAttachesItsProxyIsLeftAlone() {
        watchdog.listening()
        watchdog.sessionUp()
        now += 4_000L
        watchdog.proxySession()
        now += 60_000L

        assertNull("a watch with its proxy attached has no deadline", watchdog.deadline())
        assertFalse(watchdog.takeBounce())
        assertFalse(watchdog.gaveUp())
    }

    @Test
    fun aConnectedWatchWithoutProxyIsBouncedAfterTheGracePeriod() {
        watchdog.listening()
        watchdog.sessionUp()

        assertEquals(30_000L, watchdog.deadline())
        now = 29_999L
        assertFalse(watchdog.takeBounce())

        now = 30_000L
        assertTrue(watchdog.takeBounce())
    }

    @Test
    fun theGracePeriodStartsWhenBothAreUp() {
        watchdog.sessionUp()
        now = 12_000L
        watchdog.listening()
        assertEquals("the listener came late", 32_000L, watchdog.deadline())

        now = 15_000L
        watchdog.notListening()
        assertNull("nothing to attach to while the listener is down", watchdog.deadline())
        watchdog.listening()
        assertEquals(35_000L, watchdog.deadline())
    }

    @Test
    fun nothingIsAskedWhileTheSessionIsNotUp() {
        watchdog.listening()
        watchdog.sessionUp()
        watchdog.sessionDown()
        now = 50_000L
        assertNull(watchdog.deadline())
        assertFalse(watchdog.takeBounce())

        // The new session gets its own grace period, and its own chance to attach.
        watchdog.sessionUp()
        assertEquals(70_000L, watchdog.deadline())
    }

    @Test
    fun aProxySessionOfAnEarlierSessionDoesNotCountForTheNext() {
        watchdog.listening()
        watchdog.sessionUp()
        watchdog.proxySession()
        watchdog.sessionDown()
        watchdog.sessionUp()
        assertEquals("the proxy of the old link says nothing about the new one", watchdog.deadline(), now + 20_000L)
    }

    @Test
    fun itBouncesTwiceAndThenGivesUp() {
        val two = ProxyWatchdog(graceMillis = 1_000L, maxBounces = 2, clock = { now })
        two.listening()
        two.sessionUp()
        now += 1_000L
        assertTrue(two.takeBounce())

        two.sessionDown()
        two.sessionUp()
        now += 1_000L
        assertTrue(two.takeBounce())

        two.sessionDown()
        two.sessionUp()
        now += 1_000L
        assertFalse("no third bounce", two.takeBounce())
        assertTrue(two.gaveUp())

        two.proxySession()
        assertFalse("a watch that attaches after all is not given up on", two.gaveUp())
    }

    @Test
    fun anAttachedProxyGivesTheBouncesBack() {
        val two = ProxyWatchdog(graceMillis = 1_000L, maxBounces = 2, clock = { now })
        two.listening()
        repeat(3) { round ->
            two.sessionUp()
            now += 1_000L
            assertTrue("first bounce of stuck link $round", two.takeBounce())
            two.sessionDown()
            two.sessionUp()
            now += 1_000L
            assertTrue("second bounce of stuck link $round", two.takeBounce())
            two.sessionDown()
            // The watch attaches on the next link, which later goes stuck again.
            two.sessionUp()
            two.proxySession()
            two.sessionDown()
        }
    }
}
