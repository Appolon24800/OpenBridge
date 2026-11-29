package org.openbridge.testserver.session

import okio.ByteString
import org.microg.wearable.proto.ChannelControlRequest
import org.microg.wearable.proto.ChannelDataAckRequest
import org.microg.wearable.proto.ChannelDataHeader
import org.microg.wearable.proto.ChannelDataRequest
import org.microg.wearable.proto.ChannelRequest
import org.microg.wearable.proto.Request
import org.openbridge.testserver.ProtocolConstants as C
import java.io.ByteArrayOutputStream

/**
 * Channel state of one session, pure (no I/O): methods return the [Request]s to send as
 * `RootMessage.channelRequest`. Wire shapes follow message-catalog.md §9.
 *
 * Behaviour of the fake watch:
 *  - every inbound ChannelDataRequest on a known channel is acknowledged immediately, in arrival order, with a
 *    ChannelDataAckRequest carrying the same requestId and the same finalMessage flag;
 *  - inbound requestIds are checked to run 0,1,2,… with the final marker either continuing the sequence or
 *    using [C.CHANNEL_FINAL_REQUEST_ID] (the PR convention); anomalies are recorded, data is still acked;
 *  - for channels we stream on, inbound acks must match the oldest unacknowledged requestId; anything else is
 *    recorded as an ordering violation;
 *  - [closeAll] produces CLOSE requests for every open channel (used on shutdown).
 */
class ChannelTable(private val localNodeId: String, firstChannelId: Long = C.WATCH_CHANNEL_ID_BASE) {
    enum class Opener { LOCAL, PEER }

    class Channel(val id: Long, val opener: Opener, val path: String, val peerNodeId: String) {
        /** Next requestId for data we send. */
        var nextOutRequestId = 0L
        /** RequestIds we sent and that still wait for an ack, oldest first. */
        val awaitingAck = ArrayDeque<Long>()
        val acked = mutableListOf<Long>()
        var finalAcked = false
        var finalSent = false
        /** Expected requestId of the next inbound data request. */
        var nextInRequestId = 0L
        var inputClosed = false
        val received = ByteArrayOutputStream()
        val anomalies = mutableListOf<String>()
        var closed = false

        val weAreOperator: Boolean get() = opener == Opener.LOCAL
        override fun toString() = "channel $id (${opener.name.lowercase()}-opened, $path)"
    }

    sealed interface Event {
        data class Opened(val channel: Channel) : Event
        data class Data(val channel: Channel, val requestId: Long, val bytes: Int, val final: Boolean) : Event
        data class Acked(val channel: Channel, val requestId: Long, val final: Boolean) : Event
        data class Closed(val channel: Channel, val errorCode: Int?) : Event
        data class Anomaly(val text: String) : Event
    }

    /** Result of handling one inbound channel Request. */
    data class Outcome(val replies: List<Request>, val events: List<Event>)

    private var nextLocalId = firstChannelId
    private val channels = LinkedHashMap<Pair<Long, Opener>, Channel>()

    @Synchronized fun openChannels(): List<Channel> = channels.values.filter { !it.closed }

    @Synchronized fun find(id: Long, opener: Opener): Channel? = channels[id to opener]

    // ----------------------------------------------------------------------------------- outbound

    /** Opens a channel from the watch side. Returns the channel and the OPEN request to send. */
    @Synchronized
    fun open(path: String, peerNodeId: String): Pair<Channel, Request> {
        val ch = Channel(nextLocalId++, Opener.LOCAL, path, peerNodeId)
        channels[ch.id to Opener.LOCAL] = ch
        val control = ChannelControlRequest.Builder()
            .type(C.CHANNEL_TYPE_OPEN)
            .channelId(ch.id)
            .fromChannelOperator(true)
            .packageName(C.FAKE_WATCH_PACKAGE)
            .signatureDigest(C.FAKE_SIGNATURE_DIGEST)
            .path(path)
            .build()
        return ch to wrap(ch, path, ChannelRequest.Builder().channelControlRequest(control).build())
    }

