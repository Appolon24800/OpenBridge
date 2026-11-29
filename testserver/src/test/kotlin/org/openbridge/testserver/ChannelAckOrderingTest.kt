package org.openbridge.testserver

import okio.ByteString
import org.microg.wearable.proto.ChannelControlRequest
import org.microg.wearable.proto.ChannelDataAckRequest
import org.microg.wearable.proto.ChannelDataHeader
import org.microg.wearable.proto.ChannelDataRequest
import org.microg.wearable.proto.ChannelRequest
import org.microg.wearable.proto.Request
import org.openbridge.testserver.session.ChannelTable
import org.openbridge.testserver.session.ChannelTable.Event
import org.openbridge.testserver.ProtocolConstants as C
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChannelAckOrderingTest {
    private fun req(cr: ChannelRequest) = Request.Builder().sourceNodeId("phone").targetNodeId("watch").path("/c").request(cr).build()

    private fun phoneOpen(id: Long) = req(
        ChannelRequest.Builder().channelControlRequest(
            ChannelControlRequest.Builder().type(C.CHANNEL_TYPE_OPEN).channelId(id).fromChannelOperator(true).path("/c").build(),
        ).build(),
    )

    private fun phoneData(id: Long, rid: Long, bytes: Int, final: Boolean = false) = req(
        ChannelRequest.Builder().channelDataRequest(
            ChannelDataRequest.Builder()
                .header(ChannelDataHeader.Builder().channelId(id).fromChannelOperator(true).requestId(rid).build())
                .payload(ByteString.of(*ByteArray(bytes))).finalMessage(final).build(),
        ).build(),
    )

    private fun phoneAck(id: Long, rid: Long, final: Boolean = false) = req(
        ChannelRequest.Builder().channelDataAckRequest(
            ChannelDataAckRequest.Builder()
                .header(ChannelDataHeader.Builder().channelId(id).fromChannelOperator(false).requestId(rid).build())
                .finalMessage(final).build(),
        ).build(),
    )

    @Test
    fun `inbound data is acked in arrival order with matching requestIds and final flag`() {
        val t = ChannelTable("watch")
        t.onInbound(phoneOpen(1), "phone")
        val acks = (0L..2L).map { t.onInbound(phoneData(1, it, 8192), "phone") } + t.onInbound(phoneData(1, -1, 0, final = true), "phone")
        val ackBodies = acks.map { it.replies.single().request.channelDataAckRequest }
        assertEquals(listOf(0L, 1L, 2L, -1L), ackBodies.map { it.header.requestId })
        assertEquals(listOf(false, false, false, true), ackBodies.map { it.finalMessage })
        assertTrue(ackBodies.all { it.header.channelId == 1L && it.header.fromChannelOperator == false }, "we did not open it")
        val ch = assertNotNull(t.find(1, ChannelTable.Opener.PEER))
        assertEquals(3 * 8192, ch.received.size())
        assertTrue(ch.inputClosed)
        assertTrue(ch.anomalies.isEmpty(), ch.anomalies.toString())
        // ack Request is addressed back to the phone on the channel path
        val r = acks.first().replies.single()
        assertEquals("watch", r.sourceNodeId)
        assertEquals("phone", r.targetNodeId)
    }

    @Test
    fun `out-of-sequence inbound data is still acked but recorded`() {
        val t = ChannelTable("watch")
        t.onInbound(phoneOpen(4), "phone")
        t.onInbound(phoneData(4, 0, 10), "phone")
        val skip = t.onInbound(phoneData(4, 2, 10), "phone")
        assertEquals(2L, skip.replies.single().request.channelDataAckRequest.header.requestId)
        assertTrue(skip.events.any { it is Event.Anomaly && "out-of-order" in it.text })
    }

    @Test
    fun `data for unknown channel is dropped without ack`() {
        val out = ChannelTable("watch").onInbound(phoneData(99, 0, 1), "phone")
        assertTrue(out.replies.isEmpty())
        assertTrue(out.events.single() is Event.Anomaly)
    }

    @Test
    fun `outbound stream - in-order acks drain the window`() {
        val t = ChannelTable("watch")
        val (ch, open) = t.open(C.CHANNEL_PATH, "phone")
        assertEquals(C.WATCH_CHANNEL_ID_BASE, ch.id)
        assertEquals(C.CHANNEL_TYPE_OPEN, open.request.channelControlRequest.type)
        val frames = t.data(ch, ByteArray(3 * 8192 + 100), 8192)
        assertEquals(listOf(0L, 1L, 2L, 3L, C.CHANNEL_FINAL_REQUEST_ID), frames.map { it.request.channelDataRequest.header.requestId })
        assertEquals(listOf(8192, 8192, 8192, 100, 0), frames.map { it.request.channelDataRequest.payload.size() })
        assertTrue(frames.last().request.channelDataRequest.finalMessage)
        listOf(0L, 1L, 2L, 3L).forEach { t.onInbound(phoneAck(ch.id, it), "phone") }
        t.onInbound(phoneAck(ch.id, -1, final = true), "phone")
        assertTrue(ch.awaitingAck.isEmpty())
        assertTrue(ch.finalAcked)
        assertTrue(ch.anomalies.isEmpty(), ch.anomalies.toString())
    }

    @Test
    fun `outbound stream - reordered ack is an ordering violation`() {
        val t = ChannelTable("watch")
        val (ch, _) = t.open(C.CHANNEL_PATH, "phone")
        t.data(ch, ByteArray(3 * 10), 10, final = false)
        t.onInbound(phoneAck(ch.id, 0), "phone")
        val ev = t.onInbound(phoneAck(ch.id, 2), "phone").events
        assertTrue(ev.any { it is Event.Anomaly && "ordering violation" in it.text }, ev.toString())
        assertEquals(listOf(1L), ch.awaitingAck.toList())
    }

    @Test
    fun `closeAll emits CLOSE for every open channel`() {
        val t = ChannelTable("watch")
        val (mine, _) = t.open("/a", "phone")
        t.onInbound(phoneOpen(7), "phone")
        val closes = t.closeAll()
        assertEquals(setOf(mine.id, 7L), closes.map { it.second.request.channelControlRequest.channelId }.toSet())
        assertTrue(closes.all { it.second.request.channelControlRequest.type == C.CHANNEL_TYPE_CLOSE })
        assertTrue(t.openChannels().isEmpty())
    }
}
