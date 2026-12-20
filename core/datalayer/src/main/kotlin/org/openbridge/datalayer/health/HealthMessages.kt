// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.health

import com.google.gson.JsonArray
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
 * The messages of Samsung Health's data sync, as the watch's Samsung Health app writes them
 * (`WearableMessageData` = `gmf`, `MessageUtil` = `nwf`). Every message is one JSON object as UTF-8
 * text. The same object travels in a `MessageClient` message, in the `data_payload_key` string of a
 * `DataClient` item, or in a channel, always on the paths of [SamsungHealth].
 *
 * Evidence and field meanings: docs/health/samsung-health-sync.md.
 */
public class HealthEnvelope internal constructor(
    /** Every field as the wire has it, unknown ones included. */
    public val fields: JsonObject,
    /** The body decompressed when it was compressed, as the wire has it otherwise. */
    public val body: String,
) {
    /** The kind of message: `REQUEST`, `RESPONSE`, or `ERROR`. */
    public val message: String? get() = fields.string("message")

    /** The tracker address of the sender. */
    public val sender: String? get() = fields.string("sender")

    /** The tracker address of the receiver: the watch dispatches by it. */
    public val receiver: String? get() = fields.string("receiver")

    /** What the body is about, `DATA` for the data sync. */
    public val type: String? get() = fields.string("type")

    /** The number the answer repeats. -1 when the wire has none. */
    public val sequence: Int get() = fields.number("sequence_num")?.toInt() ?: -1

    public val sourceNode: String? get() = fields.string("source_node")

    public val destinationNode: String? get() = fields.string("destination_node")

    /** True when the body was gzip over Base64 on the wire. */
    public val bodyWasCompressed: Boolean get() = HealthBodies.isCompressed(fields.string("body") ?: "")

    /** The body parsed as JSON, or null when it is not JSON. */
    public val bodyJson: JsonElement? get() = runCatching { JsonParser.parseString(body) }.getOrNull()

    /** The text as it goes on the wire: [fields] with the body compressed. */
    public fun text(): String = JsonObject().also { copy -> fields.entrySet().forEach { copy.add(it.key, it.value) } }
        .apply { addProperty("body", HealthBodies.deflate(body)) }
        .toString()

    override fun toString(): String = fields.toString()

    public companion object {
        /** The envelope version of the watch's app 7.1.4.001 (`gmf.java:21`). */
        public const val VERSION: Double = 5.03

        /** `type` of every message of the data sync (`y38.java:1638`). */
        public const val TYPE_DATA: String = "DATA"

        /** Parses the text of a message. Null when it is not a JSON object. */
        public fun decode(text: String): HealthEnvelope? {
            val element = runCatching { JsonParser.parseString(text) }.getOrNull() as? JsonObject ?: return null
            val wireBody = element.string("body") ?: ""
            val inflated = HealthBodies.inflate(wireBody)
            if (inflated == null && HealthBodies.isGzipEncoded(wireBody)) return null
            return HealthEnvelope(element, inflated ?: wireBody)
        }

        /** [decode] of the UTF-8 text of [bytes]. */
        public fun decode(bytes: ByteArray): HealthEnvelope? = decode(String(bytes, Charsets.UTF_8))

        /**
         * A message of this phone, with the fields in the order the watch's `gmf` writes its own.
         * [sequence] is -1 for none.
         */
        public fun build(
            message: String,
            sender: String,
            receiver: String,
            sequence: Int,
            sourceNode: String,
            destinationNode: String,
            body: String,
            type: String = TYPE_DATA,
        ): HealthEnvelope {
            val fields = JsonObject()
            fields.addProperty("message", message)
            fields.addProperty("sender", sender)
            fields.addProperty("receiver", receiver)
            fields.addProperty("version", VERSION as Number)
            fields.addProperty("sequence_num", sequence)
            fields.addProperty("type", type)
            fields.addProperty("source_node", sourceNode)
            fields.addProperty("destination_node", destinationNode)
            fields.addProperty("body", "")
            return HealthEnvelope(fields, body)
        }
    }
}

/**
 * The bodies of the data sync, and their compression.
 *
 * A body is a JSON array whose elements each hold one thing under one key: `message_info` (an array
 * with one object, whose first key is `action`), `device_info` (an array with one object), and one
 * array of row objects per data type under the data type's name (`j49.java:1375-1385`). A row is left
 * to the app: it holds the columns of one of the watch's tables.
 */
public object HealthBodies {
    /** The protocol version of the watch's app 7.1.4.001 (`ry6.java:483`). */
    public const val PROTOCOL_VERSION: Double = 4.51

    /** The gzip magic bytes, with which a compressed body starts once decoded from Base64. */
    private val GZIP_HEADER = byteArrayOf(0x1f, 0x8b.toByte())

