package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.session.HandshakeConfig
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.ReconnectPolicy
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.isActive
import org.openbridge.datalayer.session.StreamPair
import org.openbridge.datalayer.session.StreamPairFactory
import org.openbridge.transport.proto.Connect
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ConnectionControllerTest {
    private val store = MemorySettingsStore()
    private val log = LogStore()
    private var now = 1_000L

    /** A link whose open() blocks until the attempt is cancelled, so a session stays "connecting". */
    private class BlockingLink : StreamPairFactory {
        val opened = AtomicInteger()
        private val release = CountDownLatch(1)

        override val description: String = "TEST link"

        override fun open(): StreamPair {
            opened.incrementAndGet()
            release.await(10, TimeUnit.SECONDS)
            throw IOException("test link cancelled")
        }

        override fun cancel() {
            release.countDown()
        }
    }

    /** A link whose open() fails at once, as for a watch that is out of reach. */
    private class FailingLink : StreamPairFactory {
        val opened = AtomicInteger()

        override val description: String = "TEST failing link"

        override fun open(): StreamPair {
            opened.incrementAndGet()
            throw IOException("test link unreachable")
        }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private fun controller(reconnect: ReconnectPolicy = ReconnectPolicy.NONE, handshake: HandshakeConfig = HandshakeConfig()): Triple<ConnectionController, SessionManager, BlockingLink> {
        val link = BlockingLink()
        val session = SessionManager(
            identity = { NodeIdentity(nodeId = "0b1d9e00", name = "OpenBridgeTest") },
            reconnect = reconnect,
            gracefulCloseTimeoutMillis = 100L,
        )
        val controller = ConnectionController(store, session, { link }, { handshake }, log) { now }
        return Triple(controller, session, link)
    }

    private fun awaitState(session: SessionManager, what: String, predicate: (SessionState) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (predicate(session.state.value)) return
            Thread.sleep(5)
        }
        throw AssertionError("timed out waiting for $what; last state = ${session.state.value}")
    }

    @Test
    fun theTargetIsSavedUnderTheNamesTheFirstBuildsUsed() {
        val (controller, _, _) = controller()
        assertNull(controller.target.value)
        assertFalse(controller.hasWatch)

        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"))

        assertEquals(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"), controller.target.value)
        assertEquals("AA:BB:CC:DD:EE:FF", store.getString("target_address"))
        assertEquals("Galaxy Watch6 Classic", store.getString("target_label"))
        assertEquals("bonded", store.getString("target_source"))

        // A new controller (a new process) finds it, with a missing label falling back to the address.
        val (restarted, _, _) = controller()
        assertEquals("Galaxy Watch6 Classic", restarted.target.value?.label)
        store.putString("target_label", null)
        store.putString("target_source", null)
        assertEquals(TargetDevice("AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF", "saved"), ConnectionController.loadTarget(store))
    }

    @Test
    fun theTargetCannotChangeWhileASessionRuns() {
        val (controller, session, link) = controller()
        val watch = TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded")
        controller.selectTarget(watch)

        assertTrue(controller.connect())
        assertTrue(controller.state.value.isActive)
        await("the link attempt") { link.opened.get() == 1 }
        controller.selectTarget(TargetDevice("11:22:33:44:55:66", "Other", "bonded"))
        assertEquals(watch, controller.target.value)
        assertEquals("TEST link", session.state.value.let { (it as SessionState.Connecting).target })
    }

    @Test
    fun theLinkIsOpenedToTheSavedWatch() {
        val link = BlockingLink()
        val addresses = mutableListOf<String>()
        val session = SessionManager(identity = { NodeIdentity(nodeId = "0b1d9e00", name = "OpenBridgeTest") }, reconnect = ReconnectPolicy.NONE, gracefulCloseTimeoutMillis = 100L)
        val controller = ConnectionController(store, session, { address -> addresses += address; link }, { HandshakeConfig() }, log)
        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"))

        assertTrue(controller.connect())

        assertEquals(listOf("AA:BB:CC:DD:EE:FF"), addresses)
        controller.disconnect()
    }

    @Test
    fun connectTurnsTheSettingOnAndStartsTheSession() {
        val (controller, session, link) = controller()
        assertFalse("nothing starts without a watch", controller.connect())
        assertTrue(log.entries.value.any { it.text.contains("Pick a target device first") })
        assertFalse(controller.connectionEnabled.value)
        assertEquals(0, link.opened.get())

        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"))
        assertTrue(controller.connect())
        assertTrue(controller.connectionEnabled.value)
        assertEquals("true", store.getString("connection_enabled"))
        awaitState(session, "a connecting session") { it is SessionState.Connecting }
        await("the link attempt") { link.opened.get() == 1 }

        // Connecting again while it runs keeps the setting and starts nothing.
        assertFalse(controller.startSession())
        assertEquals(1, link.opened.get())
    }

    @Test
    fun reconnectPolicyIsReadForEachStart() {
        val link = BlockingLink()
        val session = SessionManager(
            identity = { NodeIdentity(nodeId = "0b1d9e00", name = "OpenBridgeTest") },
            reconnect = ReconnectPolicy.NONE,
            gracefulCloseTimeoutMillis = 100L,
        )
        var policy = ReconnectPolicy.NONE
        val controller = ConnectionController(
            store, session, { link }, { HandshakeConfig() }, log,
            reconnectPolicy = { policy },
        )
        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "watch", "bonded"))
        policy = ReconnectPolicy(maxAttempts = 2)
        assertTrue(controller.connect())
        assertEquals(policy, session.reconnect)
        controller.disconnect()
        link.cancel()
    }

    @Test
    fun disconnectTurnsTheSettingOffAndEndsTheSession() {
        val (controller, session, _) = controller()
        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"))
        controller.connect()
        awaitState(session, "a connecting session") { it is SessionState.Connecting }

        controller.disconnect()

        assertFalse(controller.connectionEnabled.value)
        assertEquals(CompanionDecision.STOP, controller.resume())
        awaitState(session, "the idle state") { it == SessionState.Idle }
    }

    @Test
    fun resumeStartsTheSavedWatchOnlyWhenTheUserLeftTheConnectionOn() {
        val (controller, session, _) = controller()
        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"))
        assertEquals(CompanionDecision.STOP, controller.resume())
        assertFalse(controller.state.value.isActive)

        controller.connect()
        controller.disconnect()
        awaitState(session, "the idle state") { it == SessionState.Idle }
        assertFalse(controller.connectionEnabled.value)
        assertEquals(CompanionDecision.STOP, controller.resume())
    }

    @Test
    fun aPhoneSwitchingConnectEndsWithItsFirstFailedLinkWhereAPlainOneRetries() {
        val link = FailingLink()
        val session = SessionManager(
            identity = { NodeIdentity(nodeId = "0b1d9e00", name = "OpenBridgeTest") },
            reconnect = ReconnectPolicy(),
            gracefulCloseTimeoutMillis = 100L,
        )
        val controller = ConnectionController(store, session, { link }, { HandshakeConfig() }, log)
        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"))

        // A plain connect: the failed link is retried with backoff.
        assertTrue(controller.connect())
        awaitState(session, "the reconnect") { it is SessionState.Reconnecting }
        controller.disconnect()
        awaitState(session, "the idle state") { it == SessionState.Idle }

        // Phone switching: with accounts the run ends when the link fails before the watch's Connect.
        assertTrue(controller.connect(setOf("user@example.com")))
        awaitState(session, "the failed phone-switching session") { it is SessionState.Failed }
        assertTrue(session.state.value.let { (it as SessionState.Failed).reason }.contains("unreachable"))
    }

    @Test
    fun aFailedSessionSwitchesTheSettingOff() {
        val (controller, session, _) = controller()
        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"))
        controller.connect()
        awaitState(session, "a connecting session") { it is SessionState.Connecting }

        controller.sessionFailed()
        assertFalse(controller.connectionEnabled.value)
        assertEquals("nothing starts again until the user connects", CompanionDecision.STOP, controller.resume())
    }

    @Test
    fun theTimeOfTheLastConnectionIsKept() {
        val (controller, _, _) = controller()
        assertEquals(0L, controller.lastConnectedMillis.value)

        now = 1_700_000_000_000L
        controller.noteState(
            SessionState.Connected(
                target = "TEST link",
                session = 3,
                peerNodeId = "73be8fe4",
                remoteConnect = Connect(id = "73be8fe4", name = "Galaxy Watch6 Classic"),
            ),
        )
        assertEquals(1_700_000_000_000L, controller.lastConnectedMillis.value)
        assertEquals("1700000000000", store.getString("last_connected"))

        // Any other state leaves it alone.
        now = 1_700_000_500_000L
        controller.noteState(SessionState.Idle)
        assertEquals(1_700_000_000_000L, controller.lastConnectedMillis.value)
        assertEquals(1_700_000_000_000L, controller().first.lastConnectedMillis.value)
    }

    @Test
    fun aTransferNeedsASavedWatchAndAnIdleSession() {
        val (controller, _, _) = controller()
        assertFalse(controller.canTransfer())
        controller.selectTarget(TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded"))
        assertTrue(controller.canTransfer())

        controller.setTransferRunning(true)
        assertFalse(controller.canTransfer())
        assertFalse("no session starts while a transfer request is running", controller.startSession())
        controller.setTransferRunning(false)
        assertTrue(controller.canTransfer())
    }
}
