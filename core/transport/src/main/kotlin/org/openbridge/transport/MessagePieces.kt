/*
 * SPDX-FileCopyrightText: 2015, microG Project Team
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Ported from microg/Wearable WearableConnection.java (writeMessage, readMessage).
 * Modified by OpenBridge contributors, 2026: Wire 6 API; reassembly errors are reported and the offending
 * queue dropped instead of tearing down the link; outbound splitting implemented (upstream TODO).
 */

package org.openbridge.transport

import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.openbridge.transport.proto.MessagePiece
import org.openbridge.transport.proto.RootMessage
import java.util.concurrent.atomic.AtomicInteger
import java.util.LinkedHashMap

/** Shared connection-wide budget for incomplete message and asset reassemblies. */
internal class AssemblyBudget(
    private val maxBytes: Int,
    private val maxQueues: Int,
    private val onDrop: (String) -> Unit,
) {
    private data class Entry(var bytes: Int, val drop: () -> Unit)
    private val entries = LinkedHashMap<String, Entry>()
    private var bytes = 0

    fun add(id: String, amount: Int, drop: () -> Unit): Boolean {
        if (amount < 0) return false
        val callbacks = mutableListOf<Pair<String, () -> Unit>>()
        var kept = true
        synchronized(this) {
            val entry = entries.getOrPut(id) { Entry(0, drop) }
            entry.bytes += amount
            bytes += amount
            while (bytes > maxBytes || entries.size > maxQueues) {
                val oldest = entries.entries.firstOrNull() ?: break
                entries.remove(oldest.key)
                bytes -= oldest.value.bytes
                callbacks += oldest.key to oldest.value.drop
                if (oldest.key == id) kept = false
            }
        }
        callbacks.forEach { (key, callback) ->
            onDrop(key)
            callback()
        }
        return kept && synchronized(this) { entries.containsKey(id) }
    }

    fun remove(id: String) {
        synchronized(this) {
            bytes -= entries.remove(id)?.bytes ?: 0
        }
    }
}

/** Splits a [RootMessage] into encoded `MessagePiece` frame bodies. Thread-safe. */
internal class PieceEncoder(private val maxPieceDataSize: Int?) {
    private val nextQueueId = AtomicInteger(1)

    fun encode(message: RootMessage): List<ByteArray> = encodeBytes(message.encode())

    fun encodeBytes(bytes: ByteArray): List<ByteArray> {
        val digest = Digests.calculateDigest(bytes)
        if (maxPieceDataSize == null || bytes.size <= maxPieceDataSize) {
            // Upstream sends exactly this: one piece, no queueId.
            return listOf(
                MessagePiece(data_ = bytes.toByteString(), digest = digest, thisPiece = 1, totalPieces = 1).encode(),
            )
        }
        val total = (bytes.size + maxPieceDataSize - 1) / maxPieceDataSize
        val queueId = nextQueueId.getAndIncrement()
        return (0 until total).map { index ->
            val from = index * maxPieceDataSize
            val to = minOf(bytes.size, from + maxPieceDataSize)
            MessagePiece(
                data_ = bytes.toByteString(from, to - from),
                digest = digest,
                thisPiece = index + 1,
                totalPieces = total,
                queueId = queueId,
            ).encode()
        }
    }
}

/**
 * Turns frame bodies back into [RootMessage]s, reassembling multi-piece messages per `queueId`.
 * Used only from the reader thread. Every malformed input is reported through [onError] and skipped;
 * nothing here throws.
 */
internal class PieceAssembler(
    private val maxMessageSize: Int,
    private val budget: AssemblyBudget = AssemblyBudget(64 * 1024 * 1024, 64) { },
    private val onError: (ProtocolError) -> Unit,
) {
    private class Queue(val digest: String?, val totalPieces: Int) {
        val buffer = Buffer()
        var received = 0
    }

    private val queues = LinkedHashMap<Int?, Queue>()

    /** Returns the decoded message, or `null` if [frame] was malformed or only part of a message. */
    fun accept(frame: ByteArray): RootMessage? {
        val piece = try {
            MessagePiece.ADAPTER.decode(frame)
        } catch (e: Exception) {
            onError(ProtocolError(ProtocolError.Kind.MALFORMED_PIECE, "Undecodable MessagePiece (${frame.size} bytes)", e))
            return null
        }
        val data = piece.data_
        if (data == null) {
            onError(ProtocolError(ProtocolError.Kind.MALFORMED_PIECE, "MessagePiece without data", null))
            return null
        }
        val total = piece.totalPieces ?: 1
        if (total <= 1) return decodeRoot(data)
        return acceptPart(piece, data, total)
    }

    private fun acceptPart(piece: MessagePiece, data: ByteString, total: Int): RootMessage? {
        val index = piece.thisPiece
        val key = piece.queueId
        if (index == null || index < 1 || index > total) {
            queues.remove(key)
            budget.remove(queueId(key))
            onError(ProtocolError(ProtocolError.Kind.MALFORMED_PIECE, "Piece index $index outside 1..$total (queue $key)", null))
            return null
        }
        if (index == 1) {
            val abandoned = queues.remove(key)
            if (abandoned != null) {
                budget.remove(queueId(key))
                onError(
                    ProtocolError(
                        ProtocolError.Kind.INCOMPLETE_MESSAGE,
                        "Queue $key restarted before message ${abandoned.digest} was complete " +
                            "(${abandoned.received}/${abandoned.totalPieces} pieces)",
                        null,
                    ),
                )
            }
            queues[key] = Queue(piece.digest, total)
        }
        val queue = queues[key]
        if (queue == null || queue.digest != piece.digest || queue.totalPieces != total) {
            queues.remove(key)
            budget.remove(queueId(key))
            onError(ProtocolError(ProtocolError.Kind.MALFORMED_PIECE, "Piece $index/$total of queue $key without a matching first piece", null))
            return null
        }
        if (queue.received + 1 != index) {
            queues.remove(key)
            budget.remove(queueId(key))
            onError(ProtocolError(ProtocolError.Kind.MALFORMED_PIECE, "Received piece $index of queue $key, expected ${queue.received + 1}", null))
            return null
        }
        if (queue.buffer.size + data.size > maxMessageSize || !budget.add(queueId(key), data.size, { queues.remove(key) })) {
            queues.remove(key)
            budget.remove(queueId(key))
            onError(ProtocolError(ProtocolError.Kind.MESSAGE_TOO_LARGE, "Message in queue $key exceeds $maxMessageSize bytes", null))
            return null
        }
        queue.buffer.write(data)
        queue.received = index
        if (index < total) return null

        queues.remove(key)
        budget.remove(queueId(key))
        val bytes = queue.buffer.readByteString()
        val actual = Digests.calculateDigest(bytes.toByteArray())
        if (piece.digest != null && actual != piece.digest) {
            onError(ProtocolError(ProtocolError.Kind.DIGEST_MISMATCH, "Merged pieces have digest $actual, expected ${piece.digest}", null))
            return null
        }
        return decodeRoot(bytes)
    }

    private fun decodeRoot(bytes: ByteString): RootMessage? = try {
        RootMessage.ADAPTER.decode(bytes)
    } catch (e: Exception) {
        onError(ProtocolError(ProtocolError.Kind.MALFORMED_MESSAGE, "Undecodable RootMessage (${bytes.size} bytes)", e))
        null
    }

    /** Number of partially received multi-piece messages (for tests and diagnostics). */
    val pendingQueues: Int get() = queues.size

    private fun queueId(key: Int?): String = "message:${key ?: 0}"
}