    /**
     * Data requests for [payload] in [chunkBytes] pieces with requestIds continuing from the channel's
     * counter, then (if [final]) the empty final marker `{requestId=-1, finalMessage=true}`.
     */
    @Synchronized
    fun data(ch: Channel, payload: ByteArray, chunkBytes: Int = C.CHANNEL_CHUNK_BYTES, final: Boolean = true): List<Request> {
        require(chunkBytes > 0)
        check(!ch.finalSent) { "$ch: output already finished" }
        val out = mutableListOf<Request>()
        var off = 0
        while (off < payload.size) {
            val end = minOf(off + chunkBytes, payload.size)
            out += dataRequest(ch, ch.nextOutRequestId++, payload.copyOfRange(off, end), false)
            off = end
        }
        if (final) {
            out += dataRequest(ch, C.CHANNEL_FINAL_REQUEST_ID, ByteArray(0), true)
            ch.finalSent = true
        }
        return out
    }

    private fun dataRequest(ch: Channel, requestId: Long, bytes: ByteArray, final: Boolean): Request {
        ch.awaitingAck.addLast(requestId)
        val data = ChannelDataRequest.Builder()
            .header(header(ch, requestId))
            .payload(ByteString.of(*bytes))
            .finalMessage(final)
            .build()
        return wrap(ch, ch.path, ChannelRequest.Builder().channelDataRequest(data).build())
    }

    @Synchronized
    fun close(ch: Channel, errorCode: Int = C.CHANNEL_CLOSE_NORMAL): Request {
        ch.closed = true
        val control = ChannelControlRequest.Builder()
            .type(C.CHANNEL_TYPE_CLOSE)
            .channelId(ch.id)
            .fromChannelOperator(ch.weAreOperator)
            .closeErrorCode(errorCode)
            .build()
        return wrap(ch, "", ChannelRequest.Builder().channelControlRequest(control).build())
    }

    /** CLOSE requests for every channel still open (shutdown path). */
    @Synchronized
    fun closeAll(errorCode: Int = C.CHANNEL_CLOSE_ON_SHUTDOWN): List<Pair<Channel, Request>> =
        openChannels().map { it to close(it, errorCode) }

    // ----------------------------------------------------------------------------------- inbound

    @Synchronized
    fun onInbound(request: Request, fallbackPeerNodeId: String): Outcome {
        val cr = request.request ?: return Outcome(emptyList(), listOf(Event.Anomaly("channelRequest without ChannelRequest body")))
        val peer = request.sourceNodeId?.takeIf { it.isNotEmpty() } ?: fallbackPeerNodeId
        return when {
            cr.channelControlRequest != null -> onControl(cr.channelControlRequest, request, peer)
            cr.channelDataRequest != null -> onData(cr.channelDataRequest)
            cr.channelDataAckRequest != null -> onAck(cr.channelDataAckRequest)
            else -> Outcome(emptyList(), listOf(Event.Anomaly("empty ChannelRequest")))
        }
    }

    private fun onControl(c: ChannelControlRequest, request: Request, peer: String): Outcome {
        val id = c.channelId ?: 0L
        return when (c.type) {
            C.CHANNEL_TYPE_OPEN -> {
                if (id <= 0) return Outcome(emptyList(), listOf(Event.Anomaly("OPEN with invalid channelId $id")))
                val events = mutableListOf<Event>()
                if (channels.containsKey(id to Opener.LOCAL)) events += Event.Anomaly("peer OPEN reuses id $id of a watch-opened channel")
                val existing = channels[id to Opener.PEER]
                if (existing != null && !existing.closed) events += Event.Anomaly("peer re-OPENs live channel $id")
                val path = c.path?.takeIf { it.isNotEmpty() } ?: request.path ?: ""
                val ch = Channel(id, Opener.PEER, path, peer)
                channels[id to Opener.PEER] = ch
                events += Event.Opened(ch)
                Outcome(emptyList(), events)
            }
            C.CHANNEL_TYPE_CLOSE -> {
                val ch = lookup(id, c.fromChannelOperator)
                    ?: return Outcome(emptyList(), listOf(Event.Anomaly("CLOSE for unknown channel $id")))
                ch.closed = true
                Outcome(emptyList(), listOf(Event.Closed(ch, c.closeErrorCode)))
            }
            else -> Outcome(emptyList(), listOf(Event.Anomaly("unknown ChannelControlRequest.type ${c.type} for channel $id")))
        }
    }

