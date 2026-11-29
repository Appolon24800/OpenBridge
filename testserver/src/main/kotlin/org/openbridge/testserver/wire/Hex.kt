package org.openbridge.testserver.wire

object Hex {
    private val DIGITS = "0123456789abcdef".toCharArray()

    fun encode(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String {
        val out = CharArray(length * 2)
        for (i in 0 until length) {
            val b = bytes[offset + i].toInt() and 0xff
            out[i * 2] = DIGITS[b ushr 4]
            out[i * 2 + 1] = DIGITS[b and 0x0f]
        }
        return String(out)
    }

    /** Hex, cut to [maxBytes] (0 = no limit) with a "…(+N bytes)" suffix. */
    fun encodeCapped(bytes: ByteArray, maxBytes: Int): String =
        if (maxBytes <= 0 || bytes.size <= maxBytes) encode(bytes)
        else encode(bytes, 0, maxBytes) + "…(+${bytes.size - maxBytes} bytes)"

    /** Parses hex, ignoring whitespace. Throws [IllegalArgumentException] on odd length or bad digits. */
    fun decode(text: String): ByteArray {
        val clean = text.filterNot { it.isWhitespace() }
        require(clean.length % 2 == 0) { "odd number of hex digits (${clean.length})" }
        return ByteArray(clean.length / 2) { i ->
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex digit near position ${i * 2}" }
            ((hi shl 4) or lo).toByte()
        }
    }
}
