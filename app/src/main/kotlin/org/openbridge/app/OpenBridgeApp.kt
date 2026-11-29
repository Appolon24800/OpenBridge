package org.openbridge.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import org.openbridge.app.engine.CompanionEngine

class OpenBridgeApp : Application() {
    lateinit var engine: CompanionEngine
        private set

    override fun onCreate() {
        super.onCreate()
        engine = CompanionEngine(this)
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
