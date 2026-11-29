// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.media

import org.openbridge.datalayer.json.Json
import org.openbridge.datalayer.json.Jsons
import org.openbridge.datalayer.json.Jsons.arr
import org.openbridge.datalayer.json.Jsons.bool
import org.openbridge.datalayer.json.Jsons.num
import org.openbridge.datalayer.json.Jsons.obj
import org.openbridge.datalayer.json.Jsons.str

/**
 * The app behind a session, as every message of the legacy media control names it (`SMediaAppData`).
 * [icon] is a base64 PNG, empty for none.
 */
public data class LegacyApp(
    val appId: String,
    val appTitle: String = "",
    val appVersion: String = "",
    val icon: String = "",
)

/** What the `volume` message carries (`SMediaVolumeData`). */
public data class LegacyVolume(
    val volume: Int,
    val maxVolume: Int,
    /** `PlaybackInfo.getPlaybackType()` of the active session: 1 for the phone, 2 when it plays to a remote group. */
    val playbackType: Int = 1,
    /** The level above which the watch shows its loudness warning. The stock plugin sends two thirds of [maxVolume] on a phone without One UI; the watch shows it only while a headset is connected. */
    val warningVolume: Int = 0,
    val headsetConnected: Boolean = false,
    val btOutput: Boolean = false,
    val dndModeOn: Boolean = false,
    val muteAllSoundsOn: Boolean = false,
    val app: LegacyApp? = null,
)

/** One item the player plays (`SMediaMetaData`). [albumArt] is a base64 JPEG, empty for none. */
public data class LegacyTrack(
    val app: LegacyApp,
    val mediaId: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMillis: Long = 0,
    val albumArt: String = "",
)

/** A custom action of the player (`SMediaCustomActionData`). [icon] is a base64 image; the watch drops an action whose icon is missing, so it is at least an empty string. */
public data class LegacyCustomAction(
    val index: Int,
    val name: String,
    val action: String,
    /** "1" or "0" when the player said whether the watch shows it, else empty. */
    val showOnWear: String = "",
    val iconId: Int = 0,
    val icon: String = "",
)

/** What the `playbackstate` message carries (`SMediaStateData`). [state] and [actions] are those of `android.media.session.PlaybackState`. */
public data class LegacyPlayback(
    val app: LegacyApp,
    val state: Int = 0,
    val positionMillis: Long = 0,
    val actions: Long = 0,
    val speed: Float = 1f,
    val queueItemId: Long = -1,
    val reserveSlotPrev: Boolean = false,
    val reserveSlotNext: Boolean = false,
    val customActions: List<LegacyCustomAction> = emptyList(),
)

public data class LegacyQueueItem(
    val queueItemId: Long,
    val mediaId: String = "",
    val title: String = "",
    val subtitle: String = "",
    val description: String = "",
    val mediaUri: String = "",
)

/** What the `queue` message carries (`SMediaQueueData`). The stock sends the first 1000 items. */
public data class LegacyQueue(val app: LegacyApp, val title: String = "", val items: List<LegacyQueueItem> = emptyList())

/**
 * One place the phone can play on (`SMediaAudioOutputData`). [type] is `AudioDeviceInfo.getType()`:
 * 2 the phone's speaker, 3 a wired headset, 8 a Bluetooth A2DP device, 22 a USB headset, 26 a BLE headset.
 * The watch names 2, 3 and 22 "Phone" and shows [productName] for the others.
 */
public data class LegacyAudioOutput(
    val id: Int,
    val type: Int,
    val address: String = "",
    val productName: String = "",
    val isActive: Boolean = false,
    val isConnected: Boolean = true,
    /** 0 to 100, or -1 when unknown. */
    val batteryLevel: Int = -1,
)

