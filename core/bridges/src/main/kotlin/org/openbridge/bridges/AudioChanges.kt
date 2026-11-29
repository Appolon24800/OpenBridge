// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Tells when the phone's media volume changes and when its outputs change: the two things the watch's
 * media controller asked to be told (docs/samsung/media-bridge.md, section 5).
 *
 * It listens where the stock plugin listens (`SMediaAudioHelper`): the system's volume and device
 * broadcasts for the media stream, and Android's own device callback for a headset plugged in or out.
 * [onChanged] gets true when the outputs may have changed and false for a volume change. It runs on
 * the main thread.
 */
public class AudioChanges(context: Context, private val onChanged: (outputsChanged: Boolean) -> Unit) {
    private val appContext = context.applicationContext
    private val audio = appContext.getSystemService(AudioManager::class.java)
    private var receiver: BroadcastReceiver? = null
    private var devices: AudioDeviceCallback? = null

    public fun start() {
        if (receiver != null) return
        val listener = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    VOLUME_CHANGED -> if (intent.getIntExtra(VOLUME_STREAM, -1) == AudioManager.STREAM_MUSIC) onChanged(false)
                    DEVICES_CHANGED -> onChanged(true)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(VOLUME_CHANGED)
            addAction(DEVICES_CHANGED)
        }
        // Sent by the system, so a receiver for the system and this app is enough.
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(listener, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(listener, filter)
            }
        }
        receiver = listener
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                onChanged(true)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                onChanged(true)
            }
        }
        devices = callback
        audio?.registerAudioDeviceCallback(callback, null)
    }

    public fun stop() {
        receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        receiver = null
        devices?.let { audio?.unregisterAudioDeviceCallback(it) }
        devices = null
    }

    private companion object {
        /** `AudioManager.VOLUME_CHANGED_ACTION`, a hidden constant: the stream is in `EXTRA_VOLUME_STREAM_TYPE`. */
        const val VOLUME_CHANGED: String = "android.media.VOLUME_CHANGED_ACTION"
        const val VOLUME_STREAM: String = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        const val DEVICES_CHANGED: String = "android.media.STREAM_DEVICES_CHANGED_ACTION"
    }
}
