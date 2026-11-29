package org.openbridge.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.openbridge.app.engine.engine

/**
 * Starts the companion service after a boot and after an app update. Both end the connection; the
 * service then connects again by itself when the connection setting is on (docs/redesign/plan.md,
 * stage 1). The check runs here, so the service is not started at all when the setting is off.
 */
class StartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            context.engine.startIfEnabled()
        }
    }
}
