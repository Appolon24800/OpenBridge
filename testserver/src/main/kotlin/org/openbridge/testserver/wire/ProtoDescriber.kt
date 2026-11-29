package org.openbridge.testserver.wire

import com.squareup.wire.Message
import com.squareup.wire.ProtoField
import okio.ByteString
import java.lang.reflect.Modifier

/**
 * Renders Wire 1.x messages with the field names declared in the vendored proto classes
 * (`@ProtoField`-annotated public fields), in tag order, skipping unset fields.
 *
 * Bytes are shown as `bytes[N]:hex` (capped) plus a quoted preview when the bytes are mostly printable.
 */
object ProtoDescriber {
    var bytesHexCap: Int = 32

    fun describe(message: Message?): String = if (message == null) "null" else StringBuilder().also { render(message, it) }.toString()

    private fun render(message: Message, out: StringBuilder) {
        out.append(message.javaClass.simpleName).append('{')
        var first = true
        for ((name, value) in fieldsOf(message)) {
            if (value == null) continue
            if (value is List<*> && value.isEmpty()) continue
            if (!first) out.append(", ")
            first = false
            out.append(name).append('=')
            renderValue(value, out)
        }
        out.append('}')
    }

    private fun renderValue(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is Message -> render(value, out)
            is ByteString -> out.append(describeBytes(value.toByteArray()))
            is String -> out.append('"').append(value.replace("\"", "\\\"")).append('"')
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { i, v -> if (i > 0) out.append(", "); renderValue(v, out) }
                out.append(']')
            }
            else -> out.append(value.toString())
        }
    }

    fun describeBytes(bytes: ByteArray): String {
        val sb = StringBuilder("bytes[").append(bytes.size).append("]")
        if (bytes.isEmpty()) return sb.toString()
        sb.append(':').append(Hex.encodeCapped(bytes, bytesHexCap))
        val printable = bytes.count { it in 0x20..0x7e }
        if (printable * 10 >= bytes.size * 8) {
            val preview = String(bytes, 0, minOf(bytes.size, bytesHexCap), Charsets.ISO_8859_1)
                .map { if (it.code in 0x20..0x7e) it else '.' }.joinToString("")
            sb.append(" \"").append(preview).append(if (bytes.size > bytesHexCap) "…\"" else "\"")
        }
        return sb.toString()
    }

    private val fieldCache = HashMap<Class<*>, List<Pair<String, java.lang.reflect.Field>>>()

    @Synchronized
    private fun protoFields(type: Class<*>): List<Pair<String, java.lang.reflect.Field>> = fieldCache.getOrPut(type) {
        type.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && it.isAnnotationPresent(ProtoField::class.java) }
            .sortedBy { it.getAnnotation(ProtoField::class.java).tag }
            .map { it.name to it }
    }

    private fun fieldsOf(message: Message): List<Pair<String, Any?>> =
        protoFields(message.javaClass).map { (name, field) -> name to field.get(message) }
}
