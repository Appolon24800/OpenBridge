package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.openbridge.datalayer.health.HealthCapability
import org.openbridge.datalayer.health.HealthEnvelope

class HealthStatusTest {
    @Test
    fun countsWhatTheWatchSends() {
        val first = HealthEnvelope.decode("{\"message\":\"REQUEST\",\"type\":\"sleep\",\"sequence_num\":1,\"body\":\"{}\"}")!!
        var status = HealthStatus().received(first, now = 10L)
        assertEquals(HealthStatus(messages = 1, lastMessage = "REQUEST sleep", lastAtMillis = 10L), status)

        status = status.received(HealthEnvelope.decode("{\"body\":\"{}\"}")!!, now = 20L)
        assertEquals(2, status.messages)
        // A message with neither kind nor type empties the line; one of the two is shown alone.
        assertNull(status.lastMessage)
        assertEquals(20L, status.lastAtMillis)
        assertNull(status.watch)
        assertEquals("RESPONSE", status.copy().received(HealthEnvelope.decode("{\"message\":\"RESPONSE\"}")!!).lastMessage)
        assertEquals("sleep", status.received(HealthEnvelope.decode("{\"type\":\"sleep\"}")!!).lastMessage)
    }

    @Test
    fun namesTheWatchFromItsCapability() {
        val status = HealthStatus()
            .described(HealthCapability.decode("{\"model_number\":\"SM-R960\",\"model_name\":\"Galaxy Watch6 Classic\"}")!!)
        assertEquals("SM-R960 Galaxy Watch6 Classic", status.watch)

        // One value shown twice is shown once.
        assertEquals("SM-R960", status.copy().described(HealthCapability.decode("{\"model_number\":\"SM-R960\",\"model_name\":\"SM-R960\"}")!!).watch)
    }
}
