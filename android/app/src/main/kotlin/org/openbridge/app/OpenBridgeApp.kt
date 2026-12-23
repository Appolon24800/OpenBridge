package org.openbridge.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import org.openbridge.app.platform.Bluetooth
import org.openbridge.app.platform.Diagnostics
import org.openbridge.app.platform.Phone
import org.openbridge.app.platform.legacyPreferences

class OpenBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        createChannel()
        // Before Rust starts: it may call Platform at once.
        Platform.attach(this)
        // Android makes this folder only when an app opens a database through it, and Rust opens its own.
        val databases = checkNotNull(getDatabasePath("any").parentFile).apply { mkdirs() }
        Native.start(filesDir.path, databases.path, legacyPreferences(this), Phone.describe(this))
        Bluetooth.reportChanges(this)
        Diagnostics.reportEvents(this)
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_CONNECTION,
            getString(R.string.channel_connection),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.channel_connection_description) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_CONNECTION = "connection"
    }
}