/**
 * The JSON of the legacy media control: Samsung's `com.samsung.android.companionapps.mediacontrol`
 * (docs/samsung/media-bridge.md, section 5) on the phone and `U0`/`V0` of the watch's media controller.
 *
 * Every message is `{msgId, msgType, result, reason, deviceId, data}`. `msgType` is "0" get, "1" set,
 * "2" exchange, "3" response and "4" notify. The stock phone writes its values as strings and removes a
 * member whose value is null; this follows both, so the watch's reader sees what it was built for.
 */
internal object LegacyMessages {
    /** The path prefix the watch's listener is registered for. Replies go under it too. */
    const val ROOT: String = "/w_apps_media_controller/"

    const val GET: String = "0"
    const val SET: String = "1"
    const val RESPONSE: String = "3"
    const val NOTIFY: String = "4"

    const val REQUEST_DATA: String = "request_data"
    const val AUDIO_OUTPUT: String = "audio_output"
    const val ONEUI_VERSION: String = "oneui_version"
    const val PLAYBACK_STATE: String = "playbackstate"
    const val VOLUME: String = "volume"
    const val CONTROL_VOLUME: String = "control_volume"
    const val MEDIA_METADATA: String = "mediametadata"
    const val QUEUE: String = "queue"
    const val REMOTE_ACTION: String = "remote_action"
    const val CUSTOM_ACTION: String = "custom_action"
    const val BLOCK_LIST: String = "block_list"
    const val REMOTE_CONTROL: String = "remote_control"
    const val MEDIA_APP: String = "media_app"
    const val APP_RESPONSE: String = "app_response"

    const val RESULT_OK: String = "0"
    const val REASON_NONE: String = "0"

    const val WATCH_ON: String = "on"
    const val WATCH_AOD: String = "aod"
    const val WATCH_OFF: String = "off"

    /** A message as it arrived. [data] is empty when the message has none. */
    data class Message(val msgId: String, val msgType: String, val deviceId: String, val result: String?, val reason: String?, val data: Json.Obj)

    /** Reads one message. Null when it is not JSON, or has no `msgId`, `msgType` or `deviceId`: the stock plugin drops those too. */
    fun decode(bytes: ByteArray): Message? {
        val root = Jsons.parse(bytes.toString(Charsets.UTF_8)).obj() ?: return null
        val msgId = root.str("msgId")?.takeIf { it.isNotEmpty() } ?: return null
        val msgType = root.str("msgType") ?: return null
        val deviceId = root.str("deviceId")?.takeIf { it.isNotEmpty() } ?: return null
        return Message(msgId, msgType, deviceId, root.str("result"), root.str("reason"), root.obj("data") ?: Json.Obj(emptyMap()))
    }

    /** The bytes of a message from this phone. */
    fun encode(msgId: String, msgType: String, deviceId: String, data: Json.Obj? = null, result: String = RESULT_OK, reason: String = REASON_NONE): ByteArray =
        Jsons.write(
            obj(
                "msgId" to str(msgId),
                "msgType" to str(msgType),
                "result" to str(result),
                "reason" to str(reason),
                "deviceId" to str(deviceId),
                "data" to (data ?: Json.Obj(emptyMap())),
            ),
        ).toByteArray(Charsets.UTF_8)

    fun volume(volume: LegacyVolume): Json.Obj = obj(
        "appId" to volume.app?.let { str(it.appId) },
        "appTitle" to volume.app?.let { str(it.appTitle) },
        "appVersion" to volume.app?.let { str(it.appVersion) },
        "playbackType" to str(volume.playbackType),
        "volume" to str(volume.volume),
        "headsetConnected" to str(if (volume.headsetConnected) "1" else "0"),
        "btOutput" to str(if (volume.btOutput) "1" else "0"),
        "maxVolume" to str(volume.maxVolume),
        "warningVolume" to str(volume.warningVolume),
        "dndModeOn" to str(if (volume.dndModeOn) "1" else "0"),
        "muteAllSoundsOn" to str(if (volume.muteAllSoundsOn) "1" else "0"),
    )

