package org.openbridge.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The rules of the companion service, on real sessions over links that never reach a watch. */
class SessionFollowUpTest {
    private val store = MemorySettingsStore()
    private val log = LogStore()
    private var now = 1_000L
    private val watch = TargetDevice("AA:BB:CC:DD:EE:FF", "Galaxy Watch6 Classic", "bonded")

    /** open() blocks until cancelled, as a page to a watch that is off does for a while. */
    private class HoldingLink : StreamPairFactory {
        val release = CountDownLatch(1)
        override val description: String = "TEST"
        override fun open(): StreamPair {
            release.await(10, TimeUnit.SECONDS)
            throw IOException("test link cancelled")
        }

        override fun cancel() {
            release.countDown()
        }
    }

    /** open() fails at once, as for a watch that refused the link. */
    private class RefusedLink : StreamPairFactory {
        override val description: String = "TEST"
        override fun open(): StreamPair = throw IOException("refused")
    }

    private class Rig(reconnect: ReconnectPolicy) {
        val session = SessionManager(
            identity = { NodeIdentity(nodeId = "0b1d9e00", name = "OpenBridgeTest") },
            reconnect = reconnect,
            gracefulCloseTimeoutMillis = 100L,
        )
    }

    private fun await(session: SessionManager, what: String, predicate: (SessionState) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (predicate(session.state.value)) return
            Thread.sleep(5)
        }
        throw AssertionError("timed out waiting for $what; last state = ${session.state.value}")
    }

    @Test
    fun aSessionThatIsUpKeepsTheServiceAndItsNotification() {
        val rig = Rig(ReconnectPolicy())
        val link = HoldingLink()
        val connection = ConnectionController(store, rig.session, { link }, { HandshakeConfig() }, log)
        val followUp = SessionFollowUp(connection, log)
        connection.selectTarget(watch)
        assertTrue(connection.connect())
        assertEquals(SessionAction.UPDATE_NOTIFICATION, followUp.onState(rig.session.state.value))

        connection.disconnect()
        link.release.countDown()
        await(rig.session, "the idle state") { it == SessionState.Idle }
        assertEquals(SessionAction.STOP, followUp.onState(SessionState.Idle))
    }

    @Test
    fun aSessionThatGaveUpSwitchesTheSettingOffAndStops() {
        val rig = Rig(ReconnectPolicy.NONE)
        val connection = ConnectionController(store, rig.session, { RefusedLink() }, { HandshakeConfig() }, log)
        val followUp = SessionFollowUp(connection, log)
        connection.selectTarget(watch)
        assertTrue(connection.connect())
        await(rig.session, "the failed session") { it is SessionState.Failed }
        assertTrue(connection.connectionEnabled.value)

        assertEquals(SessionAction.STOP, followUp.onState(rig.session.state.value))

        assertFalse("nothing reconnects until the user connects", connection.connectionEnabled.value)
        assertTrue(log.entries.value.any { it.kind == LogKind.ERROR && it.text.startsWith("Session failed: Connect to TEST failed") })
    }

    @Test
    fun aResumeDuringTheEndOfThePreviousSessionConnectsOnceIdle() {
        val rig = Rig(ReconnectPolicy.NONE)
        var link = HoldingLink()
        val connection = ConnectionController(store, rig.session, { link }, { HandshakeConfig() }, log)
        val followUp = SessionFollowUp(connection, log)
        connection.selectTarget(watch)
        assertTrue(connection.connect())
        assertEquals(SessionAction.UPDATE_NOTIFICATION, followUp.onState(rig.session.state.value))

        // The user disconnects and the service is restarted at once. The previous run is still ending
        // when the resume comes, so the resume cannot start a session and asks for one once idle.
        connection.disconnect()
        followUp.connectOnceIdle()
        assertEquals(
            "the old run, still ending, keeps the service",
            SessionAction.UPDATE_NOTIFICATION,
            followUp.onState(SessionState.Connecting("TEST", 1, SessionState.Phase.LINK, 1)),
        )

        // The idle state the observer receives comes after the old run is gone: the session starts.
        await(rig.session, "the idle state") { it == SessionState.Idle }
        link = HoldingLink()
        assertEquals(SessionAction.UPDATE_NOTIFICATION, followUp.onState(rig.session.state.value))
        assertTrue("the session was started again", rig.session.state.value is SessionState.Connecting)

        // Only once: the idle state after that stops the service.
        connection.endSession()
        link.release.countDown()
        await(rig.session, "the idle state") { it == SessionState.Idle }
        assertEquals(SessionAction.STOP, followUp.onState(rig.session.state.value))
    }

    @Test
    fun aUserConnectDuringDisconnectConnectsOnceIdle() {
        val rig = Rig(ReconnectPolicy.NONE)
        var link = HoldingLink()
        val connection = ConnectionController(store, rig.session, { link }, { HandshakeConfig() }, log)
        val followUp = SessionFollowUp(connection, log)
        connection.selectTarget(watch)
        assertTrue(connection.connect())
        connection.disconnect()
        // The service records the same deferred action for a user connect as for resume.
        assertFalse(connection.connect())
        followUp.connectOnceIdle()
        await(rig.session, "the idle state") { it == SessionState.Idle }
        link = HoldingLink()
        assertEquals(SessionAction.UPDATE_NOTIFICATION, followUp.onState(SessionState.Idle))
        assertTrue(rig.session.state.value is SessionState.Connecting)
        connection.endSession()
        link.cancel()
    }

    @Test
    fun aBounceEndsTheSessionAndAsksForAReconnectOnceIdle() {
        val rig = Rig(ReconnectPolicy.NONE)
        var link: StreamPairFactory = HoldingLink()
        val connection = ConnectionController(store, rig.session, { link }, { HandshakeConfig() }, log)
        val followUp = SessionFollowUp(connection, log)
        connection.selectTarget(watch)
        assertTrue(connection.connect())
        assertEquals(SessionAction.UPDATE_NOTIFICATION, followUp.onState(rig.session.state.value))

        // The proxy watchdog ends the session: the setting stays on and the service must not stop.
        followUp.bounceLink()
        assertTrue("the bounce keeps the connection setting", connection.connectionEnabled.value)
        await(rig.session, "the idle state") { it == SessionState.Idle }
        assertEquals(SessionAction.RECONNECT, followUp.onState(rig.session.state.value))

        // Once: the idle state after a session that is ended again stops the service.
        link = HoldingLink()
        assertTrue("the service starts the session again after its pause", connection.startSession())
        connection.endSession()
        await(rig.session, "the idle state") { it == SessionState.Idle }
        assertEquals(SessionAction.STOP, followUp.onState(rig.session.state.value))
    }

    @Test
    fun aStoppingServiceForgetsAPendingConnect() {
        val rig = Rig(ReconnectPolicy.NONE)
        val connection = ConnectionController(store, rig.session, { RefusedLink() }, { HandshakeConfig() }, log)
        val followUp = SessionFollowUp(connection, log)
        followUp.connectOnceIdle()
        followUp.reset()
        assertEquals(SessionAction.STOP, followUp.onState(SessionState.Idle))
        assertFalse(connection.connectionEnabled.value)
    }

    @Test
    fun theTimeOfTheLastConnectionIsNoted() {
        val rig = Rig(ReconnectPolicy.NONE)
        val connection = ConnectionController(store, rig.session, { RefusedLink() }, { HandshakeConfig() }, log) { now }
        val followUp = SessionFollowUp(connection, log)

        now = 5_000L
        assertEquals(
            SessionAction.UPDATE_NOTIFICATION,
            followUp.onState(SessionState.Connecting("TEST", 1, SessionState.Phase.LINK, 1)),
        )
        assertEquals(0L, connection.lastConnectedMillis.value)

        now = 6_000L
        assertEquals(
            SessionAction.UPDATE_NOTIFICATION,
            followUp.onState(SessionState.Connected("TEST", 1, "73be8fe4", org.openbridge.transport.proto.Connect(id = "73be8fe4"))),
        )
        assertEquals(6_000L, connection.lastConnectedMillis.value)
    }
}
