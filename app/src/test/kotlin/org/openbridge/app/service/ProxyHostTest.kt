package org.openbridge.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.app.bridge.ProxyStatus
import org.openbridge.app.bridge.ProxyStatusKind
import org.openbridge.app.bridge.TransportMode
import org.openbridge.proxy.Flow15RelayEvent

class ProxyHostTest {
    @Test
    fun realModeStartsAndServiceStopStopsListener() {
        val fake = FakeLifecycle()
        val statuses = mutableListOf<ProxyStatus>()
        val host = ProxyHost({ fake }, statuses::add)

        host.reconcile(TransportMode.REAL, enabled = true)
        host.stop()

        assertEquals(1, fake.starts)
        assertEquals(1, fake.stops)
        assertEquals(ProxyStatusKind.DISABLED, statuses.last().kind)
    }

    @Test
    fun disablingToggleStopsListener() {
        val fake = FakeLifecycle()
        val host = ProxyHost({ fake }, {})

        host.reconcile(TransportMode.REAL, enabled = true)
        host.reconcile(TransportMode.REAL, enabled = false)

        assertEquals(1, fake.starts)
        assertEquals(1, fake.stops)
    }

    @Test
    fun devTcpForcesProxyOff() {
        val fake = FakeLifecycle()
        val statuses = mutableListOf<ProxyStatus>()
        val host = ProxyHost({ fake }, statuses::add)

        host.reconcile(TransportMode.DEV_TCP, enabled = true)

        assertEquals(0, fake.starts)
        assertEquals(ProxyStatusKind.DISABLED, statuses.lastOrNull()?.kind ?: ProxyStatusKind.DISABLED)
    }

    @Test
    fun relayEventsUpdateSessionsAndBytes() {
        val fake = FakeLifecycle()
        val statuses = mutableListOf<ProxyStatus>()
        var events: ((Flow15RelayEvent) -> Unit)? = null
        val host = ProxyHost(
            lifecycleFactory = {
                events = it
                fake
            },
            onStatus = statuses::add,
        )

        host.reconcile(TransportMode.REAL, enabled = true)
        events!!.invoke(Flow15RelayEvent.SessionAccepted(4, 1))
        events!!.invoke(Flow15RelayEvent.BytesRelayed(12, 12))
        events!!.invoke(Flow15RelayEvent.SessionClosed(4, 0))

        assertEquals(0, statuses.last().activeSessions)
        assertEquals(12, statuses.last().relayedBytes)
        assertTrue(statuses.any { it.activeSessions == 1 })
    }

    private class FakeLifecycle : ProxyLifecycle {
        var starts = 0
        var stops = 0

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
        }
    }
}
