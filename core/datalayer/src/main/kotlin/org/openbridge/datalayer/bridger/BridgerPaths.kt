// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.bridger

/**
 * Paths of Google's notification bridge ("bridger") on the data layer, and the path of one bridged
 * notification.
 *
 * Written from both ends of the stock system (2026-11-29): the Watch6 plugin SDK builds the item path
 * with `K7.q` and `K7.r`, and the watch's WearServices (`com.google.wear.services`) takes it apart with
 * `RemoteStreamItemId.fromWireSafeUriPath`.
 */
public object BridgerPaths {
    /** Prefix of every notification item. The watch's bridger listens on it. */
    public const val ITEM_PREFIX: String = "/bridger/stream_item"

    /** Watch to phone: an action tapped on the watch (DataMap in the RPC body). */
    public const val RPC: String = "/bridger/rpc"

    /** Phone to watch: the outcome of a `/bridger/rpc`, matched by `invocation_id`. */
    public const val RESULT: String = "/bridger/result"

    /** Marker the stock path carries for a notification without a tag. */
    private const val NULL_TAG: String = "null_tag"

    /** The item path of one notification: `/bridger/stream_item:<creator>:<package>:<id>[:<tag>[:<key>]]`. */
    public fun item(creatorNodeId: String, packageName: String, id: Int, tag: String?, key: String?): String =
        buildString {
            append(ITEM_PREFIX).append(':').append(creatorNodeId).append(':').append(packageName).append(':').append(id)
            append(':').append(encode(tag ?: NULL_TAG))
            if (key != null) append(':').append(encode(key))
        }

    /** The `wear://` URI of that item on [creatorNodeId]. */
    public fun uri(creatorNodeId: String, packageName: String, id: Int, tag: String?, key: String?): String =
        "wear://$creatorNodeId${item(creatorNodeId, packageName, id, tag, key)}"

    /**
     * The item path in a `wear://` URI, or null if the URI is not a bridger item. The watch writes the
     * colons of a stored path as `%3A` (its records of 2026-11-29 01:45), so percent escapes are decoded.
     */
    public fun pathOfUri(uri: String): String? {
        val rest = uri.removePrefix("wear://")
        if (rest.length == uri.length) return null
        val slash = rest.indexOf('/')
        if (slash < 0) return null
        return percentDecode(rest.substring(slash)).takeIf { it.startsWith("$ITEM_PREFIX:") }
    }

    /** Decodes `%XX` runs as UTF-8, like `Uri.getPath()`. Leaves everything else, `~7C` included. */
    public fun percentDecode(text: String): String {
        if (!text.contains('%')) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] == '%' && i + 2 < text.length && isHex(text[i + 1]) && isHex(text[i + 2])) {
                val start = i
                while (i + 2 < text.length && text[i] == '%' && isHex(text[i + 1]) && isHex(text[i + 2])) i += 3
                out.append(text.substring(start, i).split('%').filter { it.isNotEmpty() }
                    .map { ((hexValue(it[0]) shl 4) or hexValue(it[1])).toByte() }.toByteArray().toString(Charsets.UTF_8))
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    /** The parts of an item path, or null if [path] is not one. */
    public fun parse(path: String): Ref? {
        // limit 6, as the watch splits: the key keeps any ':' it contains after decoding.
        val parts = path.split(":", limit = 6)
        if (parts.size < 5 || parts[0] != ITEM_PREFIX) return null
        val id = parts[3].toIntOrNull() ?: return null
        val tag = if (parts[4] == NULL_TAG) null else decode(parts[4])
        return Ref(
            creatorNodeId = parts[1],
            packageName = parts[2],
            id = id,
            tag = tag,
            key = parts.getOrNull(5)?.let(::decode),
        )
    }

    /**
     * The stock encoding of a tag or key (SDK `K7.r`): `Uri.encode`, then `~` becomes `%7E` and every
     * `%` becomes `~`. So a space is `~20` and a colon `~3A`, and the result has no `:` in it.
     */
    public fun encode(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            // A surrogate pair is one character and one UTF-8 sequence, as in Uri.encode.
            val count = Character.charCount(text.codePointAt(i))
            if (count == 1 && isAllowed(text[i])) {
                if (text[i] == '~') out.append("%7E") else out.append(text[i])
            } else {
                val bytes = text.substring(i, i + count).toByteArray(Charsets.UTF_8)
                for (b in bytes) {
                    val unsigned = b.toInt() and 0xff
                    out.append('%').append(HEX[unsigned ushr 4]).append(HEX[unsigned and 0xf])
                }
            }
            i += count
        }
        return out.toString().replace('%', '~')
    }

    /** Undoes [encode] the way the watch does (`Uri.decode(s.replace('~', '%'))`). */
    public fun decode(text: String): String {
        if (!text.contains('~')) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (isEscape(text, i)) {
                // Consecutive escapes are one UTF-8 run, as in Uri.decode.
                val start = i
                while (isEscape(text, i)) i += 3
                val run = text.substring(start, i)
                val bytes = ByteArray(run.length / 3) { n ->
                    ((hexValue(run[n * 3 + 1]) shl 4) or hexValue(run[n * 3 + 2])).toByte()
                }
                out.append(bytes.toString(Charsets.UTF_8))
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    private fun isEscape(text: String, i: Int): Boolean =
        i + 2 < text.length && text[i] == '~' && isHex(text[i + 1]) && isHex(text[i + 2])

    private fun isHex(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun hexValue(ch: Char): Int = Character.digit(ch, 16)

    /** `Uri.encode(null)` leaves letters, digits and `_-!.~'()*` alone. */
    private fun isAllowed(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-' || ch == '!' || ch == '.' ||
            ch == '~' || ch == '\'' || ch == '(' || ch == ')' || ch == '*'

    private const val HEX = "0123456789ABCDEF"

    /** A parsed item path. [key] is the phone notification's system key, when the path carries one. */
    public class Ref(
        public val creatorNodeId: String,
        public val packageName: String,
        public val id: Int,
        public val tag: String?,
        public val key: String?,
    )
}
