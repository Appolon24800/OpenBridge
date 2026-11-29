package org.openbridge.testserver.scenario

import org.openbridge.testserver.log.Log
import org.openbridge.testserver.session.Messages
import org.openbridge.testserver.session.WatchSession
import org.openbridge.testserver.wire.FrameCodec
import org.openbridge.testserver.ProtocolConstants as C

/**
 * (f) Sends corrupt frames to test the phone's robustness. Each case is followed by a liveness probe (an RPC
 * the phone should answer with a Heartbeat). Outcomes:
 *  - SURVIVED      probe answered: the phone skipped the bad frame and the stream is still in sync;
 *  - DISCONNECTED  the phone closed the link (acceptable for every case; required for the framing-fatal ones);
 *  - UNRESPONSIVE  link open but probe unanswered (the phone is stuck, e.g. waiting for a huge frame) — we drop it;
 *  - SKIPPED       no session to run the case on (the phone did not reconnect in time).
 * The scenario passes when every case ran and none ended UNRESPONSIVE on a non-fatal case.
 */
class MalformedScenario(private val only: List<String> = emptyList()) : Scenario {
    override val name = "malformed"
    override val summary = "corrupt length prefixes / truncated protos, probe liveness after each"
    override val finite = true

    enum class Outcome { SURVIVED, DISCONNECTED, UNRESPONSIVE, SKIPPED }

    /** [fatal] = stream can't be resynchronised; a robust peer must disconnect (or keep waiting until we drop). */
    class Case(
        val name: String,
        val fatal: Boolean,
        val description: String,
        /** True when our side half-closes: no probe can be sent, so we only watch for the peer closing. */
        val halfCloses: Boolean = false,
        val inject: (WatchSession) -> Unit,
    )

    override fun run(ctx: ScenarioContext): ScenarioResult {
        val selected = if (only.isEmpty()) CASES else {
            val unknown = only - CASES.map { it.name }.toSet()
            if (unknown.isNotEmpty()) return ScenarioResult(false, "unknown malformed case(s) $unknown; known: ${CASES.joinToString { it.name }}")
            CASES.filter { it.name in only }
        }
        val results = mutableListOf<Pair<Case, Outcome>>()
        var session: WatchSession? = null
        for (case in selected) {
            if (session == null || !session.isOpen) {
                val timeout = if (results.isEmpty()) ctx.config.connectTimeoutMs else ctx.config.reconnectTimeoutMs
                if (results.isNotEmpty()) Log.info("malformed: waiting up to $timeout ms for the phone to reconnect")
                session = ctx.awaitSession(timeout)
            }
            val s = session
            if (s == null) {
                results += case to Outcome.SKIPPED
                continue
            }
            Log.info("malformed: case '${case.name}' — ${case.description}")
            val outcome = try {
                case.inject(s)
                if (case.halfCloses) awaitPeerClose(s) else probe(s)
            } catch (e: Exception) {
                if (s.isOpen) Outcome.UNRESPONSIVE else Outcome.DISCONNECTED
            }
            if (outcome == Outcome.UNRESPONSIVE) s.drop("malformed case ${case.name}: peer unresponsive")
            Log.info("malformed: case '${case.name}' -> $outcome")
            results += case to outcome
        }
        val details = results.map { (c, o) -> "%-22s %-13s %s".format(c.name, o, if (c.fatal) "(framing-fatal)" else "(stream stays in sync)") }
        val skipped = results.count { it.second == Outcome.SKIPPED }
        val stuck = results.count { it.second == Outcome.UNRESPONSIVE && !it.first.fatal }
        val passed = skipped == 0 && stuck == 0
        return ScenarioResult(
            passed,
            "${results.size} cases: " + Outcome.entries.joinToString { o -> "${results.count { it.second == o }} $o" },
            details,
        )
    }

    private fun awaitPeerClose(s: WatchSession): Outcome =
        if (s.await(s.closed, C.PROBE_TIMEOUT_MS) != null) Outcome.DISCONNECTED else Outcome.UNRESPONSIVE

    private fun probe(s: WatchSession): Outcome {
        if (!s.isOpen) return Outcome.DISCONNECTED
        val hb = s.expect { it.heartbeat != null }
        try {
            s.sendRpc(C.PROBE_PATH, "probe".toByteArray())
        } catch (e: Exception) {
            return Outcome.DISCONNECTED
        }
        if (s.await(hb, C.PROBE_TIMEOUT_MS) != null) return Outcome.SURVIVED
        return if (s.isOpen) Outcome.UNRESPONSIVE else Outcome.DISCONNECTED
    }

