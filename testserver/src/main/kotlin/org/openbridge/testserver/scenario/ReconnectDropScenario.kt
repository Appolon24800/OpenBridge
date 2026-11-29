package org.openbridge.testserver.scenario

import org.openbridge.testserver.log.Log
import org.openbridge.testserver.session.Messages
import org.openbridge.testserver.ProtocolConstants as C

/**
 * (g) Publish a marker data item (moves the watch's seqId), drop the TCP link abruptly (RST, no goodbye —
 * like an RFCOMM link loss), and expect the phone to re-establish. On every re-handshake the fake watch
 * replays its sync table with the seqIds reached so far; the check is that the phone came back as the same
 * node and that the replayed table carries the advanced watch seqId.
 */
class ReconnectDropScenario(
    private val drops: Int = 1,
    private val dropAfterMs: Long = C.DROP_AFTER_MS,
    private val reconnectTimeoutMs: Long = C.RECONNECT_TIMEOUT_MS,
) : Scenario {
    override val name = "reconnect-drop"
    override val summary = "drop TCP mid-scenario, expect re-establishment and a replayed sync table"
    override val finite = true

    override fun run(ctx: ScenarioContext): ScenarioResult {
        val details = mutableListOf<String>()
        var s = ctx.awaitSession() ?: return ScenarioResult(false, "no phone completed the handshake")
        val firstPeer = s.peerNodeId
        for (round in 1..drops) {
            val seq = ctx.server.nodes.nextOwnSeqId()
            s.send(Messages.setDataItem(s.identity.nodeId, "${C.MARKER_DATA_ITEM_PATH}/$round", "round $round".toByteArray(), seq, System.currentTimeMillis()))
            details += "round $round: s${s.id} published marker seqId=$seq, dropping after $dropAfterMs ms"
            ctx.pause(dropAfterMs)
            s.drop("reconnect-drop round $round")
            Log.info("reconnect-drop: link dropped; waiting up to $reconnectTimeoutMs ms for the phone to reconnect")
            val next = ctx.awaitSession(reconnectTimeoutMs)
            if (next == null) {
                details += "round $round: phone did not re-establish within $reconnectTimeoutMs ms"
                return ScenarioResult(false, "no reconnect after drop $round", details)
            }
            s = next
            val ourTable = s.handshake.sentSyncTable.associate { it.key to it.value }
            val peerTable = s.handshake.peerSync?.syncTable?.associate { it.key to it.value }
            details += "round $round: s${s.id} established with ${s.peerNodeId}; replayed table $ourTable; peer table ${peerTable ?: "<none>"}"
            if (s.peerNodeId != firstPeer) {
                details += "round $round: peer node changed $firstPeer -> ${s.peerNodeId}"
                return ScenarioResult(false, "phone reconnected with a different node id", details)
            }
            if (ourTable[s.identity.nodeId] != seq || ourTable[C.SYNC_CLOUD_KEY] != C.SYNC_CLOUD_VALUE) {
                return ScenarioResult(false, "replayed sync table is wrong", details)
            }
            peerTable?.get(s.identity.nodeId)?.let {
                details += "round $round: phone reports watch seqId $it (" + (if (it >= seq) "has the marker" else "marker not yet acknowledged") + ")"
            }
        }
        return ScenarioResult(true, "$drops drop(s): phone re-established each time; sync table replayed", details)
    }
}
