// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

/**
 * The media bridge messages, Samsung's "adaptive media bridging" (docs/samsung/media-bridge.md).
 *
 * The wire format was recovered on 2026-11-29 from the stock phone plugin (Wear Companion SDK,
 * `AbstractC1388oS`: `C0723d` is the watch's request, `VT` the phone's update) and from the watch's
 * media app, which keeps the field names (`analysis/watch/jadx/WearMediaSessions/sources/A3`: `a1`,
 * `C0002a0`, `C0015h`, `P`). The golden vectors are the three messages of the stock capture of
 * 2026-11-27.
 */

/** What the phone's player can do. The watch shows its buttons from these. */
public data class PlayerCommands(
    val playPause: Boolean = false,
    val seekInCurrentMediaItem: Boolean = false,
    val seekToPreviousMediaItem: Boolean = false,
    val seekToPrevious: Boolean = false,
    val seekToNextMediaItem: Boolean = false,
    val seekToNext: Boolean = false,
    val seekBack: Boolean = false,
    val seekForward: Boolean = false,
    val setDeviceVolume: Boolean = false,
    val adjustDeviceVolume: Boolean = false,
)

/** The volume of the stream the session plays on, on the phone. */
public data class DeviceVolume(val min: Int, val max: Int, val volume: Int, val muted: Boolean)

/**
 * The metadata of the item. [artwork] is the key of the album art in [MediaStateUpdate.assets]: letters and
 * digits, as the watch also uses it as the last path segment of a content URI.
 */
public data class MediaMetadata(
    val title: String? = null,
    val artist: String? = null,
    val durationMillis: Long? = null,
    val artwork: String? = null,
)

/**
 * One item of the queue of a session. [artwork] is a key of [MediaStateUpdate.assets], as for the current item.
 * [seekable]: the player can start playback at this item. [placeholder]: the item is not resolved yet.
 */
public data class QueueItem(
    val title: String? = null,
    val subtitle: String? = null,
    val description: String? = null,
    val artist: String? = null,
    val durationMillis: Long? = null,
    val artwork: String? = null,
    val mediaUri: String? = null,
    val seekable: Boolean = true,
    val placeholder: Boolean = false,
)

/**
 * One media session of the phone, as the watch shows it (`C0015h`). [applicationIcon] is a key of [MediaStateUpdate.assets].
 *
 * The watch shows the queue as a list only when [currentMediaItemIndex] is set and lies inside [queue]
 * (`p081j2.E.o` of its media app); otherwise it shows the current item alone.
 */
public data class MediaSessionInfo(
    val sessionId: String,
    val packageName: String,
    val applicationLabel: String? = null,
    val volume: DeviceVolume? = null,
    /** The player has media and is playing or paused. */
    val playWhenReady: Boolean = false,
    /** 0 unspecified, 1 idle, 2 buffering, 3 ready, 4 ended (`zzwr`). */
    val playbackState: Int = 0,
    val positionMillis: Long? = null,
    val speed: Float? = null,
    val metadata: MediaMetadata? = null,
    val playerCommands: PlayerCommands? = null,
    val mediaNotificationActive: Boolean? = null,
    val isPlaying: Boolean? = null,
    val applicationIcon: String? = null,
    /** The position of the current item in [queue]. */
    val currentMediaItemIndex: Int? = null,
    val queue: List<QueueItem> = emptyList(),
)

/** What the watch asks the phone's player to do (the oneof `P`). */
public sealed interface MediaCommand {
    /** `play` true starts or resumes, false pauses. */
    public data class Play(val play: Boolean) : MediaCommand
    public data object SeekToNext : MediaCommand
    public data object SeekToPrevious : MediaCommand
    public data class SeekToPosition(val positionMillis: Long) : MediaCommand
    public data object SeekForward : MediaCommand
    public data object SeekBack : MediaCommand
    public data class SetDeviceVolume(val volume: Int) : MediaCommand
    public data object IncreaseDeviceVolume : MediaCommand
    public data object DecreaseDeviceVolume : MediaCommand
    public data class SetDeviceMuted(val muted: Boolean) : MediaCommand
    public data class CustomAction(val action: String) : MediaCommand
    public data class SeekToItem(val itemIndex: Int) : MediaCommand
    public data class Unknown(val fieldNumber: Int) : MediaCommand
}

/** The commands for one session. A null [sessionId] means the session the watch shows. */
public data class SessionCommands(val sessionId: String?, val commands: List<MediaCommand>)

/** The commands the watch sends (`IT`, `S`). [requestToken] is echoed back as the last command token. */
public data class CommandRequest(val requestToken: String?, val sessions: List<SessionCommands>)

