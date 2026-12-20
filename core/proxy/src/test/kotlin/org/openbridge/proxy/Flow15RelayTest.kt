package org.openbridge.proxy

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.openbridge.transport.bt.RfcommSocketAdapter
import org.openbridge.transport.bt.RfcommStreams
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Flow15RelayTest {
    private val resources = mutableListOf<AutoCloseable>()

    @AfterEach
    fun cleanup() {
        resources.asReversed().forEach { runCatching { it.close() } }
    }

    @Test
    fun tcpEchoRoundTripAndClose() {
        val echo = ServerSocket(0)
        resources += AutoCloseable { echo.close() }
        val accepted = Executors.newSingleThreadExecutor()
        accepted.submit {
            echo.accept().use { socket ->
                val bytes = socket.getInputStream().readNBytes(5)
                socket.getOutputStream().write(bytes)
                socket.getOutputStream().flush()
            }
        }
        val relay = newRelay()
        Socket("127.0.0.1", relayPort(relay)).use { watch ->
            val input = watch.getInputStream()
            val output = watch.getOutputStream()
            send(output, HandshakeStart(1, byteArrayOf()))
            val ack = message(readFrame(input, Flow15Direction.PHONE_TO_WATCH)) as HandshakeAck
            assertEquals(5, ack.version)
            assertArrayEquals(ByteArray(0), ack.body)
            send(output, HandshakeDone(0, byteArrayOf()))
            assertEquals(ActiveNetworkState(1, 0), message(readFrame(input, Flow15Direction.PHONE_TO_WATCH)))
            send(output, TcpOpen(7, "127.0.0.1", echo.localPort, 0))
            send(output, TcpWrite(7, "hello".toByteArray()))
            assertEquals(Ack(7), message(readFrame(input, Flow15Direction.PHONE_TO_WATCH)))
            val echoed = message(readFrame(input, Flow15Direction.PHONE_TO_WATCH)) as TcpWrite
            assertEquals(7, echoed.streamId)
            assertArrayEquals("hello".toByteArray(), echoed.payload)
            send(output, TcpClose(7))
        }
        accepted.shutdownNow()
        assertTrue(accepted.awaitTermination(2, TimeUnit.SECONDS))
    }

    @Test
    fun anIdleSessionStaysOpenWithTheDefaultConfig() {
        // The watch sends nothing while idle; the stock setup keeps its proxy session for as long as the link
        // is up (the two-minute close of 2026-11-29 took the watch's proxy network down, see
        // status/2026-11-29-proxy-recycle.md).
        Flow15Relay(networkState = { ActiveNetworkState(0, 1) }).use { relay ->
            ServerSocket(0).use { server ->
                Socket("127.0.0.1", server.localPort).use { watch ->
                    watch.soTimeout = 3_000
                    val socket = server.accept()
                    val rfcomm = RfcommSocketAdapter(object : RfcommStreams {
                        override val remoteAddress = "00:00:00:00:00:01"
                        override val serviceUuid = null
                        override val isConnected get() = socket.isConnected && !socket.isClosed
                        override val inputStream = socket.getInputStream()
                        override val outputStream = socket.getOutputStream()
                        override fun close() = socket.close()
                    })
                    assertTrue(relay.accept(rfcomm, legacyFlow = true))
                    val input = watch.getInputStream()
                    assertArrayEquals(byteArrayOf(0x0b, 0, 0, 0, 0, 1), input.readNBytes(6))

                    // Longer than the checker's one-second interval: silence alone must not close the session.
                    Thread.sleep(1_300)
                    send(watch.getOutputStream(), Ping(7))
                    assertEquals(Ping(7), message(readFrame(input, Flow15Direction.PHONE_TO_WATCH)))

                    // The end of the socket ends the session.
                    socket.close()
                    assertEquals(-1, input.read())
                }
            }
        }
    }

    @Test
    fun legacyFlowOverRfcommSendsNetworkStateAndClosesWhenIdle() {
        Flow15Relay(
            config = Flow15RelayConfig(idleTimeoutMillis = 500),
            networkState = { ActiveNetworkState(0, 1) },
        ).use { relay ->
            ServerSocket(0).use { server ->
                Socket("127.0.0.1", server.localPort).use { watch ->
                    watch.soTimeout = 3_000
                    val socket = server.accept()
                    val rfcomm = RfcommSocketAdapter(object : RfcommStreams {
                        override val remoteAddress = "00:00:00:00:00:01"
                        override val serviceUuid = null
                        override val isConnected get() = socket.isConnected && !socket.isClosed
                        override val inputStream = socket.getInputStream()
                        override val outputStream = socket.getOutputStream()
                        override fun close() = socket.close()
                    })
                    assertTrue(relay.accept(rfcomm, legacyFlow = true))
                    val input = watch.getInputStream()
                    assertArrayEquals(byteArrayOf(0x0b, 0, 0, 0, 0, 1), input.readNBytes(6))

                    send(watch.getOutputStream(), Ping(99))
                    assertEquals(Ping(99), message(readFrame(input, Flow15Direction.PHONE_TO_WATCH)))
                    assertEquals(-1, input.read())
                }
            }
        }
    }

    @Test
    fun udpRoundTrip() {
        val udp = DatagramSocket(0)
        resources += AutoCloseable { udp.close() }
        val server = Executors.newSingleThreadExecutor()
        server.submit {
            val request = DatagramPacket(ByteArray(32), 32)
            udp.receive(request)
            udp.send(DatagramPacket("pong".toByteArray(), 4, request.address, request.port))
        }
        val relay = newRelay()
        Socket("127.0.0.1", relayPort(relay)).use { watch ->
            val input = watch.getInputStream()
            val output = watch.getOutputStream()
            send(output, UdpDatagram("127.0.0.1", udp.localPort, "ping".toByteArray()))
            val response = message(readFrame(input, Flow15Direction.PHONE_TO_WATCH)) as UdpDatagram
            assertEquals(4, response.payload.size)
            assertArrayEquals("pong".toByteArray(), response.payload)
        }
        server.shutdownNow()
        assertTrue(server.awaitTermination(2, TimeUnit.SECONDS))
    }

    @Test
    fun malformedPeerDoesNotStopRelay() {
        val relay = newRelay()
        Socket("127.0.0.1", relayPort(relay)).use { bad ->
            bad.getOutputStream().write(byteArrayOf(0x7f))
            bad.getOutputStream().flush()
        }
        Socket("127.0.0.1", relayPort(relay)).use { watch ->
            send(watch.getOutputStream(), Ping(99))
            assertEquals(Ping(99), message(readFrame(watch.getInputStream(), Flow15Direction.PHONE_TO_WATCH)))
        }
    }

    @Test
    fun concurrentSessionsCanPing() {
        val relay = newRelay()
        val pool = Executors.newFixedThreadPool(6)
        repeat(6) { nonce ->
            pool.submit {
                Socket("127.0.0.1", relayPort(relay)).use { watch ->
                    send(watch.getOutputStream(), Ping(nonce.toLong()))
                    assertEquals(Ping(nonce.toLong()), message(readFrame(watch.getInputStream(), Flow15Direction.PHONE_TO_WATCH)))
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test
    fun manyDnsQueriesAndOpenStreamsDoNotStallTheSession() {
        // The watch resolves names itself and sends each query from its own source port, and its apps keep
        // connections open. Each of them holds a receiving thread on the phone. With a fixed pool of eight
        // workers, the ninth stopped the relay from reading any reply (no internet until the link dropped).
        val dns = DatagramSocket(0)
        resources += AutoCloseable { dns.close() }
        val dnsServer = Executors.newSingleThreadExecutor()
        resources += AutoCloseable { dnsServer.shutdownNow() }
        dnsServer.submit {
            val buffer = ByteArray(512)
            while (!dns.isClosed) {
                val request = DatagramPacket(buffer, buffer.size)
                dns.receive(request)
                dns.send(DatagramPacket(request.data.copyOf(request.length), request.length, request.address, request.port))
            }
        }
        val echo = ServerSocket(0)
        resources += AutoCloseable { echo.close() }
        val echoServer = Executors.newCachedThreadPool()
        resources += AutoCloseable { echoServer.shutdownNow() }
        echoServer.submit {
            while (!echo.isClosed) {
                val socket = echo.accept()
                resources += AutoCloseable { socket.close() }
                echoServer.submit {
                    val buffer = ByteArray(64)
                    while (true) {
                        val n = socket.getInputStream().read(buffer)
                        if (n < 0) break
                        socket.getOutputStream().write(buffer, 0, n)
                        socket.getOutputStream().flush()
                    }
                }
            }
        }
        val relay = newRelay()
        Socket("127.0.0.1", relayPort(relay)).use { watch ->
            watch.soTimeout = 3_000
            val frames = FrameReader(watch.getInputStream())
            val output = watch.getOutputStream()
            // Long-lived connections, as the watch's push channel and its apps keep.
            for (stream in 1L..10L) {
                send(output, TcpOpen(stream, "127.0.0.1", echo.localPort, 0))
                send(output, TcpWrite(stream, byteArrayOf(stream.toByte())))
                val (ack, echoed) = frames.ackAndWrite()
                assertEquals(Ack(stream), ack)
                assertEquals(stream, echoed.streamId)
            }
            for (port in 40_000 until 40_020) {
                val query = "q$port".toByteArray()
                send(output, UdpV2Datagram("10.0.0.2", port, "127.0.0.1", dns.localPort, 0, query))
                val reply = frames.next() as UdpV2Datagram
                assertEquals(port, reply.srcPort)
                assertArrayEquals(query, reply.payload)
            }
        }
    }

    @Test
    fun aSlowConnectDoesNotHoldBackOtherStreams() {
        // A TCP open to an address that does not answer must not stop the session from reading the watch.
        val echo = ServerSocket(0)
        resources += AutoCloseable { echo.close() }
        val echoServer = Executors.newSingleThreadExecutor()
        resources += AutoCloseable { echoServer.shutdownNow() }
        echoServer.submit {
            echo.accept().use { socket ->
                val bytes = socket.getInputStream().readNBytes(2)
                socket.getOutputStream().write(bytes)
                socket.getOutputStream().flush()
                socket.getInputStream().read()
            }
        }
        val unblock = java.util.concurrent.CountDownLatch(1)
        resources += AutoCloseable { unblock.countDown() }
        val factory = object : Flow15SocketFactory {
            override fun openTcp(ip: String, port: Int): Socket {
                if (port == 9) {
                    unblock.await(10, TimeUnit.SECONDS)
                    throw IOException("connect timed out")
                }
                return DefaultFlow15SocketFactory.openTcp(ip, port)
            }

            override fun openUdp(): DatagramSocket = DefaultFlow15SocketFactory.openUdp()
        }
        val server = ServerSocket(0)
        resources += AutoCloseable { server.close() }
        val relay = Flow15Relay(serverSocketFactory = Flow15ServerSocketFactory { server }, socketFactory = factory)
        resources += AutoCloseable { relay.close() }
        relay.start()
        Socket("127.0.0.1", server.localPort).use { watch ->
            watch.soTimeout = 3_000
            val frames = FrameReader(watch.getInputStream())
            val output = watch.getOutputStream()
            send(output, TcpOpen(1, "192.0.2.1", 9, 0))
            send(output, TcpOpen(2, "127.0.0.1", echo.localPort, 0))
            send(output, TcpWrite(2, "hi".toByteArray()))
            val (ack, echoed) = frames.ackAndWrite()
            assertEquals(Ack(2), ack)
            assertEquals(2, echoed.streamId)
            assertArrayEquals("hi".toByteArray(), echoed.payload)
            unblock.countDown()
            assertEquals(TcpClose(1), frames.next())
        }
    }

    @Test
    fun aRefusedOpenIsClosedOnTheWatch() {
        val server = ServerSocket(0)
        resources += AutoCloseable { server.close() }
        val relay = Flow15Relay(
            serverSocketFactory = Flow15ServerSocketFactory { server },
            config = Flow15RelayConfig(maxSessions = 1),
        )
        resources += AutoCloseable { relay.close() }
        relay.start()
        val echo = ServerSocket(0)
        resources += AutoCloseable { echo.close() }
        Socket("127.0.0.1", server.localPort).use { watch ->
            watch.soTimeout = 3_000
            val frames = FrameReader(watch.getInputStream())
            send(watch.getOutputStream(), TcpOpen(1, "127.0.0.1", echo.localPort, 0))
            send(watch.getOutputStream(), TcpOpen(2, "127.0.0.1", echo.localPort, 0))
            assertEquals(TcpClose(2), frames.next())
        }
    }

    @Test
    fun aChangeOfThePhoneNetworkReachesTheWatch() {
        val network = java.util.concurrent.atomic.AtomicReference(ActiveNetworkState(-1, 0))
        val server = ServerSocket(0)
        resources += AutoCloseable { server.close() }
        val relay = Flow15Relay(serverSocketFactory = Flow15ServerSocketFactory { server }, networkState = { network.get() })
        resources += AutoCloseable { relay.close() }
        relay.start()
        Socket("127.0.0.1", server.localPort).use { watch ->
            watch.soTimeout = 3_000
            val frames = FrameReader(watch.getInputStream())
            val output = watch.getOutputStream()
            send(output, HandshakeStart(1, byteArrayOf()))
            assertTrue(frames.next() is HandshakeAck)
            send(output, HandshakeDone(0, byteArrayOf()))
            assertEquals(ActiveNetworkState(-1, 0), frames.next())

            relay.networkChanged()
            network.set(ActiveNetworkState(1, 0))
            relay.networkChanged()
            relay.networkChanged()
            send(output, Ping(3))
            // The unchanged state is not sent, and the new one is sent once.
            val next = listOf(frames.next(), frames.next())
            assertEquals(listOf(ActiveNetworkState(1, 0), Ping(3)).toSet(), next.toSet())
        }
    }

    @Test
    fun aWatchThatReadsSlowlyKeepsItsSessionThroughALargeDownload() {
        // Far more frames than the writer queue holds: the server's reads must wait for the Bluetooth
        // side, not close the session (a large download on 2026-12-20's first queue did exactly that).
        val total = 8 * 1024 * 1024
        val origin = ServerSocket(0)
        resources += AutoCloseable { origin.close() }
        val serving = Executors.newSingleThreadExecutor()
        serving.submit {
            origin.accept().use { socket ->
                val chunk = ByteArray(64 * 1024) { 1 }
                repeat(total / chunk.size) { socket.getOutputStream().write(chunk) }
                socket.getOutputStream().flush()
            }
        }
        val relay = newRelay()
        Socket("127.0.0.1", relayPort(relay)).use { watch ->
            watch.soTimeout = 10_000
            val output = watch.getOutputStream()
            send(output, TcpOpen(3, "127.0.0.1", origin.localPort, 0))
            Thread.sleep(1_000) // The relay fills its queue while nothing is read.
            val frames = FrameReader(watch.getInputStream())
            var received = 0
            while (received < total) {
                val next = frames.next()
                if (next is TcpWrite) received += next.payload.size
            }
            assertEquals(total, received)
            send(output, Ping(11))
            while (true) {
                val next = frames.next()
                if (next == Ping(11)) break
            }
        }
        serving.shutdownNow()
    }

    @Test
    fun aPullRequestIsAnsweredUpToTheLimitOnly() {
        val relay = newRelay()
        Socket("127.0.0.1", relayPort(relay)).use { watch ->
            watch.soTimeout = 10_000
            val output = watch.getOutputStream()
            send(output, PullRequest(4, 100L * 1024 * 1024))
            send(output, Ping(12))
            val frames = FrameReader(watch.getInputStream())
            var pulled = 0L
            while (true) {
                when (val next = frames.next()) {
                    is PullData -> pulled += next.data.size
                    Ping(12) -> break
                    else -> Unit
                }
            }
            assertEquals(Flow15Limits.MAX_PULL_BYTES.toLong(), pulled)
        }
    }

    /** Reads frames one at a time from one decoder, so that frames that arrive together are all kept. */
    private class FrameReader(private val input: java.io.InputStream) {
        private val decoder = Flow15StreamDecoder(Flow15Direction.PHONE_TO_WATCH)
        private val pending = ArrayDeque<Flow15Message>()

        fun next(): Flow15Message {
            val bytes = ByteArray(16 * 1024)
            while (pending.isEmpty()) {
                val count = input.read(bytes)
                if (count < 0) throw IOException("peer closed before frame")
                decoder.feed(bytes.copyOf(count)).forEach {
                    when (it) {
                        is Flow15ParseEvent.Error -> throw it.error
                        is Flow15ParseEvent.Message -> pending += it.frame.message
                    }
                }
            }
            return pending.removeFirst()
        }

        /** The phone's ack of a write and the echo of it, which can arrive in either order. */
        fun ackAndWrite(): Pair<Ack, TcpWrite> {
            val two = listOf(next(), next())
            return two.filterIsInstance<Ack>().single() to two.filterIsInstance<TcpWrite>().single()
        }
    }

    private fun newRelay(): Flow15Relay {
        val server = ServerSocket(0)
        resources += AutoCloseable { server.close() }
        val relay = Flow15Relay(
            serverSocketFactory = Flow15ServerSocketFactory { server },
            config = Flow15RelayConfig(idleTimeoutMillis = 5_000),
        )
        resources += AutoCloseable { relay.close() }
        relay.start()
        return relay
    }

    private fun relayPort(relay: Flow15Relay): Int {
        val field = Flow15Relay::class.java.getDeclaredField("server")
        field.isAccessible = true
        return (field.get(relay) as ServerSocket).localPort
    }

    private fun send(output: java.io.OutputStream, message: Flow15Message) {
        output.write(Flow15Codec.encode(message))
        output.flush()
    }

    private fun readFrame(input: java.io.InputStream, direction: Flow15Direction): Flow15Frame {
        val parser = Flow15StreamDecoder(direction)
        val bytes = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(bytes)
            if (count < 0) throw IOException("peer closed before frame")
            val events = parser.feed(bytes.copyOf(count))
            events.forEach {
                if (it is Flow15ParseEvent.Error) throw it.error
                if (it is Flow15ParseEvent.Message) return it.frame
            }
        }
    }

    private fun message(frame: Flow15Frame): Flow15Message = frame.message
}
