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
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MalformedInputTest {
    private fun phoneWithRawWatch(listener: TransportListener, config: TransportConfig): Pair<WearableConnection, RawPeer> {
        val (a, b) = socketPair()
        val phone = WearableConnection.overSocket(a, config, listener)
        val watch = RawPeer(b)
        phone.start()
        assertNotNull(watch.read().connect)
        return phone to watch
    }

    @Test
    fun `bad length prefix and truncated protos do not kill the reader loop`() {
        val listener = RecordingListener()
        val config = phoneConfig { it.copy(maxFrameSize = 1024, maxSkippableFrameSize = 1L shl 20) }
        val (phone, watch) = phoneWithRawWatch(listener, config)
        watch.use {
            // 1. Length prefix above maxFrameSize (bytes follow): skipped.
            watch.sendRaw(StreamFrameLink.encodeFrame(ByteArray(5000) { 0x7f }))
            // 2. Truncated MessagePiece: field 1 claims 16 bytes, 1 present.
            watch.sendFrame(byteArrayOf(0x0a, 0x10, 0x01))
            // 3. Zero-length frame: a MessagePiece with no data.
            watch.sendFrame(ByteArray(0))
            // 4. Valid piece carrying a truncated RootMessage.
            val connectBytes = RootMessage(connect = Connect(id = "x".repeat(40))).encode()
            watch.sendPiece(MessagePiece(data_ = connectBytes.copyOf(10).toByteString(), thisPiece = 1, totalPieces = 1))
            // 5. Piece 2/2 without piece 1.
            watch.sendPiece(MessagePiece(data_ = connectBytes.toByteString(), thisPiece = 2, totalPieces = 2, queueId = 9, digest = "d"))
            // 6. Garbage bytes that happen to form a frame: random proto noise.
            watch.sendFrame(byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xff.toByte()))
            // 7. Finally a valid Connect: the session continues normally.
            watch.send(RootMessage(connect = TransportConfig.microgConnect(WATCH_ID, "Watch")))

            listener.await("handshake")
            assertNotNull(watch.read().syncStart)
            assertEquals(
                listOf(
                    ProtocolError.Kind.OVERSIZED_FRAME,
                    ProtocolError.Kind.MALFORMED_PIECE,
                    ProtocolError.Kind.MALFORMED_PIECE,
                    ProtocolError.Kind.MALFORMED_MESSAGE,
                    ProtocolError.Kind.MALFORMED_PIECE,
                    ProtocolError.Kind.MALFORMED_PIECE,
                ),
                listener.protocolErrors().map { it.kind },
            )
            assertTrue(phone.isOpen)
            assertEquals(ConnectionState.ESTABLISHED, phone.state)

            // And it still answers RPCs.
            watch.send(RootMessage(rpcRequest = Request(path = "/after", targetNodeId = PHONE_ID)))
            assertEquals("/after", (listener.await("rpc").value as Request).path)
            assertNotNull(watch.read().heartbeat)

            // A length prefix beyond the hard limit means the stream is desynchronised: clean close.
            watch.sendRaw(byteArrayOf(0x7f, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()))
            assertIs<FramingException>(listener.await("disconnected").value)
            assertTrue(phone.awaitClosed(5, TimeUnit.SECONDS))
            assertEquals(ConnectionState.CLOSED, phone.state)
        }
    }

    @Test
    fun `a throwing listener is reported and the next message is still delivered`() {
        val listener = object : RecordingListener() {
            override fun onRpcRequest(connection: TransportConnection, request: Request) {
                super.onRpcRequest(connection, request)
                if (request.path == "/boom") throw IllegalStateException("listener bug")
            }
        }
        val (phone, watch) = phoneWithRawWatch(listener, phoneConfig())
        watch.use {
            watch.send(RootMessage(rpcRequest = Request(path = "/boom")))
            watch.send(RootMessage(rpcRequest = Request(path = "/fine")))
            listener.awaitCount(2) { it.type == "rpc" }
            val error = listener.protocolErrors().single()
            assertEquals(ProtocolError.Kind.LISTENER_FAILURE, error.kind)
            assertIs<IllegalStateException>(error.cause)
            assertTrue(phone.isOpen)
        }
        phone.close()
    }

    @Test
    fun `unknown message and EOF mid-frame`() {
        val listener = RecordingListener()
        val (phone, watch) = phoneWithRawWatch(listener, phoneConfig())
        // A RootMessage with only an unknown field (tag 15, varint 1).
        watch.sendPiece(MessagePiece(data_ = byteArrayOf(0x78, 0x01).toByteString(), thisPiece = 1, totalPieces = 1))
        listener.await("unknownMessage")
        // Length says 100, only 3 bytes, then the peer hangs up.
        watch.sendRaw(byteArrayOf(0, 0, 0, 100, 1, 2, 3))
        watch.close()
        assertIs<java.io.IOException>(listener.await("disconnected").value)
        assertTrue(phone.awaitClosed(5, TimeUnit.SECONDS))
        assertTrue(listener.protocolErrors().isEmpty())
    }
}