    fun playback(playback: LegacyPlayback?): Json.Obj {
        val app = playback?.app
        return obj(
            "appId" to str(app?.appId.orEmpty()),
            "appTitle" to str(app?.appTitle.orEmpty()),
            "appVersion" to str(app?.appVersion.orEmpty()),
            "queueItemId" to str(playback?.queueItemId ?: -1L),
            "state" to str(playback?.state ?: 0),
            "position" to str(playback?.positionMillis ?: 0L),
            "actions" to str(playback?.actions ?: 0L),
            "speed" to str(playback?.speed ?: 1f),
            "reserveSlotPrev" to str(if (playback?.reserveSlotPrev == true) "1" else "0"),
            "reserveSlotNext" to str(if (playback?.reserveSlotNext == true) "1" else "0"),
            "customActions" to arr(playback?.customActions.orEmpty().map { action ->
                obj(
                    "index" to str(action.index),
                    "name" to str(action.name),
                    "action" to str(action.action),
                    "showOnWear" to str(action.showOnWear),
                    "iconId" to str(action.iconId),
                    "icon" to str(action.icon),
                )
            }),
        )
    }

    fun track(track: LegacyTrack?): Json.Obj {
        val app = track?.app
        return obj(
            "appId" to str(app?.appId.orEmpty()),
            "appTitle" to str(app?.appTitle.orEmpty()),
            "appVersion" to str(app?.appVersion.orEmpty()),
            "mediaId" to str(track?.mediaId.orEmpty()),
            "title" to str(track?.title.orEmpty()),
            "artist" to str(track?.artist.orEmpty()),
            "album" to str(track?.album.orEmpty()),
            "duration" to str(track?.durationMillis ?: 0L),
            "albumArt" to str(track?.albumArt.orEmpty()),
        )
    }

    fun app(app: LegacyApp?): Json.Obj = obj(
        "appId" to app?.let { str(it.appId) },
        "appTitle" to app?.let { str(it.appTitle) },
        "appVersion" to app?.let { str(it.appVersion) },
        "appIcon" to app?.let { str(it.icon) },
    )

    fun queue(queue: LegacyQueue?): Json.Obj {
        val app = queue?.app
        return obj(
            "appId" to str(app?.appId.orEmpty()),
            "appTitle" to str(app?.appTitle.orEmpty()),
            "appVersion" to str(app?.appVersion.orEmpty()),
            "queueTitle" to str(queue?.title.orEmpty()),
            "queueCount" to str(queue?.items?.size ?: 0),
            "queue" to arr(queue?.items.orEmpty().take(1000).map { item ->
                obj(
                    "queueItemId" to str(item.queueItemId),
                    "mediaId" to str(item.mediaId),
                    "title" to str(item.title),
                    "subtitle" to str(item.subtitle),
                    "description" to str(item.description),
                    "mediaUri" to str(item.mediaUri),
                )
            }),
        )
    }

    /**
     * `app_response` for a command the watch is waiting on. The stock plugin sends "0" (no answer from the
     * app) for every player that is not one of Samsung's, six seconds later; the watch goes on at once on
     * "0" and otherwise waits five seconds. So "0" is sent here too, as soon as the key was dispatched.
     */
    fun appResponse(appId: String): Json.Obj = obj("appId" to str(appId), "response" to str("0"))

    fun audioOutputs(outputs: List<LegacyAudioOutput>): Json.Obj = obj(
        "audioOutputs" to arr(outputs.map { output ->
            obj(
                "id" to num(output.id),
                "type" to num(output.type),
                "address" to str(output.address),
                "isActive" to bool(output.isActive),
                "productName" to str(output.productName),
                "isAudioOutputConnected" to bool(output.isConnected),
                "bluetoothDeviceBatteryLevel" to num(output.batteryLevel),
            )
        }),
    )

    fun oneUiVersion(version: String): Json.Obj = obj("oneUIVersion" to str(version))

    private fun str(value: Int): Json.Str = str(value.toString())

    private fun str(value: Long): Json.Str = str(value.toString())

    private fun str(value: Float): Json.Str = str(value.toString())
}