    /** [text] when it is a compressed body, inflated; null when it is not a compressed one. */
    public fun inflate(text: String): String? {
        if (text.isEmpty()) return null
        // Reject obviously oversized Base64 before decoding, then bound the decoded gzip and JSON.
        if (text.length > MAX_COMPRESSED_BYTES * 2) return null
        val compressed = runCatching { Base64.getMimeDecoder().decode(text) }.getOrNull() ?: return null
        if (compressed.size > MAX_COMPRESSED_BYTES) return null
        if (compressed.size < GZIP_HEADER.size || !compressed.copyOfRange(0, GZIP_HEADER.size).contentEquals(GZIP_HEADER)) return null
        return runCatching {
            GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
                val inflated = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_INFLATED_BYTES) return@runCatching null
                    inflated.write(buffer, 0, count)
                }
                inflated.toByteArray().toString(Charsets.UTF_8)
            }
        }.getOrNull()
    }

    /** Gzips [text] and encodes it the way the watch does: Base64 without line breaks. */
    public fun deflate(text: String): String {
        val out = ByteArrayOutputStream()
        try {
            GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        } catch (e: IOException) {
            throw IllegalStateException("gzip of ${text.length} characters failed", e)
        }
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    /** True when [text] is a compressed body. */
    public fun isCompressed(text: String): Boolean = text.isNotEmpty() && inflate(text) != null

    /** True when Base64 decodes to a gzip stream, even when the stream exceeds a safety limit. */
    public fun isGzipEncoded(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text.length > MAX_COMPRESSED_BYTES * 2) return true
        val compressed = runCatching { Base64.getMimeDecoder().decode(text) }.getOrNull() ?: return false
        return compressed.size >= GZIP_HEADER.size && compressed.copyOfRange(0, GZIP_HEADER.size).contentEquals(GZIP_HEADER)
    }

    /** Maximum compressed body and inflated JSON accepted from a watch. */
    public const val MAX_COMPRESSED_BYTES: Int = 32 * 1024 * 1024
    public const val MAX_INFLATED_BYTES: Int = 32 * 1024 * 1024

    /** The action of the body of [envelope], such as `REQUEST_DATA`. Null when the body has none. */
    public fun action(envelope: HealthEnvelope): String? = action(envelope.bodyJson)

    /** The action of a body. */
    public fun action(body: JsonElement?): String? = info(body)?.string("action")

    /** The result the body of an answer names, such as `SUCCESS`. Null when it names none. */
    public fun result(body: JsonElement?): String? = info(body)?.string("result")

    /** The `message_info[0]` object of a body, or null. */
    public fun info(body: JsonElement?): JsonObject? = element(body, "message_info") as? JsonObject

    /** The `device_info[0]` object of a body, or null. */
    public fun device(body: JsonElement?): JsonObject? = element(body, "device_info") as? JsonObject

    /** `last_sync_time` of the body's device info, or null when the body has none. */
    public fun lastSyncTime(body: JsonElement?): Long? = device(body)?.number("last_sync_time")?.toLong()

    /** True when the body's device info says the chunk is the last of its run. */
    public fun isLastChunk(body: JsonElement?): Boolean = device(body)?.get("is_last_chunk")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

    /** The tables of a body: the data type name and its rows, in the order of the body. */
    public fun tables(body: JsonElement?): List<Pair<String, List<JsonObject>>> {
        if (body !is JsonArray) return emptyList()
        return body.mapNotNull { entry ->
            val holder = entry as? JsonObject ?: return@mapNotNull null
            val name = holder.keySet().singleOrNull() ?: return@mapNotNull null
            if (name == "message_info" || name == "device_info") return@mapNotNull null
            val rows = holder.get(name) as? JsonArray ?: return@mapNotNull null
            name to rows.mapNotNull { it as? JsonObject }
        }
    }

    /** The element of the body that holds [key], or null when the body has none. */
    private fun element(body: JsonElement?, key: String): JsonElement? {
        if (body !is JsonArray) return null
        return body.asSequence()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { it.get(key) }
            .firstOrNull()
            ?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()
    }

    /**
     * The body of an answer to the watch. `action` comes first, because the watch's parser reads the
     * first key of `message_info[0]` only (`dr.java:138-147`). [lastSyncTime] is the one the watch sent.
     */
    public fun answer(action: String, result: String, device: String, lastSyncTime: Long): String {
        val body = JsonArray()
        body.add(JsonObject().apply { add("device_info", devices(device, lastSyncTime)) })
        body.add(JsonObject().apply {
            add("message_info", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("action", action)
                    addProperty("result", result)
                })
            })
        })
        return body.toString()
    }

    /** The body of a request of this phone with one [action], such as `CHECK_STATUS` or `REQUEST_DATA`. */
    public fun request(action: String, device: String, lastSyncTime: Long): String {
        val body = JsonArray()
        body.add(JsonObject().apply { add("device_info", devices(device, lastSyncTime)) })
        body.add(JsonObject().apply {
            add("message_info", JsonArray().apply { add(JsonObject().apply { addProperty("action", action) }) })
        })
        return body.toString()
    }

    private fun devices(device: String, lastSyncTime: Long) = JsonArray().apply {
        add(JsonObject().apply {
            addProperty("device", device)
            addProperty("device_type", 0)
            addProperty("version", PROTOCOL_VERSION as Number)
            addProperty("last_sync_time", lastSyncTime)
        })
    }
}

/** The field [name] of a JSON object as a string, or null when it is absent or not a string. */
internal fun JsonObject.string(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

/** The field [name] of a JSON object as a number, or null when it is absent or not a number. */
internal fun JsonObject.number(name: String): Double? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