    private fun onData(d: ChannelDataRequest): Outcome {
        val h = d.header ?: return Outcome(emptyList(), listOf(Event.Anomaly("data request without header")))
        val id = h.channelId ?: 0L
        val ch = lookup(id, h.fromChannelOperator)
            ?: return Outcome(emptyList(), listOf(Event.Anomaly("data for unknown channel $id dropped (not acked)")))
        val events = mutableListOf<Event>()
        val rid = h.requestId ?: run { events += Event.Anomaly("$ch: data without requestId"); -2L }
        val final = d.finalMessage == true
        if (ch.inputClosed) events += anomaly(ch, "data after final message (requestId $rid)")
        if (ch.closed) events += anomaly(ch, "data on closed channel (requestId $rid)")
        val inSequence = rid == ch.nextInRequestId || (final && rid == C.CHANNEL_FINAL_REQUEST_ID)
        if (!inSequence) events += anomaly(ch, "out-of-order data: got requestId $rid, expected ${ch.nextInRequestId}")
        if (rid >= 0) ch.nextInRequestId = rid + 1
        val bytes = d.payload?.toByteArray() ?: ByteArray(0)
        ch.received.write(bytes)
        if (final) ch.inputClosed = true
        events += Event.Data(ch, rid, bytes.size, final)
        val ack = ChannelDataAckRequest.Builder().header(header(ch, rid)).finalMessage(final).build()
        return Outcome(listOf(wrap(ch, ch.path, ChannelRequest.Builder().channelDataAckRequest(ack).build())), events)
    }

    private fun onAck(a: ChannelDataAckRequest): Outcome {
        val h = a.header ?: return Outcome(emptyList(), listOf(Event.Anomaly("ack without header")))
        val id = h.channelId ?: 0L
        // Acks normally refer to channels we stream on (LOCAL); a peer echoing our header flag still resolves.
        val ch = lookup(id, h.fromChannelOperator, preferLocal = true)
            ?: return Outcome(emptyList(), listOf(Event.Anomaly("ack for unknown channel $id")))
        val rid = h.requestId ?: -2L
        val events = mutableListOf<Event>()
        val head = ch.awaitingAck.firstOrNull()
        if (head == null) {
            events += anomaly(ch, "ack for requestId $rid but nothing is awaiting an ack")
        } else if (head != rid) {
            events += anomaly(ch, "ack ordering violation: got requestId $rid, oldest unacked is $head")
            ch.awaitingAck.remove(rid)
        } else {
            ch.awaitingAck.removeFirst()
        }
        ch.acked += rid
        val final = a.finalMessage == true
        if (final) ch.finalAcked = true
        events += Event.Acked(ch, rid, final)
        return Outcome(emptyList(), events)
    }

    /**
     * Finds the channel a frame refers to. [senderIsOperator] is the frame's fromChannelOperator (sender's
     * perspective, see [C.FROM_OPERATOR_MEANS_SENDER_OPENED]): true = the sender (peer) opened it. If that
     * lookup misses (the PR always sends true), falls back to the only channel with that id.
     */
    private fun lookup(id: Long, senderIsOperator: Boolean?, preferLocal: Boolean = false): Channel? {
        val primary = when (senderIsOperator) {
            true -> channels[id to Opener.PEER]
            false -> channels[id to Opener.LOCAL]
            null -> null
        }
        if (primary != null) return primary
        val order = if (preferLocal) listOf(Opener.LOCAL, Opener.PEER) else listOf(Opener.PEER, Opener.LOCAL)
        return order.firstNotNullOfOrNull { channels[id to it] }
    }

    private fun anomaly(ch: Channel, text: String): Event.Anomaly {
        ch.anomalies += text
        return Event.Anomaly("$ch: $text")
    }

    private fun header(ch: Channel, requestId: Long) = ChannelDataHeader.Builder()
        .channelId(ch.id)
        .fromChannelOperator(ch.weAreOperator)
        .requestId(requestId)
        .build()

    private fun wrap(ch: Channel, path: String, body: ChannelRequest): Request = Request.Builder()
        .path(path)
        .sourceNodeId(localNodeId)
        .targetNodeId(ch.peerNodeId)
        .packageName(C.FAKE_WATCH_PACKAGE)
        .signatureDigest(C.FAKE_SIGNATURE_DIGEST)
        .request(body)
        .build()
}