/** The watch subscribes to the phone's media state (`ZU`, `U0`). Every update carries its token. [stateLost]: the watch lost its state and asks for all of it. */
public data class SubscriptionRequest(val requestToken: String, val names: List<String>, val stateLost: Boolean = false)

/** The watch's request on `/adaptive_media_bridging/rpc/watch_request`. One of the two parts is set. */
public data class WatchRequest(val commands: CommandRequest?, val subscription: SubscriptionRequest?)

/**
 * The phone's update on `/adaptive_media_bridging/rpc/media_update` (`VT`, `C0002a0`).
 *
 * [assets] are images by key, for the keys the sessions name ([MediaMetadata.artwork],
 * [MediaSessionInfo.applicationIcon]). The watch keeps them by key and looks up what a session names, so an
 * image goes with the first update that names it and need not go again on that connection.
 */
public data class MediaStateUpdate(
    val activeSubscriptionRequestToken: String? = null,
    val sessions: List<MediaSessionInfo> = emptyList(),
    /** Set when the phone lost the state of the earlier subscription. */
    val stateLost: Boolean? = null,
    val lastCommandRequestToken: String? = null,
    val assets: Map<String, ByteArray> = emptyMap(),
)

public object MediaMessages {
    public const val PATH_WATCH_REQUEST: String = "/adaptive_media_bridging/rpc/watch_request"
    public const val PATH_MEDIA_UPDATE: String = "/adaptive_media_bridging/rpc/media_update"

    /** The capability by which the watch finds the phone that answers these paths. */
    public const val CAPABILITY: String = "adaptive_media_bridging"

    /** The playback states of [MediaSessionInfo.playbackState]. */
    public const val STATE_UNSPECIFIED: Int = 0
    public const val STATE_IDLE: Int = 1
    public const val STATE_BUFFERING: Int = 2
    public const val STATE_READY: Int = 3
    public const val STATE_ENDED: Int = 4

    /** Decodes a `watch_request`. Null when the bytes are not a message of this protocol. */
    public fun decodeWatchRequest(bytes: ByteArray): WatchRequest? {
        var commands: CommandRequest? = null
        var subscription: SubscriptionRequest? = null
        for (field in fields(bytes)) {
            when (field.number) {
                1 -> commands = decodeCommandRequest(field.bytes)
                2 -> subscription = decodeSubscriptionRequest(field.bytes)
            }
        }
        if (commands == null && subscription == null) return null
        return WatchRequest(commands, subscription)
    }

    private fun decodeCommandRequest(bytes: ByteArray): CommandRequest {
        var token: String? = null
        val sessions = ArrayList<SessionCommands>()
        for (field in fields(bytes)) {
            when (field.number) {
                1 -> fields(field.bytes).let { inner ->
                    var sessionId: String? = null
                    val commands = ArrayList<MediaCommand>()
                    for (f in inner) {
                        when (f.number) {
                            1 -> sessionId = f.bytes.toString(Charsets.UTF_8)
                            2 -> decodeCommand(f.bytes)?.let { commands += it }
                        }
                    }
                    sessions += SessionCommands(sessionId, commands)
                }
                2 -> token = field.bytes.toString(Charsets.UTF_8)
            }
        }
        return CommandRequest(token, sessions)
    }

    /** The oneof `P`: the first field is the command. */
    public fun decodeCommand(bytes: ByteArray): MediaCommand? {
        val field = fields(bytes).firstOrNull() ?: return null
        return when (field.number) {
            1 -> MediaCommand.Play(field.bytes.firstVarint(1) != 0L)
            2 -> MediaCommand.SeekToNext
            3 -> MediaCommand.SeekToPrevious
            4 -> inner(field.bytes, 1)?.let { MediaCommand.SeekToPosition(SecondsNanos.decode(it).toMillis()) } ?: MediaCommand.Unknown(4)
            5 -> MediaCommand.SeekForward
            6 -> MediaCommand.SeekBack
            7 -> MediaCommand.SetDeviceVolume(field.bytes.firstVarint(1).toInt())
            8 -> MediaCommand.IncreaseDeviceVolume
            9 -> MediaCommand.DecreaseDeviceVolume
            10 -> MediaCommand.SetDeviceMuted(field.bytes.firstVarint(1) != 0L)
            11 -> inner(field.bytes, 1)?.let { MediaCommand.CustomAction(it.toString(Charsets.UTF_8)) } ?: MediaCommand.Unknown(11)
            12 -> MediaCommand.SeekToItem(field.bytes.firstVarint(1).toInt())
            else -> MediaCommand.Unknown(field.number)
        }
    }

