package org.openbridge.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.openbridge.app.Native

/**
 * A boot and an app update both end the connection. Rust then starts the companion service again when
 * the connection setting is on.
 */
class StartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Native.resume()
        }
    }
}
