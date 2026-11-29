/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

import okio.ByteString.Companion.encodeUtf8
import org.junit.jupiter.api.Test
import org.openbridge.transport.proto.ChannelControlRequest
import org.openbridge.transport.proto.ChannelDataAckRequest
import org.openbridge.transport.proto.ChannelDataHeader
import org.openbridge.transport.proto.ChannelDataRequest
import org.openbridge.transport.proto.ChannelRequest
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChannelTest {
    private fun channelEvents(listener: RecordingListener) =
        listener.snapshot().filter { it.type.startsWith("channel") }

    @Test
    fun `open, data with acks, close - in order on both sides`() {
        ConnectedPair().use { pair ->
            val ch = pair.phone.openChannel("/tether", "com.example.app", "sig-digest")
            assertTrue(ch.isOperator)
            val remote = assertNotNull(pair.watchListener.await("channelOpened").channel)
            assertEquals(ch.channelId, remote.channelId)
            assertFalse(remote.isOperator)
            assertEquals("/tether", remote.path)
            assertEquals("com.example.app", remote.packageName)
            assertEquals("sig-digest", remote.signatureDigest)

            listOf("a", "b", "c").forEach { ch.send(it.toByteArray()) }
            ch.finishOutput()
            assertTrue(ch.awaitAllAcked(5, TimeUnit.SECONDS))
            assertTrue(ch.isOutputClosed)

            // Watch -> phone on the same channel.
            remote.send("pong".toByteArray(), finalMessage = true)
            assertTrue(remote.awaitAllAcked(5, TimeUnit.SECONDS))
            pair.phoneListener.await("channelData")

            ch.close(7).get(5, TimeUnit.SECONDS)
            pair.watchListener.await("channelClosed")

            val watchSide = channelEvents(pair.watchListener).map { "${it.type}:${it.value ?: ""}:${it.flag ?: ""}" }
            assertEquals(
                listOf(
                    "channelOpened::",
                    "channelData:a:false",
                    "channelData:b:false",
                    "channelData:c:false",
                    "channelData::true",
                    "channelAck:0:true",
                    "channelClosed:7:true",
                ),
                watchSide,
            )
            val phoneSide = channelEvents(pair.phoneListener).map { "${it.type}:${it.value ?: ""}:${it.flag ?: ""}" }
            assertEquals(
                listOf(
                    "channelAck:0:false",
                    "channelAck:1:false",
                    "channelAck:2:false",
                    "channelAck:3:true",
                    "channelData:pong:true",
                    "channelClosed:7:false",
                ),
                phoneSide,
            )
            assertFalse(ch.isOpen)
            assertFalse(remote.isOpen)
            assertTrue(remote.isInputClosed)
            assertTrue(pair.phone.channels.isEmpty())
            assertTrue(pair.watch.channels.isEmpty())

            // On the wire: the watch (not the operator) acks with fromChannelOperator=false and echoes requestIds.
            val acks = pair.phoneListener.of("message").map { it.value as RootMessage }
                .mapNotNull { it.channelRequest?.request?.channelDataAckRequest }
            assertEquals(listOf(0L, 1L, 2L, 3L), acks.map { it.header_!!.requestId })
            assertTrue(acks.all { it.header_!!.fromChannelOperator == false && it.header_.channelId == ch.channelId })
            assertEquals(listOf(false, false, false, true), acks.map { it.finalMessage })
            val data = pair.watchListener.of("message").map { it.value as RootMessage }
                .mapNotNull { it.channelRequest }
            assertTrue(data.all { it.sourceNodeId == PHONE_ID && it.targetNodeId == WATCH_ID })
            assertTrue(
                data.mapNotNull { it.request?.channelDataRequest }.all { it.header_!!.fromChannelOperator == true },
            )
            assertTrue(pair.phoneListener.protocolErrors().isEmpty(), "${pair.phoneListener.protocolErrors()}")
            assertTrue(pair.watchListener.protocolErrors().isEmpty(), "${pair.watchListener.protocolErrors()}")
        }
    }

    @Test
    fun `same channel id in both directions is kept apart by fromChannelOperator`() {
        val (a, b) = socketPair()
        val listener = RecordingListener()
        val phone = WearableConnection.overSocket(a, phoneConfig(), listener)
        RawPeer(b).use { watch ->
            phone.start()
            watch.read()
            watch.send(RootMessage(connect = TransportConfig.microgConnect(WATCH_ID, "Watch")))
            watch.read() // SyncStart
            listener.await("handshake")

            val mine = phone.openChannel("/mine", "pkg", null)
            assertEquals(1L, mine.channelId)
            assertEquals(1L, watch.read().channelRequest?.request?.channelControlRequest?.channelId)

            // The watch independently opens its own channel 1.
            fun channel(request: ChannelRequest) = RootMessage(channelRequest = Request(sourceNodeId = WATCH_ID, request = request))
            watch.send(
                channel(
                    ChannelRequest(
                        channelControlRequest = ChannelControlRequest(
                            type = ChannelControlType.OPEN, channelId = 1L, fromChannelOperator = true, path = "/theirs",
                        ),
                    ),
                ),
            )
            val theirs = assertNotNull(listener.await("channelOpened").channel)
            assertEquals(1L, theirs.channelId)
            assertNotSame(mine, theirs)
            assertEquals(2, phone.channels.size)

            // The phone answers the open before anything else: that answer is what completes the peer's
            // openChannel. Same channel id, fromChannelOperator false, and the envelope a stock watch
            // requires: field 5 set, the priority, a generation of 0.
            val answer = watch.read().channelRequest!!
            val openAck = assertNotNull(answer.request?.channelControlRequest)
            assertEquals(ChannelControlType.OPEN_ACK, openAck.type)
            assertEquals(1L, openAck.channelId)
            assertEquals(false, openAck.fromChannelOperator)
            assertEquals(0, answer.unknown5)
            assertEquals(WearableConnection.REQUEST_PRIORITY_NORMAL, answer.priority)
            assertEquals(0, answer.generation)
            assertEquals(WATCH_ID, answer.targetNodeId)
            assertEquals(PHONE_ID, answer.sourceNodeId)
            assertTrue(answer.path.isNullOrEmpty())

            // A repeated open for the same channel is answered again and opens nothing.
            watch.send(
                channel(
                    ChannelRequest(
                        channelControlRequest = ChannelControlRequest(
                            type = ChannelControlType.OPEN, channelId = 1L, fromChannelOperator = true, path = "/theirs",
                        ),
                    ),
                ),
            )
            val again = assertNotNull(watch.read().channelRequest?.request?.channelControlRequest)
            assertEquals(ChannelControlType.OPEN_ACK, again.type)
            assertEquals(2, phone.channels.size)

            // Data on THEIR channel 1 (sender is operator).
            watch.send(
                channel(
                    ChannelRequest(
                        channelDataRequest = ChannelDataRequest(
                            header_ = ChannelDataHeader(channelId = 1L, fromChannelOperator = true, requestId = 10L),
                            payload = "to-theirs".encodeUtf8(),
                        ),
                    ),
                ),
            )
            val got = listener.await("channelData")
            assertSame(theirs, got.channel)
            val ack = assertNotNull(watch.read().channelRequest?.request?.channelDataAckRequest)
            assertEquals(ChannelDataHeader(channelId = 1L, fromChannelOperator = false, requestId = 10L), ack.header_)

            // Our data on OUR channel 1, and the watch's ack for it (sender is not operator).
            mine.send("to-watch".toByteArray())
            val ours = assertNotNull(watch.read().channelRequest?.request?.channelDataRequest)
            assertEquals(true, ours.header_!!.fromChannelOperator)
            watch.send(
                channel(
                    ChannelRequest(
                        channelDataAckRequest = ChannelDataAckRequest(
                            header_ = ChannelDataHeader(channelId = 1L, fromChannelOperator = false, requestId = ours.header_.requestId),
                        ),
                    ),
                ),
            )
            assertSame(mine, listener.await("channelAck").channel)

            // Close THEIR channel; ours stays open.
            watch.send(
                channel(
                    ChannelRequest(
                        channelControlRequest = ChannelControlRequest(type = ChannelControlType.CLOSE, channelId = 1L, fromChannelOperator = true, closeErrorCode = 0),
                    ),
                ),
            )
            assertSame(theirs, listener.await("channelClosed").channel)
            assertTrue(mine.isOpen)
            assertEquals(listOf(mine), phone.channels.toList())

            // A new local channel skips ids the peer is using? (none now) -> 2.
            assertEquals(2L, phone.openChannel("/next", "pkg", null).channelId)
            assertTrue(listener.protocolErrors().isEmpty(), "${listener.protocolErrors()}")
        }
        phone.close()
    }

    @Test
    fun `send window blocks until the peer acks`() {
        val (a, b) = socketPair()
        val listener = RecordingListener()
        val phone = WearableConnection.overSocket(a, phoneConfig { it.copy(channelSendWindow = 2) }, listener)
        RawPeer(b).use { watch ->
            phone.start()
            watch.read()
            watch.send(RootMessage(connect = TransportConfig.microgConnect(WATCH_ID, "Watch")))
            watch.read()
            listener.await("handshake")
            val ch = phone.openChannel("/w", "pkg", null)
            watch.read() // OPEN
            ch.send(byteArrayOf(1)).get(5, TimeUnit.SECONDS)
            ch.send(byteArrayOf(2)).get(5, TimeUnit.SECONDS)
            val third = CompletableFuture.supplyAsync { ch.send(byteArrayOf(3)).get(5, TimeUnit.SECONDS) }
            val first = assertNotNull(watch.read().channelRequest?.request?.channelDataRequest)
            watch.read()
            watch.expectSilence(300)
            assertFalse(third.isDone)
            watch.send(
                RootMessage(
                    channelRequest = Request(
                        request = ChannelRequest(
                            channelDataAckRequest = ChannelDataAckRequest(
                                header_ = ChannelDataHeader(channelId = ch.channelId, fromChannelOperator = false, requestId = first.header_!!.requestId),
                            ),
                        ),
                    ),
                ),
            )
            third.get(5, TimeUnit.SECONDS)
            assertEquals(byteArrayOf(3).toList(), watch.read().channelRequest!!.request!!.channelDataRequest!!.payload!!.toByteArray().toList())
            assertEquals(listOf(1L, 2L), ch.unackedRequestIds)
        }
        phone.close()
    }

    @Test
    fun `link loss closes open channels locally`() {
        val pair = ConnectedPair()
        val ch = pair.phone.openChannel("/x", "pkg", null)
        pair.watchListener.await("channelOpened")
        pair.watch.close()
        val closed = pair.phoneListener.await("channelClosed")
        assertSame(ch, closed.channel)
        assertNull(closed.value)
        assertEquals(false, closed.flag)
        assertFalse(ch.isOpen)
        assertTrue(ch.send(byteArrayOf(1)).isCompletedExceptionally)
        pair.close()
    }

    @Test
    fun `unknown channel and unexpected ack are reported, not fatal`() {
        ConnectedPair().use { pair ->
            pair.watch.send(
                RootMessage(
                    channelRequest = Request(
                        request = ChannelRequest(
                            channelDataRequest = ChannelDataRequest(header_ = ChannelDataHeader(channelId = 99L, fromChannelOperator = true, requestId = 0L)),
                        ),
                    ),
                ),
            )
            pair.watch.send(
                RootMessage(channelRequest = Request(request = ChannelRequest(channelControlRequest = ChannelControlRequest(type = 42, channelId = 1L)))),
            )
            val errors = pair.phoneListener.awaitCount(2) { it.type == "protocolError" }
            assertTrue(errors.all { (it.value as ProtocolError).kind == ProtocolError.Kind.CHANNEL })
            // Still works.
            pair.phone.openChannel("/ok", "pkg", null)
            pair.watchListener.await("channelOpened")
            assertTrue(pair.phone.isOpen)
        }
    }
}
