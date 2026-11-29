package org.openbridge.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouterTest {
    private var now = 0L
    private val unlocked = mutableListOf<Unit>()

    private fun router(developerUnlocked: Boolean = false) =
        Router(onDeveloperUnlocked = { unlocked += Unit }, clock = { now }, developerUnlocked = developerUnlocked)

    @Test
    fun screensStackAndBackPopsThem() {
        val router = router()
        assertEquals(Screen.Watch, router.current.value)
        assertFalse(router.canGoBack.value)
        assertFalse("back at the home screen leaves the app", router.back())

        router.open(Screen.Internet)
        router.open(Screen.Developer)
        router.open(Screen.Developer)
        assertEquals(Screen.Developer, router.current.value)
        assertTrue(router.canGoBack.value)

        assertTrue(router.back())
        assertEquals(Screen.Internet, router.current.value)
        assertTrue(router.back())
        assertEquals(Screen.Watch, router.current.value)
        assertFalse(router.canGoBack.value)
        assertFalse(router.back())
    }

    @Test
    fun aTabIsNotStackedTwice() {
        val router = router()
        router.openTab(Screen.Internet)
        router.openTab(Screen.Watch)
        assertEquals(Screen.Watch, router.current.value)
        assertFalse("the home tab is the root", router.canGoBack.value)

        router.openTab(Screen.Internet)
        router.open(Screen.Developer)
        router.openTab(Screen.Internet)
        assertEquals(Screen.Internet, router.current.value)
        assertTrue("the tab was in the history: the developer screen was left, the home is behind it", router.back())
        assertEquals(Screen.Watch, router.current.value)
    }

    @Test
    fun sevenTapsOnTheVersionLineOpenTheDeveloperScreenOnce() {
        val router = router()
        repeat(Router.TAPS_TO_UNLOCK - 1) {
            now += 500L
            assertFalse(router.tapVersion())
        }
        assertEquals(Screen.Watch, router.current.value)
        assertFalse(router.developerUnlocked.value)
        assertTrue(unlocked.isEmpty())

        now += 500L
        assertTrue(router.tapVersion())
        assertEquals(Screen.Developer, router.current.value)
        assertTrue(router.developerUnlocked.value)
        assertEquals(1, unlocked.size)

        // Already unlocked: the entry stays, and a later tap just opens the screen.
        router.back()
        now += 500L
        assertTrue(router.tapVersion())
        assertEquals(Screen.Developer, router.current.value)
        assertEquals("the stored unlock is reported once", 1, unlocked.size)
    }

    @Test
    fun tapsFarApartDoNotAddUp() {
        val router = router()
        repeat(20) {
            now += 10_000L
            assertFalse(router.tapVersion())
        }
        assertFalse(router.developerUnlocked.value)

        // A pause starts the count over: the tap after it counts as one.
        now += 10_000L
        assertFalse(router.tapVersion())
        repeat(5) {
            now += 1_000L
            assertFalse(router.tapVersion())
        }
        now += 10_000L
        assertFalse(router.tapVersion())
        repeat(5) {
            now += 1_000L
            assertFalse(router.tapVersion())
        }
        // The seventh tap without a pause opens the screen.
        now += 1_000L
        assertTrue(router.tapVersion())
    }

    @Test
    fun aShellRecreatedOnAnotherScreenCanGoBackToTheHome() {
        val router = Router(initial = Screen.Developer, developerUnlocked = true, clock = { 0L })
        assertEquals(Screen.Developer, router.current.value)
        assertTrue(router.canGoBack.value)
        assertTrue(router.back())
        assertEquals(Screen.Watch, router.current.value)
    }
}
