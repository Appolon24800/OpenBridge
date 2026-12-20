// SPDX-License-Identifier: Apache-2.0
package org.openbridge.proxy

import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress

/** The two directions used by the Flow15 wire protocol. */
public enum class Flow15Direction {
    WATCH_TO_PHONE,
    PHONE_TO_WATCH,
}

/** A decoded Flow15 message. Byte arrays use their wire representation. */
public sealed interface Flow15Message {
    public val opcode: Int
}

public data class TcpOpen(
    val streamId: Long,
    val dstIp: String,
    val dstPort: Int,
    val x: Int,
) : Flow15Message {
    override val opcode: Int = 0x01
}

public data class TcpClose(val streamId: Long) : Flow15Message {
    override val opcode: Int = 0x02
}

public data class TcpWrite(val streamId: Long, val payload: ByteArray) : Flow15Message {
    override val opcode: Int = 0x03
}

public data class UdpDatagram(val ip: String, val port: Int, val payload: ByteArray) : Flow15Message {
    override val opcode: Int = 0x04
}

public data class Ping(val nonce: Long) : Flow15Message {
    override val opcode: Int = 0x05
}

public data class Ack(val streamId: Long) : Flow15Message {
    override val opcode: Int = 0x06
}

public data class UdpDatagramFailure(val ip: String, val port: Int, val payload: ByteArray) : Flow15Message {
    override val opcode: Int = 0x07
}

public data class PullRequest(val id: Long, val nbytes: Long) : Flow15Message {
    override val opcode: Int = 0x08
}

public data class PullData(val id: Long, val data: ByteArray) : Flow15Message {
    override val opcode: Int = 0x09
}

public data class PackageName(val prefix: Int, val packageBytes: ByteArray) : Flow15Message {
    override val opcode: Int = 0x0A

    public val packageName: String?
        get() = packageBytes.toString(Charsets.UTF_8).takeIf {
            it.toByteArray(Charsets.UTF_8).contentEquals(packageBytes)
        }
}

public data class ActiveNetworkState(val networkType: Int, val isMetered: Int) : Flow15Message {
    override val opcode: Int = 0x0B
}

public data class PushRequest(val id: Long, val n: Long) : Flow15Message {
    override val opcode: Int = 0x0C
}

public data class PushData(val id: Long, val data: ByteArray) : Flow15Message {
    override val opcode: Int = 0x0D
}

public data class UdpV2Datagram(
    val srcIp: String,
    val srcPort: Int,
    val dstIp: String,
    val dstPort: Int,
    val x: Int,
    val payload: ByteArray,
) : Flow15Message {
    override val opcode: Int = 0x0E
}

public data class UdpV2Failure(
    val srcIp: String,
    val srcPort: Int,
    val dstIp: String,
    val dstPort: Int,
    val payload: ByteArray,
) : Flow15Message {
    override val opcode: Int = 0x0F
}

public data class HandshakeStart(val a: Long, val body: ByteArray) : Flow15Message {
    override val opcode: Int = 0x10
}

public data class HandshakeAck(val version: Long, val body: ByteArray) : Flow15Message {
    override val opcode: Int = 0x11
}

public data class HandshakeDone(val a: Long, val body: ByteArray) : Flow15Message {
    override val opcode: Int = 0x12
}

/** Result of decoding one complete frame, including the reference decoder's caveats. */
public data class Flow15Frame(
    val message: Flow15Message,
    val length: Int,
    val direction: Flow15Direction?,
    val unverified: Map<String, String>,
    val warnings: List<String>,
    val raw: ByteArray,
) {
    public val opcode: Int get() = message.opcode
    public val name: String get() = Flow15Codec.nameOf(opcode)
}

public open class Flow15ProtocolException(message: String) : IllegalArgumentException(message)

public class Flow15IncompleteException(
    message: String,
    public val needed: Int? = null,
) : Flow15ProtocolException(message)

