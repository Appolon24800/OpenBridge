package org.openbridge.testserver.scenario

import org.microg.wearable.proto.Request
import org.openbridge.testserver.l4.LoopbackFixtures
import org.openbridge.testserver.log.Log
import org.openbridge.testserver.session.WatchSession
import org.openbridge.testserver.ProtocolConstants as C
import java.util.concurrent.atomic.AtomicInteger

/** (a) Complete the handshake, then idle (heartbeats, acks, reconnects all still served). */
class HelloScenario : Scenario {
    override val name = "hello"
    override val summary = "complete the handshake, then idle (heartbeats every interval)"
    override val finite = false

    override fun run(ctx: ScenarioContext): ScenarioResult {
        val s = ctx.awaitSession() ?: return ScenarioResult(false, "no phone completed the handshake")
        Log.info("hello: handshake complete with ${s.peerNodeId}; idling (Ctrl-C to stop)")
        ctx.idle()
        return ScenarioResult(true, "handshake completed with ${s.peerNodeId}")
    }
}

/** (b) Reply to every inbound RPC message on the same path with a fixed payload. */
class EchoScenario(private val payload: ByteArray = C.ECHO_PAYLOAD.toByteArray()) : Scenario {
    override val name = "echo"
    override val summary = "reply to every RPC message on the same path with a fixed payload"
    override val finite = false
    val echoed = AtomicInteger()

    override fun onRpc(session: WatchSession, request: Request) {
        val path = request.path ?: ""
        session.sendRpc(
            path, payload,
            packageName = request.packageName ?: C.FAKE_WATCH_PACKAGE,
            signatureDigest = request.signatureDigest ?: C.FAKE_SIGNATURE_DIGEST,
        )
        Log.info("echo: replied on '$path' with ${payload.size} bytes (#${echoed.incrementAndGet()})")
    }

    override fun run(ctx: ScenarioContext): ScenarioResult {
        val s = ctx.awaitSession() ?: return ScenarioResult(false, "no phone completed the handshake")
        Log.info("echo: serving ${s.peerNodeId}; every RPC gets '${String(payload, Charsets.UTF_8)}' back")
        ctx.idle()
        return ScenarioResult(true, "echoed ${echoed.get()} messages")
    }
}

/**
 * (c)/(d) Emits loopback-format byte fixtures as RPC messages (see LoopbackFormats: OUR test format, not the
 * stock watch format). Each send is followed by a liveness check: the microG phone answers every RPC with a
 * Heartbeat (VERIFIED, MessageHandler.java:158-160); a missing heartbeat is reported, not fatal.
 */
class FixtureScenario(
    override val name: String,
    override val summary: String,
    private val fixtures: () -> List<LoopbackFixtures.Fixture>,
) : Scenario {
    override val finite = true

    override fun run(ctx: ScenarioContext): ScenarioResult {
        val s = ctx.awaitSession() ?: return ScenarioResult(false, "no phone completed the handshake")
        val details = mutableListOf<String>()
        var heartbeats = 0
        val list = fixtures()
        for (f in list) {
            if (!s.isOpen) return ScenarioResult(false, "session closed during fixtures", details + "closed: ${s.closed.getNow("?")}")
            val hb = s.expect { it.heartbeat != null }
            val rid = s.sendRpc(f.path, f.bytes)
            val got = s.await(hb, C.PROBE_TIMEOUT_MS) != null
            if (got) heartbeats++
            details += "rpc #$rid ${f.path} [${f.name}] ${f.bytes.size} B -> ${if (got) "heartbeat" else "no heartbeat within ${C.PROBE_TIMEOUT_MS} ms"}"
            ctx.pause(C.FIXTURE_GAP_MS)
        }
        val ok = s.isOpen
        return ScenarioResult(ok, "sent ${list.size} fixtures, $heartbeats acknowledged by heartbeat, session ${if (ok) "still open" else "closed"}", details)
    }

    companion object {
        fun media() = FixtureScenario(
            "media-fixture",
            "emit loopback-format fixtures on /wearable/media and /wearable/media/command",
            LoopbackFixtures::media,
        )

        fun notify() = FixtureScenario(
            "notify-fixture",
            "emit loopback-format fixtures on /wearable/notification",
            LoopbackFixtures::notifications,
        )
    }
}

/**
 * (e) Opens a channel, streams [totalBytes] in [chunkBytes] chunks, sends the final marker, waits for the
 * acks (ordering checked by ChannelTable), then CLOSEs the channel.
 */
class ChannelsScenario(
    private val totalBytes: Int = C.DEFAULT_CHANNEL_TOTAL_BYTES,
    private val chunkBytes: Int = C.CHANNEL_CHUNK_BYTES,
    private val requireAcks: Boolean = true,
) : Scenario {
    override val name = "channels"
    override val summary = "open a channel, stream 8 KiB chunks + final marker, check acks, close"
    override val finite = true

    override fun run(ctx: ScenarioContext): ScenarioResult {
        val s = ctx.awaitSession() ?: return ScenarioResult(false, "no phone completed the handshake")
        val payload = ByteArray(totalBytes) { (it % 251).toByte() }
        val ch = s.openChannel(C.CHANNEL_PATH)
        val fullySent = s.streamChannel(ch, payload, chunkBytes)
        val frames = (payload.size + chunkBytes - 1) / chunkBytes + 1
        Log.info("channels: sent $frames data frames (${payload.size} B + final marker) on ${ch.id}; waiting for acks")
        val deadline = System.currentTimeMillis() + C.CHANNEL_ACK_TIMEOUT_MS
        while (s.isOpen && System.currentTimeMillis() < deadline && synchronized(s.channels) { ch.awaitingAck.isNotEmpty() }) {
            ctx.pause(20)
        }
        val (acked, missing, anomalies) = synchronized(s.channels) { Triple(ch.acked.toList(), ch.awaitingAck.toList(), ch.anomalies.toList()) }
        if (s.isOpen) s.closeChannel(ch)
        val details = listOf(
            "channel ${ch.id}: ${frames} data frames sent, acks received for requestIds $acked",
            "unacknowledged: $missing",
            "final marker acked: ${ch.finalAcked}",
        ) + anomalies.map { "anomaly: $it" }
        val acksOk = missing.isEmpty() && anomalies.none { "ordering" in it }
        val passed = fullySent && s.isOpen && anomalies.none { "ordering" in it } && (!requireAcks || acksOk)
        val summary = when {
            !s.isOpen -> "session closed during channel transfer"
            !fullySent -> "send window never reopened (phone did not ack)"
            acksOk -> "all $frames frames acked in order; channel closed"
            requireAcks -> "acks missing or out of order (${missing.size} unacked)"
            else -> "streamed and closed; ${missing.size} frames unacked (acks not required)"
        }
        return ScenarioResult(passed, summary, details)
    }
}
