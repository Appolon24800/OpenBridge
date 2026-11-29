package org.openbridge.testserver

import org.microg.wearable.SocketWearableConnection
import org.microg.wearable.WearableConnection
import org.microg.wearable.proto.RootMessage
import org.openbridge.testserver.log.FrameLog
import org.openbridge.testserver.session.ChannelTable
import org.openbridge.testserver.session.LocalIdentity
import org.openbridge.testserver.session.Messages
import org.openbridge.testserver.wire.FrameCodec
import org.openbridge.testserver.wire.FrameConnection
import org.openbridge.testserver.wire.FramingException
import org.openbridge.testserver.wire.Hex
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FramingRoundTripTest {
    private val log = FrameLog(0, null, 32)

    private fun samples(): List<RootMessage> {
        val id = LocalIdentity()
        val table = Messages.syncTable(id.nodeId, 3, "phone", 7)
        val (_, open) = ChannelTable(id.nodeId).open("/p", "phone")
        return listOf(
            Messages.connect(id),
            Messages.syncStart(table),
            Messages.heartbeat(),
            Messages.rpc(1, id.nodeId, "phone", "/wearable/media/command", byteArrayOf(1)),
            Messages.rpc(2, id.nodeId, "phone", "/big", ByteArray(100_000) { it.toByte() }),
            Messages.channel(open),
        )
    }

    private fun writeAll(messages: List<RootMessage>): ByteArray {
        val out = ByteArrayOutputStream()
        val conn = FrameConnection(ByteArrayInputStream(ByteArray(0)), out, log, Int.MAX_VALUE) {}
        messages.forEach { conn.send(it) }
        return out.toByteArray()
    }

    private fun reader(bytes: ByteArray, cap: Int = Int.MAX_VALUE) =
        FrameConnection(ByteArrayInputStream(bytes), ByteArrayOutputStream(), log, cap) {}

    @Test
    fun `heartbeat frame matches the documented layout`() {
        val frame = writeAll(listOf(Messages.heartbeat()))
        // RootMessage.heartbeat is field 11, length-delimited: tag 0x5a, length 0.
        assertEquals("5a00", Hex.encode(Messages.heartbeat().toByteArray()))
        val len = java.nio.ByteBuffer.wrap(frame, 0, 4).int
        assertEquals(frame.size - 4, len, "u32 BE length excludes the prefix")
        val piece = FrameCodec.parsePiece(frame.copyOfRange(4, frame.size))
        assertEquals(1, piece.thisPiece)
        assertEquals(1, piece.totalPieces)
        assertEquals(WearableConnection.calculateDigest(byteArrayOf(0x5a, 0)), piece.digest)
        assertContentEquals(frame, FrameCodec.encodeFrame(Messages.heartbeat()), "FrameCodec == vendored writer")
    }

    @Test
    fun `messages round-trip through the vendored writer and reader`() {
        val msgs = samples()
        val r = reader(writeAll(msgs))
        msgs.forEach { assertEquals(it, r.receive()) }
        assertThrows<EOFException> { r.receive() }
    }

    @Test
    fun `frames interoperate with vendored SocketWearableConnection over TCP`() {
        val msgs = samples()
        ServerSocket(0).use { ss ->
            val client = Socket("127.0.0.1", ss.localPort)
            val server = ss.accept()
            val vendored = object : SocketWearableConnection(server, NOOP) {
                fun next(): RootMessage = readMessage()
            }
            val ours = FrameConnection(client.getInputStream(), client.getOutputStream(), log, Int.MAX_VALUE) { client.close() }
            val t = Thread { msgs.forEach { ours.send(it) } }.apply { start() }
            msgs.forEach { assertEquals(it, vendored.next()) }
            t.join()
            // and back: vendored writer -> our reader
            msgs.forEach { vendored.writeMessage(it) }
            msgs.forEach { assertEquals(it, ours.receive()) }
            client.close()
            server.close()
        }
    }

    @Test
    fun `multi-piece messages are reassembled by the vendored reader`() {
        val msg = Messages.rpc(5, "w", "p", "/frag", ByteArray(1000) { (it * 7).toByte() })
        val wire = FrameCodec.multiPiece(msg, 300, 3).flatMap { FrameCodec.lengthPrefixed(it.toByteArray()).toList() }.toByteArray()
        assertEquals(msg, reader(wire).receive())
    }

    @Test
    fun `outbound splitting with maxPieceDataBytes is reassembled by the vendored reader`() {
        val out = ByteArrayOutputStream()
        val conn = FrameConnection(ByteArrayInputStream(ByteArray(0)), out, log, Int.MAX_VALUE, maxPieceDataBytes = 512) {}
        val big = Messages.rpc(9, "w", "p", "/split", ByteArray(5000) { it.toByte() })
        conn.send(big)
        conn.send(Messages.heartbeat()) // below the limit: single piece
        val r = reader(out.toByteArray())
        assertEquals(big, r.receive())
        assertEquals(Messages.heartbeat(), r.receive())
        val firstPiece = FrameCodec.parsePiece(out.toByteArray().let { it.copyOfRange(4, 4 + java.nio.ByteBuffer.wrap(it, 0, 4).int) })
        assertEquals(10, firstPiece.totalPieces)
    }

    @Test
    fun `bad digest on multi-piece and out-of-order pieces are rejected`() {
        val msg = Messages.rpc(5, "w", "p", "/frag", ByteArray(100))
        val bad = FrameCodec.multiPiece(msg, 60, 1, digestOverride = "nope")
            .flatMap { FrameCodec.lengthPrefixed(it.toByteArray()).toList() }.toByteArray()
        assertThrows<IOException> { reader(bad).receive() }
        val second = FrameCodec.lengthPrefixed(FrameCodec.multiPiece(msg, 60, 1)[1].toByteArray())
        assertThrows<IOException> { reader(second).receive() }
    }

    @Test
    fun `length prefixes outside the cap are refused`() {
        assertThrows<FramingException> { reader(FrameCodec.lengthPrefix(-1)).receive() }
        assertThrows<FramingException> { reader(FrameCodec.lengthPrefix(1000), cap = 999).receive() }
    }

    @Test
    fun `describe shows proto field names`() {
        val payload = FrameCodec.singlePiece(Messages.syncStart(Messages.syncTable("w", 1, "p", 2))).toByteArray()
        val text = FrameCodec.describePayload(payload)
        assertTrue("syncStart=SyncStart{receivedSeqId=-1, syncTable=[SyncTableEntry{key=\"cloud\", value=1}" in text, text)
        assertTrue("version=2" in text, text)
    }

    private companion object {
        val NOOP = object : WearableConnection.Listener {
            override fun onConnected(connection: WearableConnection) {}
            override fun onMessage(connection: WearableConnection, message: RootMessage) {}
            override fun onDisconnected() {}
        }
    }
}
