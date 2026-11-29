package org.openbridge.testserver

import org.microg.wearable.proto.Connect
import org.microg.wearable.proto.RootMessage
import org.microg.wearable.proto.SyncStart
import org.microg.wearable.proto.SyncTableEntry
import org.openbridge.testserver.session.HandshakeStateMachine
import org.openbridge.testserver.session.HandshakeStateMachine.Action
import org.openbridge.testserver.session.HandshakeStateMachine.State
import org.openbridge.testserver.session.LocalIdentity
import org.openbridge.testserver.session.Messages
import org.openbridge.testserver.session.NodeState
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HandshakeStateMachineTest {
    private val id = LocalIdentity(nodeId = "watch-1")

    private fun phoneConnect(nodeId: String = "phone-1") =
        RootMessage.Builder().connect(Connect.Builder().id(nodeId).name("phone").build()).build()

    private fun phoneSync(version: Int = 2, table: List<Pair<String, Long>> = listOf("cloud" to 1L, "phone-1" to 0L, "watch-1" to 0L)) =
        RootMessage.Builder().syncStart(
            SyncStart.Builder().version(version).receivedSeqId(-1L)
                .syncTable(table.map { SyncTableEntry.Builder().key(it.first).value(it.second).build() }).build(),
        ).build()

    private fun sends(actions: List<Action>) = actions.filterIsInstance<Action.Send>().map { it.message }

    @Test
    fun `full walk - hello, sync start, established`() {
        val nodes = NodeState("watch-1")
        val sm = HandshakeStateMachine(id, nodes)
        assertEquals(State.IDLE, sm.state)

        val hello = sends(sm.onTransportUp()).single().connect
        assertNotNull(hello)
        assertEquals("watch-1", hello.id)
        assertEquals(State.AWAITING_PEER_CONNECT, sm.state)

        val sync = sends(sm.onMessage(phoneConnect())).single().syncStart
        assertNotNull(sync)
        assertEquals(2, sync.version)
        assertEquals(-1L, sync.receivedSeqId)
        assertEquals(listOf("cloud" to 1L, "watch-1" to 0L, "phone-1" to 0L), sync.syncTable.map { it.key to it.value })
        assertEquals(State.AWAITING_PEER_SYNC, sm.state)

        val done = sm.onMessage(phoneSync())
        val est = done.filterIsInstance<Action.Established>().single()
        assertEquals("phone-1", est.peer.nodeId)
        assertEquals(State.ESTABLISHED, sm.state)
        assertEquals("phone-1", nodes.lastPeerNodeId)

        // traffic after establishment produces no handshake actions
        assertTrue(sm.onMessage(Messages.heartbeat()).isEmpty())
        assertTrue(sm.onTimeout().isEmpty())
    }

    @Test
    fun `sync start before connect is kept until connect arrives`() {
        val sm = HandshakeStateMachine(id, NodeState("watch-1"))
        sm.onTransportUp()
        val early = sm.onMessage(phoneSync())
        assertTrue(early.any { it is Action.Warn })
        assertEquals(State.AWAITING_PEER_CONNECT, sm.state)
        val actions = sm.onMessage(phoneConnect())
        assertNotNull(sends(actions).single().syncStart)
        assertIs<Action.Established>(actions.last())
    }

    @Test
    fun `without requirePeerSync the link is up after our sync start`() {
        val sm = HandshakeStateMachine(id, NodeState("watch-1"), requirePeerSync = false)
        sm.onTransportUp()
        val actions = sm.onMessage(phoneConnect())
        assertIs<Action.Established>(actions.last())
    }

    @Test
    fun `old sync version and missing own entry are warned, not fatal`() {
        val sm = HandshakeStateMachine(id, NodeState("watch-1"))
        sm.onTransportUp()
        sm.onMessage(phoneConnect())
        val actions = sm.onMessage(phoneSync(version = 1, table = listOf("cloud" to 1L)))
        assertEquals(2, actions.count { it is Action.Warn })
        assertEquals(State.ESTABLISHED, sm.state)
    }

    @Test
    fun `timeout and empty node id fail the handshake`() {
        val a = HandshakeStateMachine(id, NodeState("watch-1"))
        a.onTransportUp()
        assertIs<Action.Fail>(a.onTimeout().single())
        assertEquals(State.FAILED, a.state)

        val b = HandshakeStateMachine(id, NodeState("watch-1"))
        b.onTransportUp()
        assertIs<Action.Fail>(b.onMessage(phoneConnect("")).single())
    }

    @Test
    fun `reconnect replays the sync table with advanced seqIds`() {
        val nodes = NodeState("watch-1")
        HandshakeStateMachine(id, nodes).apply { onTransportUp(); onMessage(phoneConnect()); onMessage(phoneSync()) }
        nodes.nextOwnSeqId()
        nodes.nextOwnSeqId()
        nodes.recordReceived("phone-1", 41)
        val second = HandshakeStateMachine(id, nodes)
        second.onTransportUp()
        val sync = sends(second.onMessage(phoneConnect())).single().syncStart
        assertEquals(listOf("cloud" to 1L, "watch-1" to 2L, "phone-1" to 41L), sync.syncTable.map { it.key to it.value })
    }
}
