package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionPolicyTest {
    private val store = MemorySettingsStore()
    private val policy = CompanionPolicy(store)

    @Test
    fun nothingConnectsByDefault() {
        assertFalse(policy.connectionEnabled)
        assertEquals(CompanionDecision.STOP, policy.resume(hasWatch = true))
    }

    @Test
    fun afterBootUpdateOrRestartTheSavedWatchIsConnectedOnceTheUserConnected() {
        assertEquals(CompanionDecision.CONNECT, policy.userConnect(hasWatch = true))
        assertTrue(policy.connectionEnabled)

        // The same stored setting decides after a boot, an app update, a restart by the system, and when
        // the app is opened: every one of them asks resume().
        assertEquals(CompanionDecision.CONNECT, policy.resume(hasWatch = true))
        assertEquals(CompanionDecision.CONNECT, policy.resume(hasWatch = true))
        assertEquals(CompanionDecision.CONNECT, CompanionPolicy(store).resume(hasWatch = true))
        assertEquals("true", store.getString("connection_enabled"))
    }

    @Test
    fun afterBootNothingConnectsWhenTheUserDisconnected() {
        policy.userConnect(hasWatch = true)

        assertEquals(CompanionDecision.STOP, policy.userDisconnect())
        assertFalse(policy.connectionEnabled)
        assertEquals(CompanionDecision.STOP, policy.resume(hasWatch = true))
    }

    @Test
    fun noWatchMeansNoConnection() {
        assertEquals(CompanionDecision.STOP, policy.userConnect(hasWatch = false))
        assertFalse("Connect without a watch does not turn the setting on", policy.connectionEnabled)

        policy.userConnect(hasWatch = true)
        // The watch was forgotten while the setting was on: switch it off, so nothing starts in a loop.
        assertEquals(CompanionDecision.STOP, policy.resume(hasWatch = false))
        assertFalse(policy.connectionEnabled)
    }

    @Test
    fun aSessionThatGaveUpStaysOffUntilTheUserConnects() {
        policy.userConnect(hasWatch = true)

        assertEquals(CompanionDecision.STOP, policy.sessionFailed())
        assertFalse(policy.connectionEnabled)
        assertEquals(CompanionDecision.STOP, policy.resume(hasWatch = true))

        assertEquals(CompanionDecision.CONNECT, policy.userConnect(hasWatch = true))
    }
}
