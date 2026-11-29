package org.openbridge.testserver.log

import org.microg.wearable.proto.RootMessage
import org.openbridge.testserver.wire.FrameCodec
import org.openbridge.testserver.wire.Hex
import java.io.BufferedWriter
import java.io.File
import java.io.PrintStream
import java.time.Instant

enum class Dir { TX, RX }

/** Timestamped console log. [out] is the real stdout captured before the vendored-chatter filter is set up. */
object Log {
    @Volatile var out: PrintStream = System.out

    fun info(msg: String) = line("INFO", msg)
    fun warn(msg: String) = line("WARN", msg)
    fun error(msg: String) = line("ERROR", msg)

    private fun line(level: String, msg: String) {
        synchronized(this) { out.println("${Instant.now()} $level $msg") }
    }

    /** Prints raw lines (frame log), under the same lock so lines never interleave. */
    fun raw(text: String) {
        synchronized(this) { out.println(text) }
    }
}

/**
 * Per-session frame log.
 *
 * Console: one line per frame `timestamp [sN #seq] DIR len=… hex=…` and an indented decode line with
 * field names from the vendored proto classes.
 * Dump file (if [dumpFile] is set): CSV, header `seq,dir,len,hex`, one line per frame.
 *  - `TX`/`RX`: len and hex are the frame payload (bytes after the 4-byte length prefix).
 *  - `TX_RAW`/`RX_RAW`: bytes written/seen without normal framing (malformed cases, rejected prefixes);
 *    hex is exactly those bytes, prefix included.
 */
class FrameLog(
    private val sessionId: Int,
    val dumpFile: File?,
    private val consoleHexCap: Int,
    private val annotate: (RootMessage) -> String? = { null },
) : AutoCloseable {
    private var seq = 0
    private val writer: BufferedWriter? = dumpFile?.let {
        it.parentFile?.mkdirs()
        it.bufferedWriter().also { w -> w.write("seq,dir,len,hex\n"); w.flush() }
    }

    @Synchronized
    fun frame(dir: Dir, payload: ByteArray, note: String? = null) {
        val n = ++seq
        Log.raw(
            "${Instant.now()} [s$sessionId #${"%04d".format(n)}] $dir len=${payload.size} hex=${Hex.encodeCapped(payload, consoleHexCap)}" +
                (note?.let { " ($it)" } ?: "") +
                "\n    ${FrameCodec.describePayload(payload, annotate)}",
        )
        dump(n, dir.name, payload)
    }

    @Synchronized
    fun raw(dir: Dir, raw: ByteArray, note: String) {
        val n = ++seq
        Log.raw(
            "${Instant.now()} [s$sessionId #${"%04d".format(n)}] ${dir}_RAW len=${raw.size} hex=${Hex.encodeCapped(raw, consoleHexCap)}\n    <raw bytes: $note>",
        )
        dump(n, "${dir}_RAW", raw)
    }

    private fun dump(n: Int, dir: String, bytes: ByteArray) {
        writer ?: return
        try {
            writer.write("$n,$dir,${bytes.size},${Hex.encode(bytes)}\n")
            writer.flush()
        } catch (e: Exception) {
            Log.warn("s$sessionId: dump write failed: ${e.message}")
        }
    }

    @Synchronized
    override fun close() {
        try {
            writer?.close()
        } catch (_: Exception) {
        }
    }
}
