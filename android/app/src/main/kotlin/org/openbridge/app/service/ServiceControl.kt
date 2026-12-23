package org.openbridge.app.service

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.openbridge.app.Platform

/**
 * What Rust wants of the companion service. Rust calls from any thread, and the service runs on the main
 * thread.
 *
 * A service started with startForegroundService must go to the foreground, or Android ends the process.
 * So a stop that comes before the start arrived waits for it: the service goes to the foreground first
 * and leaves then.
 */
internal object ServiceControl {
    private val main = Handler(Looper.getMainLooper())

    /** The running service, on the main thread. */
    var service: CompanionService? = null

    /** Whether Rust wants the service, by its last call. */
    @Volatile
    var wanted = false

    /** The title and the text of the service's notification. Null until Rust gave them. */
    @Volatile
    var notice: Pair<String, String>? = null
        private set

    /** Throws when Android refuses the start, such as from the background without an exemption. */
    fun start(title: String, text: String) {
        notice = title to text
        wanted = true
        try {
            ContextCompat.startForegroundService(Platform.context, Intent(Platform.context, CompanionService::class.java))
        } catch (e: RuntimeException) {
            wanted = false
            throw e
        }
    }

    fun update(title: String, text: String) {
        notice = title to text
        main.post { service?.showText() }
    }

    fun stop() {
        wanted = false
        main.post { if (!wanted) service?.leave() }
    }
}
