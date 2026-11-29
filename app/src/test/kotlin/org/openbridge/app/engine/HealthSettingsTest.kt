package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthSettingsTest {
    @Test
    fun bothSwitchesAreStoredOnTheirOwn() {
        val store = MemorySettingsStore(mapOf(HealthSettings.KEY_HEALTH_ENABLED to "false"))
        val settings = HealthSettings(store, LogStore())

        // The sync follows what was stored; the write is on until the user turns it off.
        assertFalse(settings.enabled.value)
        assertTrue(settings.write.value)

        settings.setEnabled(true)
        settings.setWrite(false)
        assertTrue(settings.enabled.value)
        assertFalse(settings.write.value)
        assertEquals("true", store.written[HealthSettings.KEY_HEALTH_ENABLED])
        assertEquals("false", store.written[HealthSettings.KEY_HEALTH_WRITE])

        // A switch set to the value it has writes nothing.
        store.written.clear()
        settings.setEnabled(true)
        settings.setWrite(false)
        assertTrue(store.written.isEmpty())
    }
}
