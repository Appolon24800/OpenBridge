package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.bridges.NotificationAppRules
import org.openbridge.datalayer.session.MemoryKeyValueStore
import org.openbridge.proxy.ActiveNetworkState
import org.openbridge.proxy.Flow15RelayEvent
import java.util.concurrent.atomic.AtomicInteger

class NotificationSettingsTest {
    @Test
    fun theSwitchIsOnByDefaultAndKept() {
        val store = MemorySettingsStore()
        val changes = mutableListOf<Boolean>()
        val settings = NotificationSettings(store, LogStore(), NotificationAppRules(MemoryKeyValueStore()), onEnabledChanged = { changes += it })

        assertTrue(settings.enabled.value)

        settings.setEnabled(false)
        settings.setEnabled(false)
        assertEquals(listOf(false), changes)
        assertFalse(NotificationSettings(store, LogStore(), NotificationAppRules(MemoryKeyValueStore())).enabled.value)
        assertEquals("false", store.getString("bridger_enabled"))

        settings.setEnabled(true)
        assertEquals(listOf(false, true), changes)
        assertTrue(NotificationSettings(store, LogStore(), NotificationAppRules(MemoryKeyValueStore())).enabled.value)
    }

    @Test
    fun thePerAppSwitchesAreTheBridgersFilter() {
        val store = MemorySettingsStore()
        val rulesStore = MemoryKeyValueStore()
        val switches = mutableListOf<String>()
        val settings = NotificationSettings(
            store, LogStore(),
            NotificationAppRules(rulesStore) { pkg, allowed -> switches += "$pkg=$allowed" },
        )

        assertTrue(settings.isAppAllowed("org.example.chat"))
        settings.setAppAllowed("org.example.chat", false)
        assertFalse(settings.isAppAllowed("org.example.chat"))
        assertFalse("the bridger reads the same rules object", settings.rules.allows("org.example.chat"))
        assertEquals(listOf("org.example.chat=false"), switches)

        settings.notePosted("org.example.mail")
        assertEquals(setOf("org.example.mail"), settings.rules.seenApps.value)
        settings.noteActive(listOf("org.example.player"))
        assertEquals(setOf("org.example.mail", "org.example.player"), settings.rules.seenApps.value)
        assertEquals("org.example.chat", rulesStore.getString("notification_apps_off"))
        assertEquals("org.example.mail\norg.example.player", rulesStore.getString("notification_apps_seen"))
    }
}

class ProxyControllerTest {
    private class FakeLifecycle : ProxyLifecycle {
        val starts = AtomicInteger()
        val stops = AtomicInteger()
        val networkChanges = AtomicInteger()
        override fun networkChanged() {
            networkChanges.incrementAndGet()
        }

        override fun start() {
            starts.incrementAndGet()
        }

        override fun stop() {
            stops.incrementAndGet()
        }
    }

    private class Rig(lifecycle: FakeLifecycle = FakeLifecycle(), stored: Map<String, String> = emptyMap()) {
        val store = MemorySettingsStore(stored)
        val log = LogStore()
        var events: ((Flow15RelayEvent) -> Unit)? = null
        var now = 1_000L
        val controller = ProxyController(
            store = store,
            lifecycleFactory = { events = it; lifecycle },
            log = log,
            clock = { now },
            persistIntervalMillis = 2_000L,
        )
    }

    @Test
    fun theListenerRunsOnlyWhileTheServiceIsUpAndTheSwitchIsOn() {
        val fake = FakeLifecycle()
        val rig = Rig(fake)
        assertTrue("the switch is on by default", rig.controller.enabled.value)

        rig.controller.setEnabled(true)
        assertEquals("nothing without the service", 0, fake.starts.get())

        rig.controller.serviceStarted()
        assertEquals(1, fake.starts.get())
        assertEquals(ProxyStatusKind.LISTENING, rig.controller.status.value.kind)

        rig.controller.serviceStarted()
        assertEquals("the service starting again changes nothing", 1, fake.starts.get())

        rig.controller.setEnabled(false)
        assertEquals(1, fake.stops.get())
        assertEquals(ProxyStatusKind.DISABLED, rig.controller.status.value.kind)
        assertEquals("false", rig.store.getString("proxy_enabled"))

        rig.controller.setEnabled(true)
        assertEquals(2, fake.starts.get())
        assertEquals("true", rig.store.getString("proxy_enabled"))

        rig.controller.serviceStopped()
        assertEquals(2, fake.stops.get())
        assertEquals(ProxyStatusKind.DISABLED, rig.controller.status.value.kind)
        assertEquals(2, fake.starts.get())
    }

    @Test
    fun aStoredOffSwitchStaysOffWhenTheServiceComesUp() {
        val fake = FakeLifecycle()
        val rig = Rig(fake, stored = mapOf("proxy_enabled" to "false"))
        assertFalse(rig.controller.enabled.value)
        rig.controller.serviceStarted()
        assertEquals(0, fake.starts.get())
        assertEquals(ProxyStatusKind.DISABLED, rig.controller.status.value.kind)
    }