    companion object {
        private fun rpcBytes(s: WatchSession): ByteArray =
            Messages.rpc(9999, s.identity.nodeId, s.peerNodeId ?: "", "/openbridge/testserver/malformed", ByteArray(64) { it.toByte() }).toByteArray()

        private fun pieceFrame(data: ByteArray, thisPiece: Int? = 1, total: Int? = 1, queueId: Int? = null, digest: String? = null): ByteArray {
            val piece = if (digest != null) FrameCodec.pieceFor(data, thisPiece, total, queueId, digest) else FrameCodec.pieceFor(data, thisPiece, total, queueId)
            return FrameCodec.lengthPrefixed(piece.toByteArray())
        }

        val CASES: List<Case> = listOf(
            Case("unknown-field", false, "valid RootMessage{heartbeat} plus unknown field 30 (must be ignored)") { s ->
                val root = Messages.heartbeat().toByteArray() + byteArrayOf(0xf0.toByte(), 0x01, 0x2a) // tag 30 varint = 42
                s.sendRaw(pieceFrame(root), "unknown-field")
            },
            Case("truncated-root", false, "valid MessagePiece whose RootMessage is cut in half") { s ->
                val root = rpcBytes(s)
                s.sendRaw(pieceFrame(root.copyOf(root.size / 2)), "truncated-root")
            },
            Case("garbage-root", false, "valid MessagePiece whose data is 16 x 0xff") { s ->
                s.sendRaw(pieceFrame(ByteArray(16) { 0xff.toByte() }), "garbage-root")
            },
            Case("truncated-piece", false, "correct length prefix around a MessagePiece encoding cut short") { s ->
                val full = FrameCodec.pieceFor(rpcBytes(s), 1, 1, null).toByteArray()
                s.sendRaw(FrameCodec.lengthPrefixed(full.copyOf(full.size - 10)), "truncated-piece")
            },
            Case("zero-length", false, "length prefix 0 (empty MessagePiece: no data, no piece counters)") { s ->
                s.sendRaw(FrameCodec.lengthPrefix(0), "zero-length")
            },
            Case("piece-out-of-order", false, "MessagePiece 2/3 of queue 7 without piece 1") { s ->
                val pieces = FrameCodec.multiPiece(Messages.rpc(1, s.identity.nodeId, s.peerNodeId ?: "", "/x", ByteArray(90)), 40, 7)
                s.sendRaw(FrameCodec.lengthPrefixed(pieces[1].toByteArray()), "piece-out-of-order")
            },
            Case("bad-digest-multipiece", false, "two pieces in order whose merged digest does not match") { s ->
                val msg = Messages.rpc(2, s.identity.nodeId, s.peerNodeId ?: "", "/x", ByteArray(60))
                FrameCodec.multiPiece(msg, msg.toByteArray().size / 2 + 1, 8, digestOverride = "AAAAAAAAAAAAAAAAAAAAAAAAAAA")
                    .forEach { s.sendRaw(FrameCodec.lengthPrefixed(it.toByteArray()), "bad-digest-multipiece") }
            },
            Case("understated-length", true, "length prefix 3 bytes shorter than the piece (desyncs the stream)") { s ->
                val piece = FrameCodec.singlePiece(Messages.heartbeat()).toByteArray() + FrameCodec.singlePiece(Messages.heartbeat()).toByteArray()
                s.sendRaw(FrameCodec.lengthPrefix(piece.size - 3) + piece, "understated-length")
            },
            Case("negative-length", true, "length prefix 0xffffffff") { s ->
                s.sendRaw(FrameCodec.lengthPrefix(-1), "negative-length")
            },
            Case("oversized-length", true, "length prefix 0x7ffffff0 (> 20 MiB cap), no body") { s ->
                s.sendRaw(FrameCodec.lengthPrefix(0x7ffffff0), "oversized-length")
            },
            Case("truncated-frame-eof", true, "length 64 + 10 bytes, then our side half-closes (EOF mid-frame)", halfCloses = true) { s ->
                s.sendRaw(FrameCodec.lengthPrefix(64) + ByteArray(10), "truncated-frame-eof")
                s.shutdownOutput()
            },
        )
    }
}
