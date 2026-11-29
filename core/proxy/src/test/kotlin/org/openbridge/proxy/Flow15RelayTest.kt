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
