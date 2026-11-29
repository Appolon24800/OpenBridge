package org.openbridge.testserver.l4

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/*
 * ===========================================================================================================
 *  OUR LOOPBACK TEST FORMAT — NOT THE STOCK WATCH FORMAT.
 *
 *  These are the java.io.DataOutputStream encodings invented by microG PR #3473 for /wearable/... paths
 *  (docs/protocol/message-catalog.md §0.3-1 and §10). Nothing shows a stock Galaxy Watch understands them.
 *  The fake watch uses them only so the phone app's bridges can be exercised end-to-end over loopback.
 *  Replace with captured formats (H1) before testing against hardware.
 * ===========================================================================================================
 */
object LoopbackFormats {
    const val PATH_NOTIFICATION = "/wearable/notification"
    const val PATH_MEDIA = "/wearable/media"
    const val PATH_MEDIA_COMMAND = "/wearable/media/command"
    const val PATH_PHONE = "/wearable/phone"
    const val PATH_PHONE_COMMAND = "/wearable/phone/command"

    // ------------------------------------------------------------------ /wearable/media (catalog §10.2)

    data class MediaState(
        val playing: Boolean,
        val title: String,
        val artist: String,
        val album: String,
        val positionMs: Long,
        val durationMs: Long,
    ) {
        fun encode(): ByteArray = write {
            writeByte(if (playing) 1 else 0)
            writeUTF(title)
            writeUTF(artist)
            writeUTF(album)
            writeLong(positionMs)
            writeLong(durationMs)
        }
    }

    fun decodeMedia(bytes: ByteArray): MediaState = read(bytes) {
        val state = readByte().toInt()
        MediaState(state == 1, readUTF(), readUTF(), readUTF(), readLong(), readLong())
    }

    // ------------------------------------------------------------------ /wearable/media/command (catalog §10.3)

    enum class MediaCommand(val code: Int) {
        PLAY(1), PAUSE(2), NEXT(3), PREVIOUS(4), VOLUME_UP(5), VOLUME_DOWN(6);

        fun encode(): ByteArray = byteArrayOf(code.toByte())

        companion object {
            fun of(code: Int): MediaCommand? = entries.firstOrNull { it.code == code }
        }
    }

    // ------------------------------------------------------------------ /wearable/notification (catalog §10.1)

    sealed interface Notification {
        fun encode(): ByteArray

        data class Posted(
            val uid: Int,
            val packageName: String,
            val key: String,
            val title: String,
            val text: String,
            val timestampMs: Long,
            val actionTitles: List<String>,
        ) : Notification {
            override fun encode(): ByteArray = write {
                writeByte(TYPE_POSTED)
                writeInt(uid)
                writeUTF(packageName)
                writeUTF(key)
                writeUTF(title)
                writeUTF(text)
                writeLong(timestampMs)
                writeInt(actionTitles.size)
                actionTitles.forEach { writeUTF(it) }
            }
        }

        data class Removed(val uid: Int, val key: String) : Notification {
            override fun encode(): ByteArray = write {
                writeByte(TYPE_REMOVED)
                writeInt(uid)
                writeUTF(key)
            }
        }
    }

    const val TYPE_POSTED = 1
    const val TYPE_REMOVED = 2

    fun decodeNotification(bytes: ByteArray): Notification = read(bytes) {
        when (val type = readByte().toInt()) {
            TYPE_POSTED -> {
                val uid = readInt()
                val pkg = readUTF()
                val key = readUTF()
                val title = readUTF()
                val text = readUTF()
                val ts = readLong()
                val n = readInt()
                require(n in 0..1024) { "implausible actionCount $n" }
                Notification.Posted(uid, pkg, key, title, text, ts, List(n) { readUTF() })
            }
            TYPE_REMOVED -> Notification.Removed(readInt(), readUTF())
            else -> throw IllegalArgumentException("unknown notification type $type")
        }
    }

    // ------------------------------------------------------------------ /wearable/phone (catalog §10.4)

    data class PhoneState(val state: Int, val number: String, val contactName: String) {
        fun encode(): ByteArray = write { writeByte(state); writeUTF(number); writeUTF(contactName) }
    }

    fun decodePhone(bytes: ByteArray): PhoneState = read(bytes) { PhoneState(readByte().toInt(), readUTF(), readUTF()) }