public class Flow15UnknownOpcodeException(
    public val opcodeByte: Int,
    message: String = "unknown opcode 0x${opcodeByte.toString(16).padStart(2, '0')}",
) : Flow15ProtocolException(message)

public class Flow15TrailingBytesException(message: String) : Flow15ProtocolException(message)

/** A parser event. An error ends this parser because Flow15 has no resynchronisation marker. */
public sealed interface Flow15ParseEvent {
    public data class Message(val frame: Flow15Frame) : Flow15ParseEvent
    public data class Error(val error: Flow15ProtocolException) : Flow15ParseEvent
}

/**
 * Incremental decoder for one RFCOMM direction. It retains partial frames across [feed] calls.
 * After an error, the caller must close the link; [feed] returns no further messages.
 */
public class Flow15StreamDecoder(
    private val direction: Flow15Direction? = null,
    private val maxFrameSize: Int = Flow15Limits.MAX_FRAME_SIZE,
) {
    private var buffer = ByteArray(0)
    private var failed = false

    public val pendingBytes: Int get() = buffer.size

    public fun feed(chunk: ByteArray): List<Flow15ParseEvent> {
        if (failed) return emptyList()
        if (chunk.isNotEmpty()) {
            buffer += chunk
        }
        val events = mutableListOf<Flow15ParseEvent>()
        var offset = 0
        try {
            while (offset < buffer.size) {
                val length = Flow15Codec.messageLength(buffer, offset)
                    ?: break
                if (length > maxFrameSize) {
                    throw Flow15ProtocolException("frame length $length exceeds limit $maxFrameSize")
                }
                if (buffer.size - offset < length) break
                events += Flow15ParseEvent.Message(
                    Flow15Codec.decodeFrame(buffer.copyOfRange(offset, offset + length), direction),
                )
                offset += length
            }
            buffer = buffer.copyOfRange(offset, buffer.size)
        } catch (error: Flow15ProtocolException) {
            failed = true
            val consumed = buffer.copyOfRange(offset, buffer.size)
            buffer = consumed
            events += Flow15ParseEvent.Error(error)
        }
        return events
    }
}

/** Protocol limits used by the relay and parser. */
public object Flow15Limits {
    public const val MAX_FRAME_SIZE: Int = 65_567
    public const val MAX_SESSIONS: Int = 128
    public const val MAX_PULL_CHUNK: Int = 65_535
    /** A probe request larger than this is unreasonable for the stock proxy and wastes memory. */
    public const val MAX_PULL_BYTES: Int = 4 * 1024 * 1024
    /** Bounds queued writes for one TCP stream while its destination is slow. */
    public const val MAX_TCP_PENDING_BYTES: Int = 1 * 1024 * 1024
    /** Bounds encoded frames waiting for one Bluetooth writer. */
    public const val MAX_WRITER_QUEUE_BYTES: Int = 4 * 1024 * 1024
    public const val MAX_WRITER_QUEUE_FRAMES: Int = 256
    /** One session cannot hold more TCP and UDP flows than this combined limit. */
    public const val MAX_FLOWS_PER_SESSION: Int = 128
    /** The relay worker pool is shared by all sessions and never grows without bound. */
    public const val MAX_WORKER_THREADS: Int = 256
}

public object Flow15Codec {
    private data class Op(
        val code: Int,
        val name: String,
        val directions: Set<Flow15Direction>,
        val header: Int,
        val variable: Boolean,
        val caveats: Map<String, String> = emptyMap(),
    )

