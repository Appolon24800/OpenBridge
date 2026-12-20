// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

import java.io.ByteArrayOutputStream

/**
 * Minimal protobuf writer for the media bridge messages (proto2: a field is written only when set).
 * Enough for the messages of `MediaMessages`: varints, strings, bytes, floats and nested messages.
 */
internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(number: Int, value: Long): ProtoWriter {
        tag(number, 0)
        varint(value)
        return this
    }

    fun bool(number: Int, value: Boolean): ProtoWriter = varint(number, if (value) 1L else 0L)

    fun string(number: Int, value: String): ProtoWriter = bytes(number, value.toByteArray(Charsets.UTF_8))

    fun bytes(number: Int, value: ByteArray): ProtoWriter {
        tag(number, 2)
        varint(value.size.toLong())
        out.write(value)
        return this
    }

    fun float(number: Int, value: Float): ProtoWriter {
        tag(number, 5)
        val bits = value.toRawBits()
        for (shift in intArrayOf(0, 8, 16, 24)) out.write((bits ushr shift) and 0xff)
        return this
    }

    fun message(number: Int, block: ProtoWriter.() -> Unit): ProtoWriter = bytes(number, ProtoWriter().apply(block).build())

    fun build(): ByteArray = out.toByteArray()

    private fun tag(number: Int, wireType: Int) = varint(((number.toLong()) shl 3) or wireType.toLong())

    private fun varint(value: Long) {
        var rest = value
        while (true) {
            if ((rest and 0x7fL.inv()) == 0L) {
                out.write(rest.toInt())
                return
            }
            out.write(((rest and 0x7f) or 0x80).toInt())
            rest = rest ushr 7
        }
    }
}

/** One field of a protobuf message on the wire. */
internal class ProtoField(val number: Int, val wireType: Int, val varint: Long = 0L, val bytes: ByteArray = ByteArray(0))

/**
 * Minimal protobuf reader: the top-level fields of a message, in wire order. Unknown wire types are
 * skipped. Throws [IllegalArgumentException] on truncated or malformed input.
 */
internal object ProtoReader {
    fun read(bytes: ByteArray): List<ProtoField> = read(bytes, 0, bytes.size)

    fun read(bytes: ByteArray, start: Int, end: Int): List<ProtoField> {
        val fields = ArrayList<ProtoField>()
        var pos = start
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (pos >= end) throw IllegalArgumentException("truncated varint")
                val b = bytes[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw IllegalArgumentException("varint too long")
            }
        }
        while (pos < end) {
            val tag = varint()
            val number = (tag ushr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> fields += ProtoField(number, 0, varint = varint())
                1 -> {
                    if (pos + 8 > end) throw IllegalArgumentException("truncated 64-bit field")
                    fields += ProtoField(number, 1, varint = 0L, bytes = bytes.copyOfRange(pos, pos + 8))
                    pos += 8
                }
                2 -> {
                    val length = varint()
                    if (length < 0 || pos + length > end) throw IllegalArgumentException("truncated length-delimited field")
                    val n = length.toInt()
                    fields += ProtoField(number, 2, bytes = bytes.copyOfRange(pos, pos + n))
                    pos += n
                }
                5 -> {
                    if (pos + 4 > end) throw IllegalArgumentException("truncated 32-bit field")
                    fields += ProtoField(number, 5, bytes = bytes.copyOfRange(pos, pos + 4))
                    pos += 4
                }
                else -> throw IllegalArgumentException("wire type ${(tag and 7)} is not supported")
            }
        }
        return fields
    }
}

/** A Duration or Timestamp of the protocol: seconds (field 1) and nanos (field 2). */
internal data class SecondsNanos(val seconds: Long, val nanos: Int = 0) {
    fun encode(writer: ProtoWriter) {
        writer.varint(1, seconds)
        writer.varint(2, nanos.toLong())
    }

    fun toMillis(): Long {
        val base = try {
            Math.multiplyExact(seconds, 1_000L)
        } catch (_: ArithmeticException) {
            return if (seconds >= 0) Long.MAX_VALUE else Long.MIN_VALUE
        }
        val millis = nanos / 1_000_000L
        return try {
            Math.addExact(base, millis)
        } catch (_: ArithmeticException) {
            if (base >= 0) Long.MAX_VALUE else Long.MIN_VALUE
        }
    }

    companion object {
        fun decode(bytes: ByteArray): SecondsNanos {
            var seconds = 0L
            var nanos = 0
            for (field in ProtoReader.read(bytes)) {
                when (field.number) {
                    1 -> seconds = field.varint
                    2 -> nanos = field.varint.toInt()
                }
            }
            return SecondsNanos(seconds, nanos)
        }

        /** Milliseconds as a Duration. */
        fun ofMillis(millis: Long): SecondsNanos =
            SecondsNanos(Math.floorDiv(millis, 1000L), (Math.floorMod(millis, 1000L) * 1_000_000L).toInt())
    }
}