    @Test
    fun relayEventsUpdateSessionsAndBytes() {
        val fake = FakeLifecycle()
        val rig = Rig(fake)
        rig.controller.serviceStarted()

        rig.events!!.invoke(Flow15RelayEvent.SessionAccepted(4, 1))
        rig.events!!.invoke(Flow15RelayEvent.BytesRelayed(12, 12))
        rig.events!!.invoke(Flow15RelayEvent.BytesRelayed(8, 20))
        rig.events!!.invoke(Flow15RelayEvent.SessionClosed(4, 0))

        val status = rig.controller.status.value
        assertEquals(0, status.activeSessions)
        assertEquals(20L, status.sessionBytes)
        assertEquals(20L, status.relayedBytes)
        rig.controller.serviceStopped()

        // The listener is gone: its events no longer count.
        rig.events!!.invoke(Flow15RelayEvent.BytesRelayed(100, 120))
        assertEquals(20L, rig.controller.status.value.relayedBytes)
        assertEquals(ProxyStatusKind.DISABLED, rig.controller.status.value.kind)
    }

    @Test
    fun theByteCounterSurvivesRestartsAndIsNotWrittenForEveryEvent() {
        val fake = FakeLifecycle()
        val writes = mutableListOf<String>()
        val rig = Rig(fake, stored = mapOf("proxy_bytes_relayed" to "5000"))
        rig.controller.serviceStarted()
        rig.events!!.invoke(Flow15RelayEvent.BytesRelayed(1_500, 1_500))
        assertEquals(6_500L, rig.controller.status.value.relayedBytes)
        assertEquals(1_500L, rig.controller.status.value.sessionBytes)

        rig.now += 1_000L
        rig.events!!.invoke(Flow15RelayEvent.BytesRelayed(500, 2_000))
        assertEquals(7_000L, rig.controller.status.value.relayedBytes)
        assertEquals("the first event of a listener is stored at once", "6500", rig.store.written["proxy_bytes_relayed"])

        rig.now += 3_000L
        rig.events!!.invoke(Flow15RelayEvent.BytesRelayed(10, 2_010))
        assertEquals("7010", rig.store.written["proxy_bytes_relayed"])

        rig.controller.serviceStopped()
        assertEquals(7_010L, rig.controller.status.value.relayedBytes)
        assertEquals(0L, rig.controller.status.value.sessionBytes)

        // A new process starts its counter from the stored total.
        val later = Rig(FakeLifecycle(), stored = mapOf("proxy_bytes_relayed" to "7010"))
        assertEquals(7_010L, later.controller.status.value.relayedBytes)
    }

    @Test
    fun aListenerThatCannotStartShowsTheReason() {
        val rig = Rig()
        val failing = ProxyController(
            store = rig.store,
            lifecycleFactory = { throw IllegalStateException("Bluetooth is off") },
            log = rig.log,
        )
        failing.serviceStarted()
        assertEquals(ProxyStatusKind.ERROR, failing.status.value.kind)
        assertEquals("Bluetooth is off", failing.status.value.error)
        assertTrue(rig.log.entries.value.any { it.kind == LogKind.ERROR && it.text.contains("Bluetooth is off") })

        failing.setEnabled(false)
        assertEquals(ProxyStatusKind.DISABLED, failing.status.value.kind)
        assertNull(failing.status.value.error)

        // A listener whose start() throws ends the same way. Its switch is on (a fresh store).
        val broken = ProxyController(
            store = MemorySettingsStore(),
            lifecycleFactory = { object : ProxyLifecycle {
                override fun start() {
                    throw java.io.IOException("listen failed")
                }
                override fun stop() = Unit
            } },
            log = rig.log,
        )
        broken.serviceStarted()
        assertEquals(ProxyStatusKind.ERROR, broken.status.value.kind)
        assertEquals("listen failed", broken.status.value.error)
    }

    @Test
    fun thePhoneNetworkIsReportedToTheScreens() {
        val rig = Rig()
        assertNull(rig.controller.network.value)
        rig.controller.networkChanged(ActiveNetworkState(1, 0))
        assertEquals(ActiveNetworkState(1, 0), rig.controller.network.value)
        rig.controller.networkChanged(null)
        assertNull(rig.controller.network.value)
    }

    @Test
    fun aNetworkChangeReachesTheRunningListenerOnce() {
        val fake = FakeLifecycle()
        val rig = Rig(fake)
        rig.controller.networkChanged(ActiveNetworkState(1, 0))
        assertEquals("no listener yet", 0, fake.networkChanges.get())

        rig.controller.serviceStarted()
        rig.controller.networkChanged(ActiveNetworkState(1, 0))
        assertEquals("the same network again is not a change", 0, fake.networkChanges.get())
        rig.controller.networkChanged(ActiveNetworkState(0, 1))
        assertEquals(1, fake.networkChanges.get())
        rig.controller.networkChanged(null)
        assertEquals("an unknown network is not sent", 1, fake.networkChanges.get())
    }

    @Test
    fun theSessionLogLinesGoToTheAppLog() {
        val fake = FakeLifecycle()
        val rig = Rig(fake)
        rig.controller.serviceStarted()
        rig.events!!.invoke(Flow15RelayEvent.SessionAccepted(1, 1))
        rig.events!!.invoke(Flow15RelayEvent.SessionRejected("bad hello"))
        assertTrue(rig.log.entries.value.any { it.text.contains("[Flow15Proxy] session 1 accepted (1 active)") })
        assertTrue(rig.log.entries.value.any { it.kind == LogKind.ERROR && it.text.contains("session rejected: bad hello") })
    }
}