    private val both = setOf(Flow15Direction.WATCH_TO_PHONE, Flow15Direction.PHONE_TO_WATCH)
    private val ops = listOf(
        Op(0x01, "TCP_OPEN", setOf(Flow15Direction.WATCH_TO_PHONE), 13, false, mapOf("x" to "meaning UNKNOWN (dossier U4; app/uid tag?)")),
        Op(0x02, "TCP_CLOSE", both, 5, false),
        Op(0x03, "TCP_WRITE", both, 7, true),
        Op(0x04, "UDP_DATAGRAM", both, 9, true, mapOf("ip" to "whether ip/port is the destination (W->P) or the source (P->W) is not stated in dossier")),
        Op(0x05, "PING", both, 5, false),
        Op(0x06, "ACK", both, 5, false, mapOf("direction" to "watch-sent ACK is INFERRED; phone ACK after each TCP_WRITE is VERIFIED")),
        Op(0x07, "UDP_DATAGRAM_FAILURE", setOf(Flow15Direction.PHONE_TO_WATCH), 9, true, mapOf("ip" to "address role (src/dst) not stated in dossier")),
        Op(0x08, "PULL_REQUEST", setOf(Flow15Direction.WATCH_TO_PHONE), 9, false),
        Op(0x09, "PULL_DATA", setOf(Flow15Direction.PHONE_TO_WATCH), 7, true),
        Op(0x0A, "PACKAGE_NAME", setOf(Flow15Direction.WATCH_TO_PHONE), 5, true, mapOf(
            "prefix" to "first 2 bytes: meaning UNKNOWN (dossier U4)",
            "package" to "semantics INFERRED (traffic attribution); length rule VERIFIED",
        )),
        Op(0x0B, "ACTIVE_NETWORK_STATE", setOf(Flow15Direction.PHONE_TO_WATCH), 6, false),
        Op(0x0C, "PUSH_REQUEST", setOf(Flow15Direction.WATCH_TO_PHONE), 9, false, mapOf("n" to "semantics INFERRED (uplink bandwidth probe); parse VERIFIED")),
        Op(0x0D, "PUSH_DATA", setOf(Flow15Direction.WATCH_TO_PHONE), 7, true, mapOf("data" to "semantics INFERRED (uplink probe filler); parse VERIFIED")),
        Op(0x0E, "UDP_V2_DATAGRAM", both, 17, true, mapOf(
            "x" to "meaning UNKNOWN (dossier U4)",
            "layout" to "dossier gives 17+len for the phone-outbound form; W->P assumed identical",
        )),
        Op(0x0F, "UDP_V2_FAILURE", setOf(Flow15Direction.PHONE_TO_WATCH), 15, true),
        Op(0x10, "HANDSHAKE_START", setOf(Flow15Direction.WATCH_TO_PHONE), 7, true, mapOf(
            "a" to "meaning UNKNOWN (dossier U3)",
            "body" to "content UNKNOWN (dossier U3)",
        )),
        Op(0x11, "HANDSHAKE_ACK", setOf(Flow15Direction.PHONE_TO_WATCH), 7, true, mapOf(
            "version" to "'5 = protocol version' is INFERRED; bytes 00000005 0000 VERIFIED",
            "len" to "dossier gives fixed 7 bytes (u16 0); treated as a body length (unverified)",
        )),
        Op(0x12, "HANDSHAKE_DONE", setOf(Flow15Direction.WATCH_TO_PHONE), 7, true, mapOf(
            "a" to "meaning UNKNOWN (dossier U3)",
            "body" to "content UNKNOWN (dossier U3)",
        )),
    )
    private val byCode = ops.associateBy { it.code }
    private val byName = ops.associateBy { it.name }
    private val networkNames = mapOf(
        -1 to "DISCONNECTED", 0 to "CELLULAR", 1 to "WIFI", 2 to "BLUETOOTH",
        3 to "ETHERNET", 4 to "VPN", 5 to "WIFI_AWARE", 6 to "LOWPAN",
    )

    public fun nameOf(opcode: Int): String = byCode[opcode]?.name ?: "UNKNOWN"

    public fun messageLength(data: ByteArray, offset: Int = 0): Int? {
        if (offset >= data.size) return null
        val op = byCode[data[offset].toInt() and 0xff]
            ?: throw Flow15UnknownOpcodeException(data[offset].toInt() and 0xff)
        if (!op.variable) return op.header
        val lengthOffset = offset + op.header - 2
        if (lengthOffset + 2 > data.size) return null
        val payloadLength = ((data[lengthOffset].toInt() and 0xff) shl 8) or
            (data[lengthOffset + 1].toInt() and 0xff)
        return op.header + payloadLength
    }

