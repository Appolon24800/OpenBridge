package org.openbridge.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import org.openbridge.app.bridge.BridgeController

class OpenBridgeApp : Application() {
    lateinit var controller: BridgeController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = BridgeController(this)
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

val android.content.Context.bridge: BridgeController
    get() = (applicationContext as OpenBridgeApp).controller
