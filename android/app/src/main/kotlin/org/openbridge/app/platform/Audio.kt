package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.openbridge.app.Native
import org.openbridge.app.Platform

/** The phone's media volume and its audio outputs. */
internal object Audio {
    private const val STREAM = AudioManager.STREAM_MUSIC

    private val manager: AudioManager get() = Platform.context.getSystemService(AudioManager::class.java)

    fun describe(): String {
        val audio = manager
        return jsonObject(
            "volume" to audio.getStreamVolume(STREAM),
            "max" to audio.getStreamMaxVolume(STREAM),
            "muted" to audio.isStreamMute(STREAM),
            "dndBlocksMedia" to dndBlocksMedia(),
            "outputs" to jsonArray(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map(::describe)),
        ).toString()
    }

    fun setVolume(volume: Int) {
        val audio = manager
        audio.setStreamVolume(STREAM, volume.coerceIn(0, audio.getStreamMaxVolume(STREAM)), 0)
    }

    /** The numbers are those of the contract. Android's own have mute and unmute the other way round. */
    fun adjust(direction: Int) {
        val adjustment = when (direction) {
            -1 -> AudioManager.ADJUST_LOWER
            1 -> AudioManager.ADJUST_RAISE
            100 -> AudioManager.ADJUST_MUTE
            -100 -> AudioManager.ADJUST_UNMUTE
            else -> throw IllegalArgumentException("Unknown volume direction: $direction")
        }
        manager.adjustStreamVolume(STREAM, adjustment, 0)
    }

    private fun describe(device: AudioDeviceInfo): JSONObject = jsonObject(
        "id" to device.id,
        "type" to device.type,
        "address" to device.address,
        "name" to (bluetoothName(device) ?: device.productName?.toString()),
    )

    /** The name the user gave a Bluetooth device. The product name of the output is the phone's on some phones. */
    @SuppressLint("MissingPermission", "InlinedApi") // checked by mayConnect; the types are only compared
    private fun bluetoothName(device: AudioDeviceInfo): String? {
        val bluetooth = device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        if (!bluetooth || !mayConnect(Platform.context)) return null
        return runCatching { Bluetooth.adapter?.getRemoteDevice(device.address)?.name }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Whether Do Not Disturb silences media now, as the stock plugin reads the filter. Unknown when
     * Android does not let the app read the policy, which needs notification access.
     */
    private fun dndBlocksMedia(): Boolean? {
        val notifications = Platform.context.getSystemService(NotificationManager::class.java)
        return when (notifications.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE, NotificationManager.INTERRUPTION_FILTER_ALARMS -> true
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> try {
                notifications.notificationPolicy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA == 0
            } catch (_: SecurityException) {
                null
            }
            else -> false
        }
    }
}

/**
 * Reports the changes of the media volume and of the outputs. It listens where the stock plugin does
 * (`SMediaAudioHelper`): the broadcasts of the system for the media stream, and Android's callback for a
 * headset plugged in or out.
 */
internal object AudioReports {
    /** `AudioManager.VOLUME_CHANGED_ACTION` and its extra are hidden constants. */
    private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
    private const val VOLUME_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    private const val DEVICES_CHANGED = "android.media.STREAM_DEVICES_CHANGED_ACTION"

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                VOLUME_CHANGED ->
                    if (intent.getIntExtra(VOLUME_STREAM, -1) == AudioManager.STREAM_MUSIC) Native.audioChanged(false)
                DEVICES_CHANGED -> Native.audioChanged(true)
            }
        }
    }

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = Native.audioChanged(true)

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = Native.audioChanged(true)
    }

    fun start(context: Context) {
        val filter = IntentFilter().apply {
            addAction(VOLUME_CHANGED)
            addAction(DEVICES_CHANGED)
        }
        // Sent by the system, so a receiver for the system and this app is enough.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        context.getSystemService(AudioManager::class.java).registerAudioDeviceCallback(devices, null)
    }

    fun stop(context: Context) {
        context.unregisterReceiver(receiver)
        context.getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(devices)
    }
}
