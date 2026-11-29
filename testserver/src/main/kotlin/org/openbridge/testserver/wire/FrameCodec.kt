package org.openbridge.testserver.wire

import com.squareup.wire.Message
import com.squareup.wire.Wire
import okio.ByteString
import org.microg.wearable.WearableConnection
import org.microg.wearable.proto.MessagePiece
import org.microg.wearable.proto.RootMessage
import java.nio.ByteBuffer

/**
 * Frame-level helpers built on the vendored microg/Wearable codec.
 *
 * Wire format produced by the vendored library (SocketWearableConnection.writeMessagePiece +
 * WearableConnection.writeMessage):
 *
 * ```
 * [u32 big-endian N][N bytes: MessagePiece{data=<RootMessage bytes>, digest=SHA1-b64url(data), thisPiece, totalPieces, queueId?}]
 * ```
 *
 * NOTE: docs/protocol/message-catalog.md §3.1 F9 infers the frame payload is a bare RootMessage. The vendored
 * library (the code the phone app is ported from) wraps it in a MessagePiece. We follow the library; what the
 * stock watch does is UNKNOWN until captures exist (listed in status/S1.3.md).
 */
object FrameCodec {
    private val wire = Wire()

    /** The single-piece MessagePiece the vendored `WearableConnection.writeMessage` builds for [message]. */
    fun singlePiece(message: RootMessage): MessagePiece = pieceFor(message.toByteArray(), 1, 1, null)

    /** A MessagePiece around arbitrary bytes, digest computed with the vendored `calculateDigest`. */
    fun pieceFor(
        data: ByteArray,
        thisPiece: Int?,
        totalPieces: Int?,
        queueId: Int?,
        digest: String? = WearableConnection.calculateDigest(data),
    ): MessagePiece = MessagePiece.Builder()
        .data(ByteString.of(*data))
        .digest(digest)
        .thisPiece(thisPiece)
        .totalPieces(totalPieces)
        .queueId(queueId)
        .build()

    /**
     * Splits [message] into [pieceSize]-byte MessagePieces sharing one digest (of the whole message) and
     * [queueId] — the layout the vendored reader reassembles (WearableConnection.readMessage). The vendored
     * writer never splits ("TODO: cut in pieces"); used for --max-piece-bytes, tests and malformed cases.
     */
    fun multiPiece(message: RootMessage, pieceSize: Int, queueId: Int, digestOverride: String? = null): List<MessagePiece> {
        require(pieceSize > 0)
        val bytes = message.toByteArray()
        val digest = digestOverride ?: WearableConnection.calculateDigest(bytes)
        val chunks = bytes.toList().chunked(pieceSize).map { it.toByteArray() }
        return chunks.mapIndexed { i, chunk -> pieceFor(chunk, i + 1, chunks.size, queueId, digest) }
    }

    /** `[u32 BE length][payload]`. */
    fun lengthPrefixed(payload: ByteArray): ByteArray =
        ByteBuffer.allocate(4 + payload.size).putInt(payload.size).put(payload).array()

    /** Raw 4-byte big-endian length prefix (any int, including invalid ones for malformed tests). */
    fun lengthPrefix(length: Int): ByteArray = ByteBuffer.allocate(4).putInt(length).array()

    /** Full frame for [message], byte-identical to what the vendored writer emits. */
    fun encodeFrame(message: RootMessage): ByteArray = lengthPrefixed(singlePiece(message).toByteArray())

    fun parsePiece(payload: ByteArray): MessagePiece = wire.parseFrom(payload, MessagePiece::class.java)

    fun parseRoot(bytes: ByteArray): RootMessage = wire.parseFrom(bytes, RootMessage::class.java)

    fun <T : Message> parse(bytes: ByteArray, type: Class<T>): T = wire.parseFrom(bytes, type)

    /**
     * Human-readable decode of one frame payload (the bytes after the length prefix): the MessagePiece
     * header and, for single-piece frames, the RootMessage inside. Never throws.
     */
    fun describePayload(payload: ByteArray, annotate: (RootMessage) -> String? = { null }): String {
        val piece = try {
            parsePiece(payload)
        } catch (e: Exception) {
            return "<not a MessagePiece: ${e.javaClass.simpleName}: ${e.message}>"
        }
        val header = "MessagePiece{piece=${piece.thisPiece}/${piece.totalPieces}" +
            (piece.queueId?.let { ", queueId=$it" } ?: "") +
            ", digest=${piece.digest}, data=${piece.data?.size() ?: "null"}B}"
        val data = piece.data ?: return "$header <no data>"
        if (piece.totalPieces != 1) return "$header (fragment; reassembled message logged separately)"
        return try {
            val root = parseRoot(data.toByteArray())
            val extra = annotate(root)
            "$header > ${ProtoDescriber.describe(root)}" + (extra?.let { " :: $it" } ?: "")
        } catch (e: Exception) {
            "$header > <undecodable RootMessage: ${e.javaClass.simpleName}: ${e.message}>"
        }
    }
}
