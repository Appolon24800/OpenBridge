// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.json

/**
 * JSON values with a compact reader and writer, for the messages the stock plugin exchanges as JSON.
 *
 * Written by hand so this module stays free of Android classes and its tests run on the plain JVM.
 * [Json] is the tree; [Jsons] reads one from text and writes one back. A number keeps the text it was
 * read with, so a message that is only looked at never changes a value.
 */
internal sealed interface Json {
    public data class Obj(val members: Map<String, Json>) : Json

    public data class Arr(val items: List<Json>) : Json

    public data class Str(val value: String) : Json

    /** A number as written: an integer, a fraction or an exponent form. */
    public data class Num(val text: String) : Json

    public data class Bool(val value: Boolean) : Json

    public data object Null : Json
}

internal object Jsons {
    /** Nesting deeper than this is refused, so a hostile message cannot exhaust the stack. */
    private const val MAX_DEPTH: Int = 48

    /** Parses one JSON value, or null when [text] is not exactly one. */
    fun parse(text: String): Json? {
        val reader = Reader(text)
        val value = reader.value(0) ?: return null
        reader.space()
        return value.takeIf { reader.at >= text.length }
    }

    fun write(value: Json): String = StringBuilder().also { write(value, it) }.toString()

    /** An object whose null members are left out. */
    fun obj(vararg members: Pair<String, Json?>): Json.Obj =
        Json.Obj(members.filter { it.second != null }.associate { it.first to it.second!! })

    fun arr(items: Iterable<Json>): Json.Arr = Json.Arr(items.toList())

    fun str(value: String): Json.Str = Json.Str(value)

    fun num(value: Long): Json.Num = Json.Num(value.toString())

    fun num(value: Int): Json.Num = Json.Num(value.toString())

    fun bool(value: Boolean): Json.Bool = Json.Bool(value)

    // ---- reading, with the leniency of the two sides: a number is also accepted as a string.

    fun Json?.obj(): Json.Obj? = this as? Json.Obj

    fun Json?.arr(): Json.Arr? = this as? Json.Arr

    fun Json?.str(): String? = (this as? Json.Str)?.value

    /** A number, whether it was written as one or as a string. */
    fun Json?.long(): Long? = when (this) {
        is Json.Num -> text.toLongOrNull()
        is Json.Str -> value.trim().toLongOrNull()
        else -> null
    }

    fun Json?.int(): Int? = long()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

    fun Json?.float(): Float? = when (this) {
        is Json.Num -> text.toFloatOrNull()
        is Json.Str -> value.trim().toFloatOrNull()
        else -> null
    }

    fun Json?.bool(default: Boolean = false): Boolean = when (this) {
        is Json.Bool -> value
        is Json.Str -> when (value) {
            "1", "true" -> true
            "0", "false" -> false
            else -> default
        }
        is Json.Num -> text == "1"
        else -> default
    }

    /** The strings of an array, in order. Anything else in it is skipped. */
    fun Json?.strings(): List<String> = (this as? Json.Arr)?.items?.mapNotNull { (it as? Json.Str)?.value }.orEmpty()

    fun Json.Obj.get(key: String): Json? = members[key]

    /** The object at [key], or null when it is missing or is not an object. */
    fun Json.Obj.obj(key: String): Json.Obj? = members[key] as? Json.Obj

    /** The array at [key], or null when it is missing or is not an array. */
    fun Json.Obj.arr(key: String): Json.Arr? = members[key] as? Json.Arr

    /** The strings of the array at [key], in order. Empty when there is no such array. */
    fun Json.Obj.strings(key: String): List<String> = members[key].strings()

    fun Json.Obj.long(key: String): Long? = members[key].long()

    fun Json.Obj.int(key: String): Int? = members[key].int()

    fun Json.Obj.str(key: String): String? = members[key].str()

    fun Json.Obj.float(key: String): Float? = members[key].float()

    fun Json.Obj.bool(key: String): Boolean = members[key].bool()

    fun Json.Obj.objects(key: String): List<Json.Obj> = (members[key] as? Json.Arr)?.items?.mapNotNull { it as? Json.Obj }.orEmpty()

    // ---- writing

