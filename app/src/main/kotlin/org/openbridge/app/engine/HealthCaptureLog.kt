package org.openbridge.app.engine

import org.openbridge.datalayer.health.HealthCapture
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/**
 * Every exchange of Samsung Health's sync as it was on the wire, in one file per session under [dir]:
 * one JSON object per line with the time, the direction, what carried the exchange, the sending node,
 * the path and the bytes in Base64. The protocol has no capture from the stock phone, so these files
 * are where its messages are read after a run. The newest [keep] files stay.
 *
 * [invoke] is called on the connection's reader thread. Each line is flushed at once, so a session
 * that ends badly keeps what arrived.
 */
class HealthCaptureLog(private val dir: File, private val keep: Int = KEEP_FILES) : (HealthCapture) -> Unit {
    private val lock = Any()
    private var writer: BufferedWriter? = null
    private var current: File? = null

    /** The file of the session being written. */
    val currentFile: File? get() = synchronized(lock) { current }

    /** Opens the file of a session. Nothing while one is open. Returns the file, or null when none opened. */
    fun start(now: Long = System.currentTimeMillis()): File? = synchronized(lock) {
        if (writer != null) return@synchronized current
        if (!dir.isDirectory && !dir.mkdirs()) return@synchronized null
        prune()
        val file = File(dir, FILE_PREFIX + TIMESTAMP.format(Date(now)) + FILE_SUFFIX)
        try {
            writer = file.bufferedWriter()
            current = file
            file
        } catch (_: IOException) {
            writer = null
            null
        }
    }

    /** Closes the file of the session, when one is open. */
    fun stop() {
        synchronized(lock) {
            val out = writer ?: return
            writer = null
            current = null
            try {
                out.flush()
                out.close()
            } catch (_: IOException) {
            }
        }
    }

    override fun invoke(exchange: HealthCapture) {
        val line = buildString {
            append("{\"time\": \"").append(System.currentTimeMillis())
            append("\", \"direction\": \"").append(exchange.direction.name.lowercase(Locale.ROOT))
            append("\", \"carrier\": ").append(json(exchange.carrier))
            append(", \"node\": ").append(json(exchange.node ?: ""))
            append(", \"path\": ").append(json(exchange.path))
            append(", \"bytes\": ").append(json(Base64.getEncoder().encodeToString(exchange.bytes)))
            append('}')
        }
        synchronized(lock) {
            val out = writer ?: return
            try {
                out.write(line)
                out.newLine()
                out.flush()
            } catch (_: IOException) {
                // A capture that cannot be written is lost; the sync goes on.
            }
        }
    }

    /** Deletes the oldest files so that at most [keep] remain. */
    internal fun prune() {
        val files = dir.listFiles { file -> file.name.startsWith(FILE_PREFIX) && file.name.endsWith(FILE_SUFFIX) }
            ?.sortedBy { it.name } ?: return
        files.dropLast(keep.coerceAtLeast(0)).forEach { runCatching { it.delete() } }
    }

    /** [text] as a JSON string. */
    private fun json(text: String): String = buildString(text.length + 2) {
        append('"')
        for (ch in text) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
            }
        }
        append('"')
    }

    companion object {
        const val FILE_PREFIX = "health-"
        const val FILE_SUFFIX = ".jsonl"
        const val KEEP_FILES = 20
        private val TIMESTAMP = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
    }
}
