package org.openbridge.testserver.wire

import org.microg.wearable.WearableConnection
import org.microg.wearable.proto.MessagePiece
import org.microg.wearable.proto.RootMessage
import org.openbridge.testserver.log.Dir
import org.openbridge.testserver.log.FrameLog
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Thrown for a length prefix the reader refuses (negative or above the cap). */
class FramingException(message: String) : IOException(message)

/**
 * A [WearableConnection] (vendored microg/Wearable) over plain streams, with every frame logged.
 *
 * - Outbound messages go through the vendored `writeMessage` (RootMessage → single MessagePiece + SHA-1
 *   digest), which calls our [writeMessagePiece] to do the `[u32 BE len][piece]` framing.
 * - Inbound messages come from the vendored `readMessage` (piece reassembly + digest check), which calls our
 *   [readMessagePiece] for each frame.
 *
 * The vendored `run()` loop is not used: [WatchSession][org.openbridge.testserver.session.WatchSession]
 * drives [receive] itself so it can tell framing errors from clean EOF. All writes are serialized.
 */
class FrameConnection(
    input: InputStream,
    output: OutputStream,
    private val frameLog: FrameLog,
    private val maxFrameBytes: Int,
    /** >0: split outbound messages larger than this into MessagePieces (vendored writer never splits). */
    private val maxPieceDataBytes: Int = 0,
    private val closer: () -> Unit,
) : WearableConnection(NO_LISTENER) {
    private var nextQueueId = 1
    private val ins = DataInputStream(BufferedInputStream(input))
    private val outs = DataOutputStream(BufferedOutputStream(output))
    private val writeLock = Any()

    /**
     * Sends one RootMessage. Normally through the vendored writer (single piece); with [maxPieceDataBytes] > 0
     * and a larger message, as consecutive pieces of one queue in the layout the vendored reader reassembles.
     * Thread-safe.
     */
    fun send(message: RootMessage) {
        synchronized(writeLock) {
            if (maxPieceDataBytes > 0 && message.serializedSize > maxPieceDataBytes) {
                FrameCodec.multiPiece(message, maxPieceDataBytes, nextQueueId++).forEach { writeMessagePiece(it) }
            } else {
                writeMessage(message)
            }
        }
    }

    /** Writes `[u32 BE len][payload]` verbatim (replay of recorded payloads). Thread-safe. */
    fun sendPayload(payload: ByteArray, note: String? = null) {
        synchronized(writeLock) {
            outs.writeInt(payload.size)
            outs.write(payload)
            outs.flush()
            frameLog.frame(Dir.TX, payload, note)
        }
    }

    /** Writes arbitrary bytes, no framing added (malformed tests). Thread-safe. */
    fun sendRaw(raw: ByteArray, note: String) {
        synchronized(writeLock) {
            outs.write(raw)
            outs.flush()
            frameLog.raw(Dir.TX, raw, note)
        }
    }

    /** Next complete inbound RootMessage (vendored reassembly). Throws on EOF / framing / proto errors. */
    fun receive(): RootMessage = readMessage()

    override fun writeMessagePiece(piece: MessagePiece) {
        val bytes = piece.toByteArray()
        outs.writeInt(bytes.size)
        outs.write(bytes)
        outs.flush()
        frameLog.frame(Dir.TX, bytes)
    }

    override fun readMessagePiece(): MessagePiece {
        val len = ins.readInt()
        if (len < 0 || len > maxFrameBytes) {
            frameLog.raw(Dir.RX, FrameCodec.lengthPrefix(len), "rejected length prefix $len (cap $maxFrameBytes)")
            throw FramingException("length prefix $len outside 0..$maxFrameBytes")
        }
        val bytes = ByteArray(len)
        ins.readFully(bytes)
        frameLog.frame(Dir.RX, bytes)
        return FrameCodec.parsePiece(bytes)
    }

    override fun close() = closer()

    private companion object {
        val NO_LISTENER = object : Listener {
            override fun onConnected(connection: WearableConnection) {}
            override fun onMessage(connection: WearableConnection, message: RootMessage) {}
            override fun onDisconnected() {}
        }
    }
}