    private fun write(value: Json, out: StringBuilder) {
        when (value) {
            Json.Null -> out.append("null")
            is Json.Bool -> out.append(if (value.value) "true" else "false")
            is Json.Num -> out.append(value.text)
            is Json.Str -> writeString(value.value, out)
            is Json.Arr -> {
                out.append('[')
                value.items.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    write(item, out)
                }
                out.append(']')
            }
            is Json.Obj -> {
                out.append('{')
                var first = true
                for ((key, member) in value.members) {
                    if (!first) out.append(',')
                    first = false
                    writeString(key, out)
                    out.append(':')
                    write(member, out)
                }
                out.append('}')
            }
        }
    }

    private fun writeString(text: String, out: StringBuilder) {
        out.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch < ' ') out.append("\\u").append(String.format("%04x", ch.code)) else out.append(ch)
            }
        }
        out.append('"')
    }

    private class Reader(val text: String) {
        var at: Int = 0

        fun space() {
            while (at < text.length && text[at].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) at++
        }

        fun value(depth: Int): Json? {
            if (depth > MAX_DEPTH) return null
            space()
            if (at >= text.length) return null
            return when (text[at]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> string()?.let { Json.Str(it) }
                't' -> literal("true")?.let { Json.Bool(true) }
                'f' -> literal("false")?.let { Json.Bool(false) }
                'n' -> literal("null")?.let { Json.Null }
                else -> number()
            }
        }

        fun obj(depth: Int): Json.Obj? {
            at++ // '{'
            val members = LinkedHashMap<String, Json>()
            space()
            if (at < text.length && text[at] == '}') {
                at++
                return Json.Obj(members)
            }
            while (true) {
                space()
                val key = string() ?: return null
                space()
                if (at >= text.length || text[at] != ':') return null
                at++
                val member = value(depth + 1) ?: return null
                members[key] = member
                space()
                if (at >= text.length) return null
                if (text[at] == ',') {
                    at++
                    continue
                }
                if (text[at] == '}') {
                    at++
                    return Json.Obj(members)
                }
                return null
            }
        }

        fun arr(depth: Int): Json.Arr? {
            at++ // '['
            val items = ArrayList<Json>()
            space()
            if (at < text.length && text[at] == ']') {
                at++
                return Json.Arr(items)
            }
            while (true) {
                val item = value(depth + 1) ?: return null
                items += item
                space()
                if (at >= text.length) return null
                if (text[at] == ',') {
                    at++
                    continue
                }
                if (text[at] == ']') {
                    at++
                    return Json.Arr(items)
                }
                return null
            }
        }

        fun literal(word: String): Boolean? {
            if (!text.startsWith(word, at)) return null
            at += word.length
            return true
        }

        fun string(): String? {
            if (at >= text.length || text[at] != '"') return null
            at++
            val out = StringBuilder()
            while (at < text.length) {
                val ch = text[at++]
                when {
                    ch == '"' -> return out.toString()
                    ch == '\\' -> {
                        if (at >= text.length) return null
                        val esc = text[at++]
                        when (esc) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (at + 4 > text.length) return null
                                val code = text.substring(at, at + 4).toIntOrNull(16) ?: return null
                                at += 4
                                out.append(code.toChar())
                            }
                            else -> return null
                        }
                    }
                    else -> out.append(ch)
                }
            }
            return null
        }

        fun number(): Json.Num? {
            val start = at
            if (at < text.length && text[at] == '-') at++
            var digits = 0
            while (at < text.length && text[at] in '0'..'9') {
                at++
                digits++
            }
            if (digits == 0) return null
            if (at + 1 < text.length && text[at] == '.' && text[at + 1] in '0'..'9') {
                at++
                while (at < text.length && text[at] in '0'..'9') at++
            }
            if (at < text.length && (text[at] == 'e' || text[at] == 'E')) {
                val mark = at
                at++
                if (at < text.length && (text[at] == '+' || text[at] == '-')) at++
                var exponent = 0
                while (at < text.length && text[at] in '0'..'9') {
                    at++
                    exponent++
                }
                if (exponent == 0) at = mark
            }
            return Json.Num(text.substring(start, at))
        }
    }
}
