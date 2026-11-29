package org.openbridge.bridges

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.session.MemoryKeyValueStore

class NotificationAppRulesTest {
    private val store = MemoryKeyValueStore()

    @Test
    fun everyAppIsOnUntilItIsSwitchedOff() {
        val changes = mutableListOf<String>()
        val rules = NotificationAppRules(store) { pkg, allowed -> changes += "$pkg=$allowed" }

        assertTrue(rules.allows("org.example.chat"))
        assertTrue(rules.appsOff.value.isEmpty())

        rules.setAllowed("org.example.chat", false)
        assertFalse(rules.allows("org.example.chat"))
        assertTrue("other apps stay on", rules.allows("org.example.mail"))
        assertEquals(setOf("org.example.chat"), rules.appsOff.value)
        assertEquals("org.example.chat", store.getString("notification_apps_off"))

        // The same set after a restart (a new rules object on the same store).
        val restarted = NotificationAppRules(store)
        assertFalse(restarted.allows("org.example.chat"))

        rules.setAllowed("org.example.chat", true)
        assertTrue(rules.allows("org.example.chat"))
        assertEquals("", store.getString("notification_apps_off"))
        assertEquals(listOf("org.example.chat=false", "org.example.chat=true"), changes)
    }

    @Test
    fun switchingAnUnchangedAppReportsNothing() {
        val changes = mutableListOf<String>()
        val rules = NotificationAppRules(store) { pkg, _ -> changes += pkg }
        rules.setAllowed("org.example.chat", true)
        rules.setAllowed("org.example.chat", false)
        rules.setAllowed("org.example.chat", false)
        assertEquals(listOf("org.example.chat"), changes)
    }

    @Test
    fun theAppsThatPostedAreRemembered() {
        val rules = NotificationAppRules(store)
        rules.notePosted("org.example.mail")
        rules.notePosted("org.example.chat")
        rules.notePosted("org.example.mail")
        assertEquals(setOf("org.example.mail", "org.example.chat"), rules.seenApps.value)
        assertEquals("org.example.chat\norg.example.mail", store.getString("notification_apps_seen"))

        rules.noteActive(listOf("org.example.player", ""))
        assertEquals(setOf("org.example.mail", "org.example.chat", "org.example.player"), rules.seenApps.value)
        assertEquals("org.example.chat\norg.example.mail\norg.example.player", store.getString("notification_apps_seen"))
        assertEquals(rules.seenApps.value, NotificationAppRules(store).seenApps.value)
    }

    @Test
    fun anUninstalledAppIsForgotten() {
        val rules = NotificationAppRules(store)
        rules.notePosted("org.example.gone")
        rules.setAllowed("org.example.gone", false)
        rules.setAllowed("org.example.chat", false)

        rules.forget(listOf("org.example.gone", "org.example.never"))

        assertEquals(setOf("org.example.chat"), rules.appsOff.value)
        assertTrue(rules.seenApps.value.isEmpty())
        assertEquals(setOf("org.example.chat"), NotificationAppRules(store).appsOff.value)
    }

    @Test
    fun storedLinesDecodeToTheSets() {
        assertEquals(emptySet<String>(), NotificationAppRules.decode(null))
        assertEquals(emptySet<String>(), NotificationAppRules.decode("\n  \n"))
        assertEquals(setOf("b", "a"), NotificationAppRules.decode("b\na\nb\n"))
        assertEquals("a\nb", NotificationAppRules.encode(setOf("b", "a", "")))
    }
}
