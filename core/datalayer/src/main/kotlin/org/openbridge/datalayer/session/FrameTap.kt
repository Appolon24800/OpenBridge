// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.session

import org.openbridge.transport.Frame
import org.openbridge.transport.FrameLink
import org.openbridge.transport.proto.MessagePiece
import org.openbridge.transport.proto.RootMessage
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/** Direction names as in the testserver dump (`TX` = we sent it, `RX` = we received it). */
public enum class FrameDirection { TX, RX }

/**
 * One frame on the link, as seen by [TappedFrameLink]. [payload] is the frame body after the 4-byte length
 * prefix (one encoded `MessagePiece`), exactly what the testserver's `*.frames.csv` stores. For an oversized
 * inbound frame that the transport skipped, [payload] is empty and [skipped] is true.
 */
public class FrameEvent(
    public val session: Int,
    public val seq: Long,
    public val direction: FrameDirection,
    public val timeMillis: Long,
    public val length: Long,
    public val payload: ByteArray,
    public val skipped: Boolean = false,
) {
    /** `seq,dir,len,hex` — one line of the testserver dump format (replayable with `testserver --replay`). */
    public fun csvLine(): String = "$seq,$direction,$length,${Hex.encode(payload)}"

    /** First console line of the testserver log: `<iso time> [s1 #0004] RX len=118 hex=0a53…`. */
    public fun headerLine(hexCap: Int = 48): String {
        val hex = if (hexCap > 0 && payload.size > hexCap) Hex.encode(payload, hexCap) + "…" else Hex.encode(payload)
        return "${ISO.format(Instant.ofEpochMilli(timeMillis))} [s$session #${"%04d".format(seq)}] $direction len=$length hex=$hex"
    }

    /** Second console line: the decoded `MessagePiece > RootMessage`. */
    public fun describe(): String = if (skipped) "(oversized frame skipped by the transport)" else FrameDescriber.describe(payload)

    override fun toString(): String = headerLine()

    private companion object {
        val ISO: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
    }
}

/** Receives every frame of every session. Called on the transport's reader (RX) or writer (TX) thread: keep it quick. */
public fun interface FrameListener {
    public fun onFrame(event: FrameEvent)
}

/** Decodes a frame body for logs, in the testserver's two-part style. Never throws. */
public object FrameDescriber {
    public fun describe(payload: ByteArray): String {
        val piece = try {
            MessagePiece.ADAPTER.decode(payload)
        } catch (e: Exception) {
            return "not a MessagePiece (${e.javaClass.simpleName}: ${e.message})"
        }
        val data = piece.data_
        val total = piece.totalPieces
        val digest = piece.digest?.let { if (it.length > 8) it.take(4) + "…" else it }
        val head = buildString {
            append("MessagePiece{piece=").append(piece.thisPiece ?: "?").append('/').append(total ?: "?")
            if (digest != null) append(", digest=").append(digest)
            if (piece.queueId != null) append(", queueId=").append(piece.queueId)
            append(", data=").append(data?.size ?: 0).append("B}")
        }
        if (data == null || (total != null && total > 1)) return head
        val root = try {
            RootMessage.ADAPTER.decode(data)
        } catch (e: Exception) {
            return "$head > not a RootMessage (${e.javaClass.simpleName})"
        }
        return "$head > $root"
    }
}

internal object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(bytes: ByteArray, limit: Int = bytes.size): String {
        val n = minOf(limit, bytes.size)
        val out = CharArray(n * 2)
        for (i in 0 until n) {
            val b = bytes[i].toInt() and 0xff
            out[2 * i] = DIGITS[b ushr 4]
            out[2 * i + 1] = DIGITS[b and 0x0f]
        }
        return String(out)
    }
}

/**
 * [FrameLink] decorator that reports every frame to [sink] and then behaves exactly like [delegate].
 * TX frames are reported just before they are written, RX frames right after they were read.
 */
public class TappedFrameLink(
    private val delegate: FrameLink,
    private val session: Int,
    private val sink: FrameListener,
    private val clock: () -> Long = System::currentTimeMillis,
) : FrameLink {
    private val seq = AtomicLong()

    override fun readFrame(): Frame {
        val frame = delegate.readFrame()
        when (frame) {
            is Frame.Data -> emit(FrameDirection.RX, frame.bytes.size.toLong(), frame.bytes, skipped = false)
            is Frame.Oversized -> emit(FrameDirection.RX, frame.length, ByteArray(0), skipped = true)
        }
        return frame
    }

    override fun writeFrames(frames: List<ByteArray>) {
        for (f in frames) emit(FrameDirection.TX, f.size.toLong(), f, skipped = false)
        delegate.writeFrames(frames)
    }

    override fun close() {
        delegate.close()
    }

    private fun emit(direction: FrameDirection, length: Long, payload: ByteArray, skipped: Boolean) {
        try {
            sink.onFrame(FrameEvent(session, seq.incrementAndGet(), direction, clock(), length, payload, skipped))
        } catch (_: RuntimeException) {
            // A logging hook must never break the link.
        }
    }
}

/**
 * Writes one testserver-format dump file per session: `<dir>/<yyyyMMdd-HHmmss>_<label>_sNN.frames.csv`
 * with a `seq,dir,len,hex` header. Use it on the phone to capture H2 traffic for `testserver --replay`.
 */
public class CsvFrameDump(
    private val dir: File,
    private val label: String,
    private val onError: (IOException) -> Unit = {},
) : FrameListener, AutoCloseable {
    private val lock = Any()
    private var currentSession = -1
    private var writer: BufferedWriter? = null

    /** The file of the session being written, if any. */
    @Volatile public var currentFile: File? = null
        private set

    override fun onFrame(event: FrameEvent) {
        synchronized(lock) {
            try {
                if (event.session != currentSession || writer == null) {
                    writer?.close()
                    dir.mkdirs()
                    val stamp = STAMP.format(Instant.ofEpochMilli(event.timeMillis))
                    val file = File(dir, "${stamp}_${label}_s${"%02d".format(event.session)}.frames.csv")
                    writer = file.bufferedWriter().apply { write("seq,dir,len,hex\n") }
                    currentFile = file
                    currentSession = event.session
                }
                writer!!.apply {
                    write(event.csvLine())
                    write("\n")
                    flush()
                }
            } catch (e: IOException) {
                writer = null
                onError(e)
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            try {
                writer?.close()
            } catch (_: IOException) {
            }
            writer = null
            currentSession = -1
        }
    }

    private companion object {
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
    }
}
