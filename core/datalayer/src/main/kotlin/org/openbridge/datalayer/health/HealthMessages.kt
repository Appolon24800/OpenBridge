// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.health

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The messages of Samsung Health's phone sync, as the watch's Samsung Health app writes them
 * (`WearableMessageData`, `MessageUtil`). Every message is one JSON object as UTF-8 text. The same
 * object travels in a `MessageClient` message, in the `data_payload_key` string of a `DataClient`
 * item, or in an asset, always on the paths of [SamsungHealth].
 *
 * Evidence and field meanings: docs/health/samsung-health-sync.md.
 */
public class HealthEnvelope internal constructor(
    /** Every field as the wire has it, unknown ones included. */
    public val fields: JsonObject,
    /** The body decompressed when it was compressed, as the wire has it otherwise. */
    public val body: String,
) {
    /** The kind of message, for example `REQUEST`, `RESPONSE`, `NOTIFY`, `ERROR`. */
    public val message: String? get() = fields.string("message")

    /** `wearable` or `shealth` on the watch's messages. */
    public val sender: String? get() = fields.string("sender")

    public val receiver: String? get() = fields.string("receiver")

    /** What the body is about, for example a health data type. */
    public val type: String? get() = fields.string("type")

    /** The number the answer repeats. -1 when the wire has none. */
    public val sequence: Int get() = fields.get("sequence_num")?.takeIf { it.isJsonPrimitive }?.asInt ?: -1

    public val sourceNode: String? get() = fields.string("source_node")

    /** The body parsed as JSON, or null when it is not JSON. */
    public val bodyJson: JsonElement? get() = runCatching { JsonParser.parseString(body) }.getOrNull()

    override fun toString(): String = fields.toString()

    public companion object {
        /** Parses the text of a message. Null when it is not a JSON object. */
        public fun decode(text: String): HealthEnvelope? {
            val element = runCatching { JsonParser.parseString(text) }.getOrNull() as? JsonObject ?: return null
            val wireBody = element.string("body") ?: ""
            return HealthEnvelope(element, HealthBodies.inflate(wireBody) ?: wireBody)
        }

        /** [decode] of the UTF-8 text of [bytes]. */
        public fun decode(bytes: ByteArray): HealthEnvelope? = decode(String(bytes, Charsets.UTF_8))
    }
}

/** The compression of a body: Base64 without line breaks over gzip, as the watch's `MessageUtil` writes it. */
public object HealthBodies {
    /** The gzip magic bytes, with which a compressed body starts once decoded from Base64. */
    private val GZIP_HEADER = byteArrayOf(0x1f, 0x8b.toByte())

    /** [text] when it is a plain body; null when it is not a compressed one. */
    public fun inflate(text: String): String? {
        if (text.isEmpty()) return null
        val compressed = runCatching { Base64.getMimeDecoder().decode(text) }.getOrNull() ?: return null
        if (compressed.size < GZIP_HEADER.size || !compressed.copyOfRange(0, GZIP_HEADER.size).contentEquals(GZIP_HEADER)) return null
        return runCatching {
            GZIPInputStream(ByteArrayInputStream(compressed)).use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()
    }

    /** Gzips [text] and encodes it the way the watch does. */
    public fun deflate(text: String): String {
        val out = ByteArrayOutputStream()
        try {
            GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        } catch (e: IOException) {
            throw IllegalStateException("gzip of ${text.length} characters failed", e)
        }
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    /** True when [text] looks like a compressed body: Base64 whose first bytes are the gzip header. */
    public fun isCompressed(text: String): Boolean = text.isNotEmpty() && inflate(text) != null
}

/** The field [name] of a JSON object as a string, or null when it is absent or not a string. */
internal fun JsonObject.string(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
