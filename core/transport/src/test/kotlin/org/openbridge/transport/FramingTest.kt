/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.Test
import org.openbridge.transport.proto.Connect
import org.openbridge.transport.proto.MessagePiece
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.util.Base64
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FramingTest {
    private val noClose = Closeable {}

    private fun link(bytes: ByteArray, chunks: List<Int>, maxFrame: Int = 1024, maxSkip: Long = 1 shl 20) =
        StreamFrameLink(ChunkedInputStream(bytes, chunks), ByteArrayOutputStream(), noClose, maxFrame, maxSkip)

    private fun rpc(path: String, size: Int, seed: Int = 1) =
        RootMessage(rpcRequest = Request(path = path, rawData = Random(seed).nextBytes(size).toByteString(), requestId = seed))

    private fun readAll(link: StreamFrameLink): List<Frame> {
        val frames = ArrayList<Frame>()
        while (true) {
            try {
                frames += link.readFrame()
            } catch (e: EOFException) {
                return frames
            }
        }
    }

    @Test
    fun `writes big-endian u32 length prefix then body`() {
        val out = ByteArrayOutputStream()
        StreamFrameLink(ChunkedInputStream(ByteArray(0), emptyList()), out, noClose)
            .writeFrames(listOf(ByteArray(0x0102) { 7 }, byteArrayOf(9)))
        val bytes = out.toByteArray()
        assertContentEquals(byteArrayOf(0, 0, 1, 2), bytes.copyOfRange(0, 4))
        assertEquals(4 + 0x0102 + 4 + 1, bytes.size)
        assertContentEquals(byteArrayOf(0, 0, 0, 1, 9), bytes.copyOfRange(4 + 0x0102, bytes.size))
        assertContentEquals(bytes.copyOfRange(4 + 0x0102, bytes.size), StreamFrameLink.encodeFrame(byteArrayOf(9)))
    }

    @Test
    fun `round trip of many messages through write and read`() {
        val encoder = PieceEncoder(null)
        val messages = (1..20).map { rpc("/p/$it", it * 13, it) }
        val out = ByteArrayOutputStream()
        val writer = StreamFrameLink(ChunkedInputStream(ByteArray(0), emptyList()), out, noClose)
        messages.forEach { writer.writeFrames(encoder.encode(it)) }

        val errors = ArrayList<ProtocolError>()
        val assembler = PieceAssembler(1 shl 20) { errors += it }
        val decoded = readAll(link(out.toByteArray(), listOf(Int.MAX_VALUE)))
            .map { assembler.accept((it as Frame.Data).bytes) }
        assertEquals(messages, decoded)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `several frames inside one PDU`() {
        val bodies = listOf(byteArrayOf(1), ByteArray(300) { it.toByte() }, ByteArray(0), byteArrayOf(4, 5))
        val stream = bodies.fold(ByteArray(0)) { acc, b -> acc + StreamFrameLink.encodeFrame(b) }
        // Everything arrives in a single read.
        val frames = readAll(link(stream, listOf(stream.size)))
        assertEquals(bodies.size, frames.size)
        bodies.zip(frames).forEach { (expected, frame) -> assertContentEquals(expected, (frame as Frame.Data).bytes) }
    }

    @Test
    fun `frames spanning PDUs, including a split length prefix`() {
        val bodies = (1..10).map { n -> ByteArray(n * 37) { (it * n).toByte() } }
        val stream = bodies.fold(ByteArray(0)) { acc, b -> acc + StreamFrameLink.encodeFrame(b) }
        val splits = listOf(
            listOf(1), // byte by byte (repeated below)
            listOf(2, 3, 1, 1000, 5, 7),
            List(200) { Random(it).nextInt(1, 64) },
        )
        for (pattern in splits) {
            val chunks = if (pattern == listOf(1)) List(stream.size) { 1 } else pattern
            val frames = readAll(link(stream, chunks))
            assertEquals(bodies.size, frames.size, "pattern $pattern")
            bodies.zip(frames).forEach { (expected, frame) -> assertContentEquals(expected, (frame as Frame.Data).bytes) }
        }
    }

    @Test
    fun `multi-piece message whose pieces span PDUs`() {
        val encoder = PieceEncoder(maxPieceDataSize = 50)
        val message = rpc("/big", 1000)
        val frames = encoder.encode(message)
        assertTrue(frames.size > 10)
        val stream = frames.fold(ByteArray(0)) { acc, b -> acc + StreamFrameLink.encodeFrame(b) }
        val errors = ArrayList<ProtocolError>()
        val assembler = PieceAssembler(1 shl 20) { errors += it }
        val results = readAll(link(stream, List(500) { 7 })).map { assembler.accept((it as Frame.Data).bytes) }
        assertTrue(results.dropLast(1).all { it == null })
        assertEquals(message, results.last())
        assertTrue(errors.isEmpty(), "$errors")
        assertEquals(0, assembler.pendingQueues)
    }

    @Test
    fun `oversized frame is skipped and the stream stays in sync`() {
        val stream = StreamFrameLink.encodeFrame(ByteArray(5000) { 1 }) + StreamFrameLink.encodeFrame(byteArrayOf(42))
        val frames = readAll(link(stream, List(100) { 333 }, maxFrame = 1024))
        assertEquals(2, frames.size)
        assertEquals(5000L, assertIs<Frame.Oversized>(frames[0]).length)
        assertContentEquals(byteArrayOf(42), assertIs<Frame.Data>(frames[1]).bytes)
    }

    @Test
    fun `length prefix above the hard limit is fatal, truncated body is EOF`() {
        val huge = byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 1, 2, 3)
        assertFailsWith<FramingException> { link(huge, listOf(huge.size)).readFrame() }

        val truncated = byteArrayOf(0, 0, 0, 10, 1, 2, 3)
        assertFailsWith<EOFException> { link(truncated, listOf(2, 2, 3)).readFrame() }
    }

    @Test
    fun `single piece is exactly what upstream sends`() {
        val message = RootMessage(connect = Connect(id = "n"))
        val piece = MessagePiece.ADAPTER.decode(PieceEncoder(null).encode(message).single())
        assertEquals(1, piece.thisPiece)
        assertEquals(1, piece.totalPieces)
        assertNull(piece.queueId)
        assertEquals(Digests.calculateDigest(message.encode()), piece.digest)
        assertEquals(message, RootMessage.ADAPTER.decode(piece.data_!!))
    }

    @Test
    fun `interleaved queues reassemble independently`() {
        val encoder = PieceEncoder(maxPieceDataSize = 40)
        val a = rpc("/a", 300, 1)
        val b = rpc("/b", 200, 2)
        val fa = encoder.encode(a)
        val fb = encoder.encode(b)
        val errors = ArrayList<ProtocolError>()
        val assembler = PieceAssembler(1 shl 20) { errors += it }
        val out = ArrayList<RootMessage>()
        val max = maxOf(fa.size, fb.size)
        for (i in 0 until max) {
            fa.getOrNull(i)?.let { assembler.accept(it)?.let(out::add) }
            fb.getOrNull(i)?.let { assembler.accept(it)?.let(out::add) }
        }
        assertEquals(setOf(a, b), out.toSet())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `reassembly errors are reported and do not poison later messages`() {
        val encoder = PieceEncoder(maxPieceDataSize = 40)
        val errors = ArrayList<ProtocolError>()
        val assembler = PieceAssembler(1 shl 20) { errors += it }

        // Out of order: piece 2 before piece 1.
        val ooo = encoder.encode(rpc("/x", 200, 3))
        assertNull(assembler.accept(ooo[1]))
        assertEquals(ProtocolError.Kind.MALFORMED_PIECE, errors.last().kind)

        // Digest mismatch: tamper with one piece's data.
        val pieces = encoder.encode(rpc("/y", 200, 4)).map { MessagePiece.ADAPTER.decode(it) }
        val tampered = pieces.mapIndexed { i, p ->
            if (i == 1) p.copy(data_ = ByteArray(p.data_!!.size) { 0x55 }.toByteString()) else p
        }
        tampered.forEach { assertNull(assembler.accept(it.encode())) }
        assertEquals(ProtocolError.Kind.DIGEST_MISMATCH, errors.last().kind)

        // A queue restarted before completion.
        val first = encoder.encode(rpc("/z", 200, 5))
        assembler.accept(first[0])
        val restarted = PieceEncoder(40).encode(rpc("/z2", 100, 6)).map { MessagePiece.ADAPTER.decode(it) }
            .map { it.copy(queueId = MessagePiece.ADAPTER.decode(first[0]).queueId).encode() }
        val result = restarted.map { assembler.accept(it) }.last()
        assertEquals(ProtocolError.Kind.INCOMPLETE_MESSAGE, errors.last().kind)
        assertEquals(rpc("/z2", 100, 6), result)

        // Too large.
        val small = PieceAssembler(100) { errors += it }
        encoder.encode(rpc("/big", 500, 7)).forEach { assertNull(small.accept(it)) }
        assertTrue(errors.any { it.kind == ProtocolError.Kind.MESSAGE_TOO_LARGE }, "$errors")

        // Still works afterwards.
        val ok = rpc("/ok", 120, 8)
        assertEquals(ok, encoder.encode(ok).map { assembler.accept(it) }.last())
        assertEquals(0, assembler.pendingQueues)
    }

    @Test
    fun `lenient single piece without piece numbers`() {
        val message = RootMessage(connect = Connect(id = "lenient"))
        val assembler = PieceAssembler(1 shl 20) { error("unexpected $it") }
        assertNotNull(assembler.accept(MessagePiece(data_ = message.encode().toByteString()).encode()))
    }

    @Test
    fun `digest is upstream url-safe base64 without padding`() {
        for (n in 0..40) {
            val bytes = Random(n).nextBytes(n)
            assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), Digests.base64encode(bytes))
        }
        // SHA-1("abc") = a9993e364706816aba3e25717850c26c9cd0d89d
        assertEquals("qZk-NkcGgWq6PiVxeFDCbJzQ2J0", Digests.calculateDigest("abc".toByteArray()))
    }
}
