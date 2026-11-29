/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

import okio.ByteString.Companion.encodeUtf8
import org.junit.jupiter.api.Test
import org.openbridge.transport.proto.AckAsset
import org.openbridge.transport.proto.AppKey
import org.openbridge.transport.proto.FetchAsset
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetAsset
import org.openbridge.transport.proto.SetDataItem
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MessagingTest {
    @Test
    fun `rpc is delivered with microG fields and answered with a heartbeat`() {
        ConnectedPair().use { pair ->
            val sent = pair.phone.sendRpc("/wearable/ping", byteArrayOf(1, 2, 3), "com.example", "sig")
            sent.written.get(5, TimeUnit.SECONDS)
            val request = pair.watchListener.await("rpc").value as Request
            assertEquals(sent.request, request)
            assertEquals("/wearable/ping", request.path)
            assertEquals(WATCH_ID, request.targetNodeId)
            assertEquals(PHONE_ID, request.sourceNodeId)
            assertEquals(1, request.requestId)
            assertEquals(0, request.unknown5)
            assertEquals(1, request.generation)
            assertEquals((1 + 527) * 31 + 1, sent.messageId)
            pair.phoneListener.await("heartbeat")

            pair.phone.sendRpc("/elsewhere", byteArrayOf(), "com.example", null, targetNodeId = "third-node")
            assertEquals("third-node", (pair.watchListener.await("unroutableRpc").value as Request).targetNodeId)
            assertEquals(1, pair.watchListener.of("rpc").size)
        }
    }

    @Test
    fun `a rpc sequence numbers every connection of one generation without a gap`() {
        // A stock peer drops an id below the one it waits for, so a new connection may not count from 1 again.
        val sequence = object : RpcSequence {
            override val generation = 7
            private val ids = java.util.concurrent.atomic.AtomicInteger(0)
            override fun nextRequestId(): Int = ids.incrementAndGet()
        }
        val config = phoneConfig { it.copy(rpcGeneration = 3, rpcSequence = sequence) }
        val first = ConnectedPair(config).use { pair ->
            listOf(pair.phone.sendRpc("/a", byteArrayOf(), "com.example", "sig"), pair.phone.sendRpc("/b", byteArrayOf(), "com.example", "sig"))
        }
        val second = ConnectedPair(config).use { pair -> pair.phone.sendRpc("/c", byteArrayOf(), "com.example", "sig") }

        val requests = first + second
        assertEquals(listOf(1, 2, 3), requests.map { it.request.requestId })
        assertEquals(List(3) { 7 }, requests.map { it.request.generation })
        assertEquals(listOf((7 + 527) * 31 + 1, (7 + 527) * 31 + 2, (7 + 527) * 31 + 3), requests.map { it.messageId })
    }

    @Test
    fun `data items and asset messages pass through`() {
        ConnectedPair().use { pair ->
            val item = SetDataItem(packageName = "com.example", uri = "wear://$PHONE_ID/x", data_ = "payload".encodeUtf8(), seqId = 12L)
            pair.phone.sendDataItem(item)
            assertEquals(item, pair.watchListener.await("dataItem").value)
            val fetch = FetchAsset(packageName = "com.example", assetName = "digest", permission = true)
            pair.watch.sendFetchAsset(fetch)
            assertEquals(fetch, pair.phoneListener.await("fetchAsset").value)
        }
    }

    @Test
    fun `asset transfer - announce, file pieces, digest check, ack`() {
        ConnectedPair().use { pair ->
            val data = Random(42).nextBytes(30_000)
            val transfer = pair.phone.sendAsset(data, listOf(AppKey(packageName = "com.example", signatureDigest = "sig")))
            transfer.written.get(5, TimeUnit.SECONDS)
            assertEquals(Digests.calculateDigest(data), transfer.digest)

            val announce = pair.watchListener.await("setAsset")
            assertEquals(true, announce.flag)
            assertEquals(transfer.digest, (announce.value as SetAsset).digest)
            @Suppress("UNCHECKED_CAST")
            val (digest, bytes) = pair.watchListener.await("asset").value as Pair<String, ByteArray>
            assertEquals(transfer.digest, digest)
            assertContentEquals(data, bytes)
            assertEquals(3, pair.watchListener.of("filePiece").size) // 12215-byte pieces, as upstream
            assertEquals(AckAsset(digest = transfer.digest), pair.phoneListener.await("ackAsset").value)

            val empty = pair.phone.sendAsset(ByteArray(0), emptyList())
            assertEquals(empty.digest, pair.watchListener.awaitCount(2) { it.type == "asset" }[1].let { (it.value as Pair<*, *>).first })
            assertTrue(pair.watchListener.protocolErrors().isEmpty())
        }
    }

    @Test
    fun `corrupt asset is reported and not acked`() {
        ConnectedPair().use { pair ->
            pair.phone.send(
                RootMessage(filePiece = org.openbridge.transport.proto.FilePiece(fileName = "f", finalPiece = true, piece = "abc".encodeUtf8(), digest = "wrong")),
            )
            assertEquals(ProtocolError.Kind.ASSET, (pair.watchListener.await("protocolError").value as ProtocolError).kind)
            pair.watch.sendHeartbeat()
            pair.phoneListener.await("heartbeat")
            assertTrue(pair.phoneListener.of("ackAsset").isEmpty())
        }
    }

    @Test
    fun `large messages are split into pieces and reassembled over the socket`() {
        ConnectedPair(phoneConfig = phoneConfig { it.copy(maxOutboundPieceSize = 100) }).use { pair ->
            val payload = Random(1).nextBytes(5000)
            pair.phone.sendRpc("/big", payload, "com.example", null)
            val request = pair.watchListener.await("rpc").value as Request
            assertContentEquals(payload, request.rawData!!.toByteArray())
            assertTrue(pair.watchListener.protocolErrors().isEmpty())
        }
    }

    @Test
    fun `concurrent writers never corrupt the stream`() {
        val threads = 8
        val perThread = 150
        ConnectedPair(phoneConfig = phoneConfig { it.copy(maxOutboundPieceSize = 64) }).use { pair ->
            val start = CountDownLatch(1)
            val workers = (0 until threads).map { t ->
                Thread {
                    start.await()
                    repeat(perThread) { i ->
                        val body = ByteBuffer.allocate(8 + i).putInt(t).putInt(i).array()
                        pair.phone.sendRpc("/t$t", body, "com.example", null)
                    }
                }.apply { start() }
            }
            start.countDown()
            workers.forEach { it.join(10_000) }
            val received = pair.watchListener.awaitCount(threads * perThread, timeoutMs = 20_000) { it.type == "rpc" }
                .map { it.value as Request }
            for (t in 0 until threads) {
                val mine = received.filter { it.path == "/t$t" }.map { ByteBuffer.wrap(it.rawData!!.toByteArray()) }
                assertEquals(perThread, mine.size)
                // Per-sender order is preserved.
                assertEquals((0 until perThread).toList(), mine.map { it.getInt(4) })
                assertTrue(mine.all { it.getInt(0) == t })
            }
            assertTrue(pair.watchListener.protocolErrors().isEmpty(), "${pair.watchListener.protocolErrors()}")
            assertTrue(pair.phoneListener.protocolErrors().isEmpty())
        }
    }

    @Test
    fun `idle heartbeat interval and peer timeout`() {
        ConnectedPair(phoneConfig = phoneConfig { it.copy(heartbeatIntervalMillis = 100) }).use { pair ->
            pair.watchListener.awaitCount(3, timeoutMs = 3000) { it.type == "heartbeat" }
        }

        val (a, b) = socketPair()
        val listener = RecordingListener()
        val phone = WearableConnection.overSocket(a, phoneConfig { it.copy(peerTimeoutMillis = 300) }, listener)
        RawPeer(b).use { silent ->
            phone.start()
            silent.read()
            assertIs<PeerTimeoutException>(listener.await("disconnected", timeoutMs = 3000).value)
            assertTrue(phone.awaitClosed(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `tcp server and connector with a thread-safe registry`() {
        val registry = ConnectionRegistry()
        val watchListener = RecordingListener()
        val phoneListener = RecordingListener()
        TcpConnectionServer({ socket -> WearableConnection.overSocket(socket, watchConfig(), watchListener) }).start().use { server ->
            val phone = TcpConnector.connect(server.localPort, { socket ->
                WearableConnection.overSocket(socket, phoneConfig(), registry.tracking(phoneListener))
            })
            phoneListener.await("handshake")
            watchListener.await("handshake")
            assertSame(phone, registry[WATCH_ID])
            assertEquals(setOf(WATCH_ID), registry.nodeIds)
            assertEquals(1, server.connections.size)

            server.close()
            phoneListener.await("disconnected")
            assertNull(registry[WATCH_ID])
            assertTrue(registry.nodeIds.isEmpty())
            assertTrue(phone.awaitClosed(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `registry only unregisters the connection it holds`() {
        val registry = ConnectionRegistry()
        ConnectedPair().use { first ->
            ConnectedPair().use { second ->
                registry.register(WATCH_ID, first.phone)
                assertSame(first.phone, registry.register(WATCH_ID, second.phone))
                assertTrue(!registry.unregister(WATCH_ID, first.phone))
                assertSame(second.phone, registry[WATCH_ID])
                second.phone.close()
                assertNull(registry[WATCH_ID]) // closed connections are never returned
            }
        }
        assertNotNull(registry) // registry stays usable
        registry.closeAll()
    }
}
