package org.openbridge.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationsModelTest {
    private val installed = mapOf(
        "org.example.mail" to "Mail",
        "org.example.chat" to "Chat",
        "org.example.player" to "Player",
        "org.example.maps" to "Maps",
    )

    @Test
    fun appsThatPostedComeFirstAndEveryAppIsOnUnlessSwitchedOff() {
        val list = notificationAppList(
            seen = setOf("org.example.player", "org.example.mail"),
            appsOff = setOf("org.example.player", "org.example.maps"),
            installed = installed,
        )

        assertEquals(
            listOf("org.example.mail", "org.example.player", "org.example.chat", "org.example.maps"),
            list.rows.map { it.packageName },
        )
        assertEquals(listOf(true, true, false, false), list.rows.map { it.posted })
        assertEquals(listOf(true, false, true, false), list.rows.map { it.allowed })
        assertEquals(listOf("Mail", "Player", "Chat", "Maps"), list.rows.map { it.label })
        assertTrue(list.uninstalled.isEmpty())
    }

    @Test
    fun anAppThatIsGoneIsNotListedAndIsReported() {
        val list = notificationAppList(
            seen = setOf("org.example.gone", "org.example.mail"),
            appsOff = setOf("org.example.gone", "org.example.left"),
            installed = installed,
        )

        assertEquals(listOf("org.example.mail", "org.example.chat", "org.example.maps", "org.example.player"), list.rows.map { it.packageName })
        assertEquals(setOf("org.example.gone", "org.example.left"), list.uninstalled)
    }

    @Test
    fun withoutAnyPostedAppTheListIsTheInstalledAppsByName() {
        val list = notificationAppList(seen = emptySet(), appsOff = emptySet(), installed = installed)

        assertEquals(listOf("org.example.chat", "org.example.mail", "org.example.maps", "org.example.player"), list.rows.map { it.packageName })
        assertFalse(list.rows.any { it.posted })
        assertTrue(list.rows.all { it.allowed })
    }

    @Test
    fun installedSystemAppsAreKeptForUninstallDetectionButNotShownWithoutLauncherEntry() {
        val list = notificationAppList(
            seen = setOf("org.example.system"),
            appsOff = setOf("org.example.carrier"),
            installed = installed + mapOf("org.example.system" to "System UI", "org.example.carrier" to "Carrier"),
            launcherPackages = installed.keys,
        )

        assertEquals(listOf("org.example.system", "org.example.chat", "org.example.mail", "org.example.maps", "org.example.player"), list.rows.map { it.packageName })
        assertTrue(list.uninstalled.isEmpty())
    }
}
