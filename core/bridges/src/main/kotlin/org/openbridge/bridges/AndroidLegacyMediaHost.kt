// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import org.openbridge.datalayer.media.LegacyApp
import org.openbridge.datalayer.media.LegacyAudioOutput
import org.openbridge.datalayer.media.LegacyCustomAction
import org.openbridge.datalayer.media.LegacyMediaControl
import org.openbridge.datalayer.media.LegacyPlayback
import org.openbridge.datalayer.media.LegacyQueue
import org.openbridge.datalayer.media.LegacyQueueItem
import org.openbridge.datalayer.media.LegacyTrack
import org.openbridge.datalayer.media.LegacyVolume
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * The phone's side of the legacy media control ([LegacyMediaControl.Host]): the volume of the stream the
 * active session plays on, the outputs the phone has, and the session itself.
 *
 * What the phone reports follows the stock plugin where it reads Android, and says so where it does not:
 * the stock plugin switches outputs with Samsung's `semSetDeviceForced` and does nothing of the kind on
 * any other phone ([selectAudioOutput]), and it lists only the outputs that are connected.
 *
 * [active] is the session [ActiveMediaSession] follows. The mapping of a snapshot to the messages is
 * pure Kotlin, so it is tested; the reads of Android are here.
 */
public class AndroidLegacyMediaHost(
    context: Context,
    private val active: () -> MediaControllerPort?,
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) : LegacyMediaControl.Host {
    private val appContext = context.applicationContext
    private val audio = appContext.getSystemService(AudioManager::class.java)
    private val bluetooth = appContext.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
    private val notifications = appContext.getSystemService(NotificationManager::class.java)
    private val packages = appContext.packageManager

    /** The volume before the watch muted the phone. The stock plugin keeps it the same way to unmute. */
    private var volumeBeforeMuted: Int = 0

    /** The last snapshot and when it was read: one request reads the session a few times. */
    private var last: Pair<MediaControllerPort, Pair<MediaState, Long>>? = null

    /** Version and icon by package name: they change only with an update of the app. */
    private val appDetails = HashMap<String, Pair<String, String>>()

    override fun volume(): LegacyVolume {
        val port = active()
        val state = port?.let(::snapshot)
        val headset = headsetConnected()
        // On the scale of the watch's dial: a Pixel has 25 steps, the dial 15 positions.
        val scale = VolumeScale(port?.maxVolume() ?: streamMaxVolume())
        return LegacyVolume(
            volume = scale.toWire(port?.volume() ?: streamVolume()),
            maxVolume = scale.wireMax,
            playbackType = state?.playbackType ?: 1,
            // As the stock plugin on a phone without One UI: two thirds of the range, shown with a headset only.
            warningVolume = if (headset) scale.wireMax * 2 / 3 else 0,
            headsetConnected = headset,
            btOutput = outputs().any { isBluetoothHeadset(it.type) },
            dndModeOn = dndBlocksMedia(),
            app = state?.let(::appOf),
        )
    }

    override fun controlVolume(command: String, value: Int): Boolean {
        val port = active()
        val max = port?.maxVolume() ?: streamMaxVolume()
        val scale = VolumeScale(max)
        try {
            when (command) {
                // The watch sends the position of its dial, on the scale of the last `volume` message.
                "0" -> {
                    val phone = scale.toPhone(value)
                    port?.setVolume(phone) ?: audio?.setStreamVolume(AudioManager.STREAM_MUSIC, phone.coerceIn(0, max), 0)
                }
                "1" -> port?.decreaseVolume() ?: audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                "2" -> port?.increaseVolume() ?: audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
                "3" -> {
                    volumeBeforeMuted = port?.volume() ?: streamVolume()
                    port?.setMuted(true) ?: audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                }
                "4" -> {
                    val restore = volumeBeforeMuted
                    volumeBeforeMuted = 0
                    port?.setMuted(false) ?: audio?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                    // Unmuting gives Android's own last index back; the watch may have known another.
                    if (restore > 0) port?.setVolume(restore)
                }
                else -> {
                    log("Unknown volume command from the watch: $command")
                    return false
                }
            }
            return true
        } catch (e: RuntimeException) {
            log("Volume command $command refused: $e")
            return false
        }
    }

    override fun audioOutputs(): List<LegacyAudioOutput> {
        val connected = outputs().filter { it.type in SUPPORTED_OUTPUT_TYPES }
        val bluetoothOutput = connected.firstOrNull { isBluetoothHeadset(it.type) }
        return connected.map { info ->
            val type = info.type
            val address = runCatching { info.address }.getOrNull().orEmpty()
            val headset = if (bluetoothOutput === info && mayReadBluetooth()) bluetoothDevice(address) else null
            LegacyAudioOutput(
                id = info.id,
                type = type,
                address = address,
                productName = headset?.let(::name).orEmpty().ifEmpty { info.productName?.toString().orEmpty() },
                // Media goes to a connected Bluetooth headset, else to the phone's speaker. Android has
                // no public call for the routed device of another app's player.
                isActive = if (bluetoothOutput != null) info === bluetoothOutput else type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                isConnected = true,
                // Android has no public battery level of a Bluetooth device.
                batteryLevel = -1,
            )
        }
    }

    /**
     * Does nothing and says so. Android lets only the system route another app's player between its
     * outputs; the stock plugin does nothing here too on a phone without One UI. The watch gets the list
     * again, with the output that did not change still marked.
     */
    override fun selectAudioOutput(type: Int, address: String): Boolean {
        log("The watch picked audio output $type $address: a phone without One UI cannot switch outputs")
        return false
    }

    override fun app(appId: String): LegacyApp? = session(appId)?.let { (_, state) -> appOf(state) }

    override fun track(appId: String): LegacyTrack? = session(appId)?.let { (_, state) -> toLegacyTrack(state, appOf(state)) }

    override fun playback(appId: String): LegacyPlayback? = session(appId)?.let { (_, state) -> toLegacyPlayback(state, appOf(state)) }

    override fun queue(appId: String): LegacyQueue? = session(appId)?.let { (port, state) -> toLegacyQueue(appOf(state), port.queue()) }

    override fun sendKey(appId: String, keyCode: Int): Boolean {
        val port = session(appId)?.first ?: return false
        port.dispatchMediaKey(keyCode)
        return true
    }

    override fun customAction(appId: String, index: Int, action: String): Boolean {
        val (port, state) = session(appId) ?: return false
        val custom = state.customActions.firstOrNull { it.action == action } ?: state.customActions.getOrNull(index) ?: return false
        port.customAction(custom.action)
        return true
    }

    /** The session the watch names, or the active one. Null when the phone has none of that app. */
    private fun session(appId: String): Pair<MediaControllerPort, MediaState>? {
        val port = active() ?: return null
        val state = snapshot(port)
        if (appId.isNotEmpty() && state.packageName != appId) return null
        return port to state
    }

    /** The port's snapshot, read again at most every [SNAPSHOT_MILLIS]: the art is encoded in it. */
    private fun snapshot(port: MediaControllerPort): MediaState {
        val now = clock()
        last?.let { (owner, cached) -> if (owner === port && now - cached.second < SNAPSHOT_MILLIS) return cached.first }
        return port.snapshot().also { state -> last = port to (state to now) }
    }

    private fun appOf(state: MediaState): LegacyApp {
        val (version, icon) = details(state.packageName)
        return toLegacyApp(state, version, icon)
    }

    private fun details(packageName: String): Pair<String, String> = appDetails.getOrPut(packageName) {
        val version = runCatching { packages.getPackageInfo(packageName, 0).versionName.orEmpty() }.getOrDefault("")
        version to appIcon(packageName)
    }

    /** The app's icon as a base64 PNG of [ICON_PIXELS] on a side, empty when it could not be drawn. */
    private fun appIcon(packageName: String): String = runCatching {
        val drawable = packages.getApplicationIcon(packageName)
        val bitmap = Bitmap.createBitmap(ICON_PIXELS, ICON_PIXELS, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, ICON_PIXELS, ICON_PIXELS)
        drawable.draw(Canvas(bitmap))
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        base64(out.toByteArray())
    }.getOrDefault("")

    private fun outputs(): List<AudioDeviceInfo> =
        runCatching { audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty().toList() }.getOrDefault(emptyList())

    /** The output types the stock plugin lists (`SMediaAudioHelper.isSupportAudioOutputDevice`) and the watch names. */
    private fun headsetConnected(): Boolean = outputs().any { it.type in HEADSET_TYPES }

    /** Whether Do Not Disturb silences media now, as the stock plugin reads the filter. */
    private fun dndBlocksMedia(): Boolean {
        val manager = notifications ?: return false
        return when (manager.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE, NotificationManager.INTERRUPTION_FILTER_ALARMS -> true
            NotificationManager.INTERRUPTION_FILTER_PRIORITY ->
                manager.notificationPolicy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA == 0
            else -> false
        }
    }

    private fun streamVolume(): Int = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0

    private fun streamMaxVolume(): Int = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0

    private fun bluetoothDevice(address: String): android.bluetooth.BluetoothDevice? =
        if (address.isEmpty()) null else runCatching { bluetooth?.getRemoteDevice(address) }.getOrNull()

    /** Whether this app may read the names of Bluetooth devices: `BLUETOOTH_CONNECT` from Android 12, granted at install before. */
    private fun mayReadBluetooth(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** The device's name, or null when it has none. */
    @SuppressLint("MissingPermission") // checked by mayReadBluetooth before this is called
    private fun name(device: android.bluetooth.BluetoothDevice): String? = runCatching { device.name }.getOrNull()

    private companion object {
        const val SNAPSHOT_MILLIS: Long = 200L

        /** A Bluetooth device that plays media: A2DP, or LE Audio from API 31. `TYPE_BLE_HEADSET` is only a number here. */
        @SuppressLint("InlinedApi")
        fun isBluetoothHeadset(type: Int): Boolean =
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLE_HEADSET

        /** The stock plugin draws an icon of 36 pixels; the watch scales what it gets to 36. */
        const val ICON_PIXELS: Int = 72

        /** `TYPE_BLE_HEADSET` is a constant of API 31; it is only a number here, and the device lists it from API 31. */
        @SuppressLint("InlinedApi")
        val SUPPORTED_OUTPUT_TYPES: Set<Int> = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
        )

        /** The types the stock plugin counts as a headset for its loudness warning. */
        @SuppressLint("InlinedApi")
        val HEADSET_TYPES: Set<Int> = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
        )
    }
}

