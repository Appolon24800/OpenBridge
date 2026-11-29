package org.openbridge.testserver.session

import org.microg.wearable.proto.Connect
import org.microg.wearable.proto.RootMessage
import org.microg.wearable.proto.SyncStart
import org.microg.wearable.proto.SyncTableEntry
import org.openbridge.testserver.ProtocolConstants as C

/**
 * Watch-side connection establishment (docs/protocol/handshake-sequence.md §2, steps 4–8), as a pure
 * state machine: inputs in, [Action]s out, no I/O. Mirrors the microG peer (GmsCore MessageHandler):
 *
 * ```
 * IDLE --transportUp--> AWAITING_PEER_CONNECT          send Connect(own node)            [our step 5]
 * AWAITING_PEER_CONNECT --Connect--> AWAITING_PEER_SYNC send SyncStart{v2, cloud=1, own, peer} [step 7/8]
 * AWAITING_PEER_SYNC --SyncStart--> ESTABLISHED
 * ```
 * A SyncStart that arrives before the peer's Connect is kept and completes the handshake as soon as the
 * Connect arrives. With `requirePeerSync=false` the session is established right after our SyncStart (the
 * watch-side expectation of a phone SyncStart is UNKNOWN; microG phones do send one).
 */
class HandshakeStateMachine(
    private val local: LocalIdentity,
    private val nodes: NodeState,
    private val requirePeerSync: Boolean = true,
) {
    enum class State { IDLE, AWAITING_PEER_CONNECT, AWAITING_PEER_SYNC, ESTABLISHED, FAILED, CLOSED }

    data class Peer(val connect: Connect, val syncStart: SyncStart?) {
        val nodeId: String get() = connect.id
    }

    sealed interface Action {
        data class Send(val message: RootMessage, val why: String) : Action
        data class Established(val peer: Peer, val sentSyncTable: List<SyncTableEntry>) : Action
        data class Warn(val text: String) : Action
        data class Fail(val reason: String) : Action
    }

    var state: State = State.IDLE
        private set
    var peerConnect: Connect? = null
        private set
    var peerSync: SyncStart? = null
        private set
    var sentSyncTable: List<SyncTableEntry> = emptyList()
        private set

    val isEstablished: Boolean get() = state == State.ESTABLISHED

    @Synchronized
    fun onTransportUp(): List<Action> {
        if (state != State.IDLE) return listOf(Action.Warn("transportUp in state $state ignored"))
        state = State.AWAITING_PEER_CONNECT
        return listOf(Action.Send(Messages.connect(local), "hello: our Connect"))
    }

    /** Feed every inbound message; only Connect and SyncStart change state. */
    @Synchronized
    fun onMessage(message: RootMessage): List<Action> = when {
        message.connect != null -> onConnect(message.connect)
        message.syncStart != null -> onSyncStart(message.syncStart)
        state == State.ESTABLISHED || state == State.FAILED || state == State.CLOSED -> emptyList()
        else -> listOf(Action.Warn("message before handshake completed (state $state): processed anyway"))
    }

    @Synchronized
    fun onTimeout(): List<Action> = when (state) {
        State.AWAITING_PEER_CONNECT, State.AWAITING_PEER_SYNC, State.IDLE -> {
            val missing = if (peerConnect == null) "peer Connect" else "peer SyncStart"
            state = State.FAILED
            listOf(Action.Fail("handshake timeout: no $missing within ${C.HANDSHAKE_TIMEOUT_MS} ms"))
        }
        else -> emptyList()
    }

    @Synchronized
    fun onTransportDown() {
        state = State.CLOSED
    }

    private fun onConnect(connect: Connect): List<Action> {
        if (state == State.FAILED || state == State.CLOSED) return listOf(Action.Warn("Connect in state $state ignored"))
        val out = mutableListOf<Action>()
        if (connect.id.isNullOrEmpty()) {
            state = State.FAILED
            return listOf(Action.Fail("peer Connect carries no node id"))
        }
        if (connect.id == local.nodeId) out += Action.Warn("peer uses OUR node id ${connect.id}")
        val previous = peerConnect
        if (previous != null) {
            out += Action.Warn("duplicate Connect (previous id ${previous.id}); answering with a fresh SyncStart as microG does")
        }
        peerConnect = connect
        if (state == State.IDLE) state = State.AWAITING_PEER_CONNECT
        sentSyncTable = Messages.syncTable(local.nodeId, nodes.ownSeqId, connect.id, nodes.seqReceivedFrom(connect.id))
        out += Action.Send(Messages.syncStart(sentSyncTable), "sync start in reply to Connect from ${connect.id}")
        if (state == State.ESTABLISHED) return out
        out += if (!requirePeerSync || peerSync != null) establish() else {
            state = State.AWAITING_PEER_SYNC
            emptyList()
        }
        return out
    }

    private fun onSyncStart(sync: SyncStart): List<Action> {
        if (state == State.FAILED || state == State.CLOSED) return listOf(Action.Warn("SyncStart in state $state ignored"))
        val out = mutableListOf<Action>()
        val version = sync.version
        if (version == null || version < C.SYNC_PROTOCOL_VERSION) {
            out += Action.Warn("peer SyncStart version $version < ${C.SYNC_PROTOCOL_VERSION} (microG logs 'not supported (yet)' and continues)")
        }
        val table = sync.syncTable.orEmpty()
        if (table.none { it.key == local.nodeId }) {
            out += Action.Warn("peer sync table has no entry for our node ${local.nodeId} (microG then assumes 0)")
        }
        if (peerSync != null) out += Action.Warn("duplicate SyncStart from peer")
        peerSync = sync
        when (state) {
            State.AWAITING_PEER_SYNC -> out += establish()
            State.AWAITING_PEER_CONNECT, State.IDLE -> out += Action.Warn("SyncStart before peer Connect: kept until Connect arrives")
            else -> {}
        }
        return out
    }

    private fun establish(): List<Action> {
        state = State.ESTABLISHED
        val peer = Peer(peerConnect!!, peerSync)
        nodes.lastPeerNodeId = peer.nodeId
        return listOf(Action.Established(peer, sentSyncTable))
    }
}
