package org.openbridge.bridges

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Paths used by the loopback application payloads. */
public object BridgePaths {
    public const val NOTIFICATION: String = "/wearable/notification"
    public const val MEDIA: String = "/wearable/media"
    public const val MEDIA_COMMAND: String = "/wearable/media/command"
}

/** A notification snapshot obtained from Android's notification listener. */
public data class NotificationEvent(
    public val packageName: String,
    public val key: String,
    public val title: String = "",
    public val text: String = "",
    public val postTimeMillis: Long = 0L,
    public val actionTitles: List<String> = emptyList(),
    public val ongoing: Boolean = false,
    public val noClear: Boolean = false,
)

/** A media session snapshot sent to the peer. */
public data class MediaState(
    public val playing: Boolean,
    public val title: String = "",
    public val artist: String = "",
    public val album: String = "",
    public val positionMillis: Long = -1L,
    public val durationMillis: Long = -1L,
) {
    public companion object {
        public val EMPTY: MediaState = MediaState(false)
    }
}

/** Codec boundary for the pre-capture loopback format and the later stock-watch format. */
public interface BridgeCodec {
    public fun encodeNotificationPosted(uid: Int, event: NotificationEvent): ByteArray
    public fun encodeNotificationRemoved(uid: Int, key: String): ByteArray
    public fun encodeMediaState(state: MediaState): ByteArray
    public fun decodeMediaCommand(payload: ByteArray): MediaCommand?
}

public enum class MediaCommand(public val code: Int) {
    PLAY(1),
    PAUSE(2),
    NEXT(3),
    PREVIOUS(4),
    VOLUME_UP(5),
    VOLUME_DOWN(6);

    public companion object {
        public fun fromCode(code: Int): MediaCommand? = entries.firstOrNull { it.code == code }
    }
}

/**
 * DataOutputStream-compatible codec from message-catalog.md §10.
 *
 * These bytes are for OpenBridge's fake watch only. H1 must replace this implementation with the real
 * stock-watch codec without changing either bridge.
 */
public class LoopbackCodec : BridgeCodec {
    override fun encodeNotificationPosted(uid: Int, event: NotificationEvent): ByteArray =
        bytes { out ->
            out.writeByte(1)
            out.writeInt(uid)
            out.writeUTF(event.packageName)
            out.writeUTF(event.key)
            out.writeUTF(event.title)
            out.writeUTF(event.text)
            out.writeLong(event.postTimeMillis)
            out.writeInt(event.actionTitles.size)
            event.actionTitles.forEach(out::writeUTF)
        }

    override fun encodeNotificationRemoved(uid: Int, key: String): ByteArray =
        bytes { out ->
            out.writeByte(2)
            out.writeInt(uid)
            out.writeUTF(key)
        }

    override fun encodeMediaState(state: MediaState): ByteArray =
        bytes { out ->
            out.writeByte(if (state.playing) 1 else 0)
            out.writeUTF(state.title)
            out.writeUTF(state.artist)
            out.writeUTF(state.album)
            out.writeLong(state.positionMillis)
            out.writeLong(state.durationMillis)
        }

    override fun decodeMediaCommand(payload: ByteArray): MediaCommand? {
        if (payload.isEmpty()) return null
        return MediaCommand.fromCode(DataInputStream(ByteArrayInputStream(payload)).readUnsignedByte())
    }

    private fun bytes(write: (DataOutputStream) -> Unit): ByteArray =
        ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use(write)
        }.toByteArray()
}

/** Placeholder for the codec that H1 captures will define. */
public class RealWatchCodec : BridgeCodec {
    private fun unavailable(): Nothing =
        throw NotImplementedError("The stock Galaxy Watch application payload format is pending H1 captures")

    override fun encodeNotificationPosted(uid: Int, event: NotificationEvent): ByteArray = unavailable()
    override fun encodeNotificationRemoved(uid: Int, key: String): ByteArray = unavailable()
    override fun encodeMediaState(state: MediaState): ByteArray = unavailable()
    override fun decodeMediaCommand(payload: ByteArray): MediaCommand? = unavailable()
}