    public fun decodeFrame(
        data: ByteArray,
        direction: Flow15Direction? = null,
        strict: Boolean = true,
    ): Flow15Frame {
        if (data.isEmpty()) throw Flow15IncompleteException("empty frame", 1)
        val op = byCode[data[0].toInt() and 0xff]
            ?: throw Flow15UnknownOpcodeException(data[0].toInt() and 0xff, "stock phone drops the link")
        val total = messageLength(data)
        if (total == null || data.size < total) {
            throw Flow15IncompleteException("${op.name}: truncated, have ${data.size} of ${total ?: op.header} bytes", total ?: op.header)
        }
        if (strict && data.size != total) {
            throw Flow15TrailingBytesException("${op.name}: ${data.size - total} trailing byte(s) after $total-byte message")
        }
        val c = Cursor(data, 1)
        val message = when (op.code) {
            0x01 -> TcpOpen(c.u32(), c.ip4(), c.u16(), c.u16())
            0x02 -> TcpClose(c.u32())
            0x03 -> TcpWrite(c.u32(), c.bytes(c.u16()))
            0x04 -> UdpDatagram(c.ip4(), c.u16(), c.bytes(c.u16()))
            0x05 -> Ping(c.u32())
            0x06 -> Ack(c.u32())
            0x07 -> UdpDatagramFailure(c.ip4(), c.u16(), c.bytes(c.u16()))
            0x08 -> PullRequest(c.u32(), c.u32())
            0x09 -> PullData(c.u32(), c.bytes(c.u16()))
            0x0A -> PackageName(c.u16(), c.bytes(c.u16()))
            0x0B -> ActiveNetworkState(c.i32(), c.u8())
            0x0C -> PushRequest(c.u32(), c.u32())
            0x0D -> PushData(c.u32(), c.bytes(c.u16()))
            0x0E -> UdpV2Datagram(c.ip4(), c.u16(), c.ip4(), c.u16(), c.u16(), c.bytes(c.u16()))
            0x0F -> UdpV2Failure(c.ip4(), c.u16(), c.ip4(), c.u16(), c.bytes(c.u16()))
            0x10 -> HandshakeStart(c.u32(), c.bytes(c.u16()))
            0x11 -> HandshakeAck(c.u32(), c.bytes(c.u16()))
            0x12 -> HandshakeDone(c.u32(), c.bytes(c.u16()))
            else -> error("unreachable")
        }
        check(c.position == total) { "${op.name}: internal length mismatch" }
        val caveats = op.caveats.toMutableMap()
        if (op.code == 0x06 && direction == Flow15Direction.PHONE_TO_WATCH) caveats.remove("direction")
        if (op.code == 0x0E && direction == Flow15Direction.PHONE_TO_WATCH) caveats.remove("layout")
        val warnings = mutableListOf<String>()
        if (direction != null && direction !in op.directions) {
            warnings += "${op.name} not documented for direction ${direction.label} (expected ${op.directions.joinToString("/") { it.label }})"
        }
        when (message) {
            is ActiveNetworkState -> {
                if (message.networkType !in networkNames) warnings += "network_type ${message.networkType} not in documented set"
                if (message.isMetered !in 0..1) warnings += "is_metered=${message.isMetered} is not a boolean"
            }
            is PullData -> if (message.data.any { it.toInt() != 0 }) warnings += "PULL_DATA payload is not all zeros (stock phone sends zeros)"
            is PackageName -> if (message.packageName == null) warnings += "package name is not valid UTF-8"
            is HandshakeAck -> {
                if (message.version != 5L) warnings += "version ${message.version} != 5 (stock phone sends 5)"
                if (message.body.isNotEmpty()) warnings += "HANDSHAKE_ACK with body length ${message.body.size} (stock phone sends 0)"
            }
            is TcpWrite -> if (message.payload.isEmpty()) warnings += "zero-length TCP_WRITE"
            else -> Unit
        }
        return Flow15Frame(message, total, direction, caveats, warnings, data.copyOfRange(0, total))
    }

