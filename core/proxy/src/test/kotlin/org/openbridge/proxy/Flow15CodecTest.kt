package org.openbridge.proxy

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class Flow15CodecTest {
    private val vectors = listOf(
        TcpOpen(7, "93.184.216.34", 443, 0x42),
        TcpClose(7),
        TcpWrite(7, "hello".toByteArray()),
        UdpDatagram("8.8.8.8", 53, byteArrayOf(0xab.toByte(), 0xcd.toByte(), 0xef.toByte())),
        Ping(0xdeadbeef),
        Ack(7),
        UdpDatagramFailure("8.8.8.8", 53, byteArrayOf(0)),
        PullRequest(1, 0x100000),
        PullData(1, ByteArray(4)),
        PackageName(0x1234, "com.example".toByteArray()),
        ActiveNetworkState(1, 0),
        PushRequest(2, 0x2000),
        PushData(2, byteArrayOf(0xaa.toByte(), 0xaa.toByte())),
        UdpV2Datagram("192.168.1.2", 50001, "1.1.1.1", 53, 9, byteArrayOf(0xbe.toByte(), 0xef.toByte())),
        UdpV2Failure("192.168.1.2", 50001, "1.1.1.1", 53, byteArrayOf(0xbe.toByte(), 0xef.toByte())),
        HandshakeStart(1, byteArrayOf(1, 2, 3)),
        HandshakeAck(5, ByteArray(0)),
        HandshakeDone(2, byteArrayOf(0xff.toByte())),
    )

    @Test
    fun everyDocumentedOpcodeRoundTripsAndMatchesPythonReference() {
        val encoded = vectors.map(Flow15Codec::encode)
        val decoded = Flow15StreamDecoder().feed(encoded.reduce { a, b -> a + b })
            .map { (it as Flow15ParseEvent.Message).frame }
        assertEquals(vectors.size, decoded.size)
        vectors.zip(decoded).forEach { (expected, actual) ->
            assertEquals(expected.opcode, actual.opcode)
            assertArrayEquals(Flow15Codec.encode(expected), actual.raw)
        }

        val root = findWorkspaceRoot()
        val input = Files.createTempFile("flow15", ".bin").toFile()
        input.writeBytes(encoded.reduce { a, b -> a + b })
        try {
            val process = ProcessBuilder(
                "python3", File(root, "tools/flow15_decode.py").path, "--binary", "--json", input.path,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readLines()
            assertEquals(0, process.waitFor(), output.joinToString("\n"))
            assertEquals(vectors.size, output.size)
            output.zip(decoded).forEach { (line, frame) ->
                assertTrue(line.contains("\"name\": \"${frame.name}\""), line)
                assertTrue(line.contains("\"raw\": \"${frame.raw.hex()}\""), line)
            }
        } finally {
            input.delete()
        }
    }

    @Test
    fun unverifiedCaveatsMatchReferenceRules() {
        val tcp = Flow15Codec.decodeFrame(Flow15Codec.encode(TcpOpen(1, "1.2.3.4", 80, 0)))
        assertTrue("x" in tcp.unverified)
        val ack = Flow15Codec.decodeFrame(Flow15Codec.encode(Ack(1)), Flow15Direction.PHONE_TO_WATCH)
        assertTrue("direction" !in ack.unverified)
        val ackWatch = Flow15Codec.decodeFrame(Flow15Codec.encode(Ack(1)), Flow15Direction.WATCH_TO_PHONE)
        assertTrue("direction" in ackWatch.unverified)
    }

    @Test
    fun malformedFramesReportWithoutResynchronising() {
        val parser = Flow15StreamDecoder()
        val events = parser.feed(byteArrayOf(0x7f, 0, 0))
        assertEquals(1, events.size)
        assertTrue(events.single() is Flow15ParseEvent.Error)
        assertTrue(parser.feed(Flow15Codec.encode(Ping(1))).isEmpty())
        assertEquals(5, Flow15Codec.messageLength(byteArrayOf(5)))
    }

    private fun findWorkspaceRoot(): File {
        var directory = File(".").absoluteFile
        while (directory.parentFile != null) {
            if (File(directory, "tools/flow15_decode.py").isFile) return directory
            directory = directory.parentFile!!
        }
        error("tools/flow15_decode.py not found from ${File(".").absolutePath}")
    }
}

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