    private fun decodeSubscriptionRequest(bytes: ByteArray): SubscriptionRequest {
        var token = ""
        var stateLost = false
        val names = ArrayList<String>()
        for (field in fields(bytes)) {
            when (field.number) {
                1 -> token = field.bytes.toString(Charsets.UTF_8)
                2 -> inner(field.bytes, 1)?.let { names += it.toString(Charsets.UTF_8) }
                // Options { 1: bool stateLost_ }
                3 -> stateLost = fields(field.bytes).any { it.number == 1 && it.varint != 0L }
            }
        }
        return SubscriptionRequest(token, names, stateLost)
    }

    /** Encodes a `media_update`. */
    public fun encodeMediaUpdate(update: MediaStateUpdate): ByteArray = ProtoWriter().apply {
        update.activeSubscriptionRequestToken?.let { string(1, it) }
        // The list is written even when empty: "no session" is a state, as the stock update shows.
        message(2) { for (session in update.sessions) message(1) { encodeSession(this, session) } }
        // mediaAssets_: one map entry per image, in key order so the same update encodes the same bytes.
        for ((key, image) in update.assets.toSortedMap()) message(3) { string(1, key); bytes(2, image) }
        update.stateLost?.let { message(4) { bool(1, it) } }
        update.lastCommandRequestToken?.let { string(5, it) }
    }.build()

    /** Encodes one session (`C0015h`) into [writer]. Null fields are left out. */
    internal fun encodeSession(writer: ProtoWriter, session: MediaSessionInfo) {
        with(writer) {
            string(1, session.sessionId)
            string(2, session.packageName)
            session.applicationLabel?.let { string(4, it) }
            session.applicationIcon?.let { string(5, it) }
            session.volume?.let { v ->
                message(7) {
                    varint(1, v.min.toLong())
                    varint(2, v.max.toLong())
                    varint(3, v.volume.toLong())
                    bool(4, v.muted)
                }
            }
            bool(8, session.playWhenReady)
            varint(9, session.playbackState.toLong())
            session.positionMillis?.let { message(10) { message(1) { SecondsNanos.ofMillis(it).encode(this) } } }
            session.speed?.let { float(11, it) }
            session.metadata?.let { m ->
                message(13) {
                    m.title?.let { string(1, it) }
                    m.artist?.let { string(4, it) }
                    m.durationMillis?.let { message(5) { SecondsNanos.ofMillis(it).encode(this) } }
                    m.artwork?.let { string(6, it) }
                }
            }
            // The queue and its current item go together: the watch reads a list only from an index inside it.
            if (session.currentMediaItemIndex != null && session.currentMediaItemIndex in session.queue.indices) {
                varint(12, session.currentMediaItemIndex.toLong())
                message(14) {
                    for (item in session.queue) message(1) {
                        bool(1, item.seekable)
                        bool(2, item.placeholder)
                        message(3) {
                            item.title?.let { string(1, it) }
                            item.subtitle?.let { string(2, it) }
                            item.description?.let { string(3, it) }
                            item.artist?.let { string(4, it) }
                            item.durationMillis?.let { message(5) { SecondsNanos.ofMillis(it).encode(this) } }
                            item.artwork?.let { string(6, it) }
                            item.mediaUri?.let { string(8, it) }
                        }
                    }
                }
            }
            session.playerCommands?.let { c ->
                message(16) {
                    bool(1, c.playPause)
                    bool(2, c.seekInCurrentMediaItem)
                    bool(3, c.seekToPreviousMediaItem)
                    bool(4, c.seekToPrevious)
                    bool(5, c.seekToNextMediaItem)
                    bool(6, c.seekToNext)
                    bool(7, c.seekBack)
                    bool(8, c.seekForward)
                    bool(9, c.setDeviceVolume)
                    bool(10, c.adjustDeviceVolume)
                }
            }
            session.mediaNotificationActive?.let { bool(19, it) }
            session.isPlaying?.let { bool(23, it) }
        }
    }

    /** The bytes of length-delimited field [number] of [source], or null. */
    private fun inner(source: ByteArray, number: Int): ByteArray? = fields(source).firstOrNull { it.number == number }?.bytes

    private fun fields(bytes: ByteArray): List<ProtoField> = try {
        ProtoReader.read(bytes)
    } catch (e: IllegalArgumentException) {
        emptyList()
    }

    private fun ByteArray.firstVarint(number: Int): Long = fields(this).firstOrNull { it.number == number }?.varint ?: 0L
}