    public fun encode(message: Flow15Message): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(message.opcode)
        fun u16(value: Int) {
            require(value in 0..0xffff) { "u16 out of range: $value" }
            out.write(value ushr 8); out.write(value)
        }
        fun u32(value: Long) {
            require(value in 0..0xffff_ffffL) { "u32 out of range: $value" }
            out.write((value ushr 24).toInt()); out.write((value ushr 16).toInt())
            out.write((value ushr 8).toInt()); out.write(value.toInt())
        }
        fun ip(value: String) {
            val address = InetAddress.getByName(value)
            require(address is Inet4Address) { "Flow15 supports IPv4 only: $value" }
            out.write(address.address)
        }
        fun payload(bytes: ByteArray): Unit {
            require(bytes.size <= 0xffff) { "payload is larger than u16: ${bytes.size}" }
            u16(bytes.size); out.write(bytes)
        }
        when (message) {
            is TcpOpen -> { u32(message.streamId); ip(message.dstIp); u16(message.dstPort); u16(message.x) }
            is TcpClose -> u32(message.streamId)
            is TcpWrite -> { u32(message.streamId); payload(message.payload) }
            is UdpDatagram -> { ip(message.ip); u16(message.port); payload(message.payload) }
            is Ping -> u32(message.nonce)
            is Ack -> u32(message.streamId)
            is UdpDatagramFailure -> { ip(message.ip); u16(message.port); payload(message.payload) }
            is PullRequest -> { u32(message.id); u32(message.nbytes) }
            is PullData -> { u32(message.id); payload(message.data) }
            is PackageName -> { u16(message.prefix); payload(message.packageBytes) }
            is ActiveNetworkState -> { writeI32(out, message.networkType); out.write(message.isMetered and 0xff) }
            is PushRequest -> { u32(message.id); u32(message.n) }
            is PushData -> { u32(message.id); payload(message.data) }
            is UdpV2Datagram -> {
                ip(message.srcIp); u16(message.srcPort); ip(message.dstIp); u16(message.dstPort); u16(message.x); payload(message.payload)
            }
            is UdpV2Failure -> {
                ip(message.srcIp); u16(message.srcPort); ip(message.dstIp); u16(message.dstPort); payload(message.payload)
            }
            is HandshakeStart -> { u32(message.a); payload(message.body) }
            is HandshakeAck -> { u32(message.version); payload(message.body) }
            is HandshakeDone -> { u32(message.a); payload(message.body) }
        }
        return out.toByteArray()
    }

    public fun handshakeAck(): ByteArray = encode(HandshakeAck(5, ByteArray(0)))
    public fun activeNetworkState(networkType: Int, isMetered: Boolean): ByteArray =
        encode(ActiveNetworkState(networkType, if (isMetered) 1 else 0))

    private fun writeI32(out: ByteArrayOutputStream, value: Int) {
        out.write(value ushr 24); out.write(value ushr 16); out.write(value ushr 8); out.write(value)
    }

    private class Cursor(private val data: ByteArray, var position: Int) {
        fun need(n: Int) {
            if (n < 0 || position + n > data.size) throw Flow15IncompleteException("truncated field", position + n)
        }
        fun u8(): Int { need(1); return data[position++].toInt() and 0xff }
        fun u16(): Int { need(2); return (u8() shl 8) or u8() }
        fun u32(): Long { need(4); return (u8().toLong() shl 24) or (u8().toLong() shl 16) or (u8().toLong() shl 8) or u8().toLong() }
        fun i32(): Int { need(4); return (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8() }
        fun bytes(n: Int): ByteArray { need(n); return data.copyOfRange(position, position + n).also { position += n } }
        fun ip4(): String = InetAddress.getByAddress(bytes(4)).hostAddress ?: error("IPv4 address has no host name")
    }

    private val Flow15Direction.label: String
        get() = if (this == Flow15Direction.WATCH_TO_PHONE) "W->P" else "P->W"
}
