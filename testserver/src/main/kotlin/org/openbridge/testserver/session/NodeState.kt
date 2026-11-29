package org.openbridge.testserver.session

import org.openbridge.testserver.ProtocolConstants as C
import java.util.concurrent.ConcurrentHashMap

/**
 * Data-layer sync state of the fake watch, kept in memory for one server run so that a reconnect
 * (reconnect-drop scenario) replays a sync table with the seqIds reached in the previous session.
 */
class NodeState(val ownNodeId: String) {
    @Volatile var ownSeqId: Long = C.WATCH_INITIAL_SEQ_ID
        private set

    /** Highest seqId received per source node (from SetDataItem.seqId). */
    private val receivedSeq = ConcurrentHashMap<String, Long>()

    /** Node ID of the last peer that completed a handshake, for reconnect checks. */
    @Volatile var lastPeerNodeId: String? = null

    @Synchronized
    fun nextOwnSeqId(): Long = ++ownSeqId

    fun seqReceivedFrom(nodeId: String): Long = receivedSeq[nodeId] ?: C.PEER_UNKNOWN_SEQ_ID

    fun recordReceived(nodeId: String, seqId: Long) {
        receivedSeq.merge(nodeId, seqId) { a, b -> maxOf(a, b) }
    }
}
