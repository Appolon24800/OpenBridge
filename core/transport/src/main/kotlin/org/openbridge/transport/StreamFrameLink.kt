/*
 * SPDX-FileCopyrightText: 2015, microG Project Team
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Ported from microg/Wearable SocketWearableConnection.java (length-prefixed framing).
 * Modified by OpenBridge contributors, 2026: generalised from Socket to any stream pair, oversized frames
 * are skipped instead of killing the link, writes are whole-frame and serialised by one writer thread.
 */

package org.openbridge.transport

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/** One unit read off the link. */
public sealed class Frame {
    /** A frame within limits; [bytes] is one encoded `MessagePiece`. */
    public class Data(public val bytes: ByteArray) : Frame()

    /** A frame larger than `maxFrameSize`; its [length] bytes were read and discarded. */
    public class Oversized(public val length: Long) : Frame()
}

/** The length prefix cannot be trusted any more (stream desynchronised). Fatal for the link. */
public class FramingException(message: String) : IOException(message)

/**
 * A byte link carrying `[u32 big-endian length][MessagePiece bytes]` frames. Implementations need not be
 * thread-safe: [WearableConnection] calls [readFrame] only from its reader thread and [writeFrames] only
 * from its single writer thread.
 */
public interface FrameLink : Closeable {
    /** Blocks for the next frame. Throws [IOException] (incl. [EOFException]) when the link is gone. */
    @Throws(IOException::class)
    public fun readFrame(): Frame

    /** Writes [frames] back-to-back, each with its length prefix, then flushes. */
    @Throws(IOException::class)
    public fun writeFrames(frames: List<ByteArray>)
}

/**
 * [FrameLink] over an input/output stream pair (RFCOMM `BluetoothSocket`, TCP `Socket`, pipes).
 * [closeable] is closed by [close] and must unblock a pending read (for sockets: the socket itself).
 */
public class StreamFrameLink(
    input: InputStream,
    output: OutputStream,
    private val closeable: Closeable,
    private val maxFrameSize: Int = DEFAULT_MAX_FRAME_SIZE,
    private val maxSkippableFrameSize: Long = DEFAULT_MAX_SKIPPABLE_FRAME_SIZE,
) : FrameLink {
    private val input = DataInputStream(BufferedInputStream(input))
    private val output = BufferedOutputStream(output)

    init {
        require(maxFrameSize > 0)
        require(maxSkippableFrameSize >= maxFrameSize)
    }

    override fun readFrame(): Frame {
        val length = input.readInt().toLong() and 0xffffffffL
        if (length > maxSkippableFrameSize) {
            throw FramingException("Frame length $length exceeds hard limit $maxSkippableFrameSize; stream desynchronised")
        }
        if (length > maxFrameSize) {
            discard(length)
            return Frame.Oversized(length)
        }
        val bytes = ByteArray(length.toInt())
        input.readFully(bytes)
        return Frame.Data(bytes)
    }

    private fun discard(length: Long) {
        val scratch = ByteArray(8192)
        var remaining = length
        while (remaining > 0) {
            val n = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("EOF while discarding oversized frame ($remaining of $length bytes left)")
            remaining -= n
        }
    }

    override fun writeFrames(frames: List<ByteArray>) {
        for (frame in frames) {
            val n = frame.size
            output.write(n ushr 24)
            output.write(n ushr 16)
            output.write(n ushr 8)
            output.write(n)
            output.write(frame)
        }
        output.flush()
    }

    override fun close() {
        closeable.close()
    }

    public companion object {
        /** Upstream `MAX_PIECE_SIZE`. */
        public const val DEFAULT_MAX_FRAME_SIZE: Int = 20 * 1024 * 1024
        public const val DEFAULT_MAX_SKIPPABLE_FRAME_SIZE: Long = 256L * 1024 * 1024

        /** Framing over a connected [socket] (the `SocketWearableConnection` equivalent). */
        @JvmStatic
        @Throws(IOException::class)
        public fun forSocket(
            socket: Socket,
            maxFrameSize: Int = DEFAULT_MAX_FRAME_SIZE,
            maxSkippableFrameSize: Long = DEFAULT_MAX_SKIPPABLE_FRAME_SIZE,
        ): StreamFrameLink = StreamFrameLink(
            socket.getInputStream(),
            socket.getOutputStream(),
            socket,
            maxFrameSize,
            maxSkippableFrameSize,
        )

        /** Encodes one frame (length prefix + body); handy for tests and recorders. */
        @JvmStatic
        public fun encodeFrame(body: ByteArray): ByteArray {
            val out = ByteArray(4 + body.size)
            val n = body.size
            out[0] = (n ushr 24).toByte()
            out[1] = (n ushr 16).toByte()
            out[2] = (n ushr 8).toByte()
            out[3] = n.toByte()
            body.copyInto(out, 4)
            return out
        }
    }
}