    /**
     * Best-effort decode for the frame log: returns a description for /wearable/ paths, null otherwise.
     * Never throws.
     */
    fun describe(path: String?, data: ByteArray?): String? {
        if (path == null || !path.startsWith("/wearable/")) return null
        val bytes = data ?: ByteArray(0)
        return try {
            "L4[loopback-format] " + when (path) {
                PATH_MEDIA -> decodeMedia(bytes).toString()
                PATH_MEDIA_COMMAND, PATH_PHONE_COMMAND ->
                    if (bytes.isEmpty()) "command <empty>"
                    else "command 0x%02x".format(bytes[0]) +
                        (if (path == PATH_MEDIA_COMMAND) " ${MediaCommand.of(bytes[0].toInt()) ?: "UNKNOWN"}" else "") +
                        (if (bytes.size > 1) " (+${bytes.size - 1} trailing bytes, ignored by PR)" else "")
                PATH_NOTIFICATION -> decodeNotification(bytes).toString()
                PATH_PHONE -> decodePhone(bytes).toString()
                else -> return null
            }
        } catch (e: Exception) {
            "L4[loopback-format] undecodable for $path: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private inline fun write(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).use { out -> out.block() } }.toByteArray()

    private inline fun <T> read(bytes: ByteArray, block: DataInputStream.() -> T): T =
        DataInputStream(ByteArrayInputStream(bytes)).use { it.block() }
}

/**
 * Named byte fixtures in the loopback format. The first entries reproduce the worked hex examples in
 * message-catalog.md §10 exactly (checked by LoopbackFormatsTest); the rest are edge cases.
 */
object LoopbackFixtures {
    data class Fixture(val name: String, val path: String, val bytes: ByteArray)

    val NOTIFY_POSTED_CATALOG = LoopbackFormats.Notification.Posted(
        uid = 7, packageName = "com.ex", key = "0|com.ex|3|null|10123",
        title = "Hi", text = "Yo", timestampMs = 1763568000000L, actionTitles = listOf("Reply"),
    )
    val NOTIFY_REMOVED_CATALOG = LoopbackFormats.Notification.Removed(uid = 7, key = "0|com.ex|3|null|10123")
    val MEDIA_PLAYING_CATALOG = LoopbackFormats.MediaState(true, "Song", "Band", "LP", 61_000, 200_000)
    val MEDIA_DESTROYED_CATALOG = LoopbackFormats.MediaState(false, "", "", "", -1, -1)

    fun media(): List<Fixture> {
        val p = LoopbackFormats.PATH_MEDIA
        val c = LoopbackFormats.PATH_MEDIA_COMMAND
        return listOf(
            Fixture("media-playing (catalog §10.2)", p, MEDIA_PLAYING_CATALOG.encode()),
            Fixture("media-paused", p, MEDIA_PLAYING_CATALOG.copy(playing = false, positionMs = 90_500).encode()),
            Fixture("media-unicode (NUL + emoji, modified UTF-8)", p,
                LoopbackFormats.MediaState(true, "Tit\u0000le 🎵", "Ärtist", "Ålbum", 0, 1).encode()),
            Fixture("media-session-destroyed (catalog §10.2)", p, MEDIA_DESTROYED_CATALOG.encode()),
        ) + LoopbackFormats.MediaCommand.entries.map { Fixture("command ${it.name}", c, it.encode()) } + listOf(
            Fixture("command unknown 0x7f (must be ignored)", c, byteArrayOf(0x7f)),
            Fixture("command empty (must be ignored)", c, ByteArray(0)),
            Fixture("command PLAY + trailing bytes (first byte only)", c, byteArrayOf(0x01, 0xff.toByte(), 0x00)),
        )
    }

    fun notifications(): List<Fixture> {
        val p = LoopbackFormats.PATH_NOTIFICATION
        return listOf(
            Fixture("posted (catalog §10.1)", p, NOTIFY_POSTED_CATALOG.encode()),
            Fixture("posted update (same uid, new text)", p, NOTIFY_POSTED_CATALOG.copy(text = "Yo again", timestampMs = 1763568060000L).encode()),
            Fixture("posted, no actions, empty strings", p,
                LoopbackFormats.Notification.Posted(8, "org.example.empty", "0|org.example.empty|1|null|10124", "", "", 0L, emptyList()).encode()),
            Fixture("posted, unicode + 3 actions", p,
                LoopbackFormats.Notification.Posted(9, "org.example.chat", "0|org.example.chat|2|null|10125",
                    "Zoë 👋", "line1\nline2\u0000end", 1763568120000L, listOf("Reply", "Mark read", "Mute")).encode()),
            Fixture("removed (catalog §10.1)", p, NOTIFY_REMOVED_CATALOG.encode()),
            Fixture("removed, never-posted uid 4242", p, LoopbackFormats.Notification.Removed(4242, "0|ghost|0|null|0").encode()),
        )
    }
}