/** The app behind a session, as the legacy messages name it. */
public fun toLegacyApp(state: MediaState, version: String = "", icon: String = ""): LegacyApp =
    LegacyApp(appId = state.packageName, appTitle = state.applicationLabel, appVersion = version, icon = icon)

/** The `mediametadata` message: what the session plays. The art is the same JPEG the adaptive bridge sends, as base64. */
public fun toLegacyTrack(state: MediaState, app: LegacyApp): LegacyTrack = LegacyTrack(
    app = app,
    mediaId = state.mediaId,
    title = state.title,
    artist = state.artist,
    album = state.album,
    durationMillis = state.durationMillis.coerceAtLeast(0L),
    albumArt = state.artwork?.let(::base64).orEmpty(),
)

/** The `playbackstate` message: how the session plays. A custom action goes with an empty icon, because the watch drops one whose icon is missing. */
public fun toLegacyPlayback(state: MediaState, app: LegacyApp): LegacyPlayback = LegacyPlayback(
    app = app,
    state = state.playbackState,
    positionMillis = state.positionMillis.coerceAtLeast(0L),
    actions = state.actions,
    speed = state.speed,
    queueItemId = state.queueItemId,
    reserveSlotPrev = state.reserveSlotPrevious,
    reserveSlotNext = state.reserveSlotNext,
    customActions = state.customActions.mapIndexed { index, action ->
        LegacyCustomAction(index = index, name = action.name, action = action.action, showOnWear = action.showOnWear.orEmpty(), iconId = 0, icon = "")
    },
)

/** The `queue` message. */
public fun toLegacyQueue(app: LegacyApp, items: List<QueueItemInfo>): LegacyQueue = LegacyQueue(
    app = app,
    title = "",
    items = items.map { LegacyQueueItem(it.id, it.mediaId, it.title, it.subtitle, it.description, it.mediaUri) },
)

private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
