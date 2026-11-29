package org.openbridge.app.service

import android.util.Log
import org.openbridge.app.bridge.ProxyStatus
import org.openbridge.app.bridge.ProxyStatusKind
import org.openbridge.app.bridge.TransportMode
import org.openbridge.proxy.Flow15RelayEvent

/** Lifecycle surface used by [ProxyHost], with an Android implementation supplied by the service. */
interface ProxyLifecycle {
    fun start()

    fun stop()
}

/**
 * Owns the Flow15 listener for the whole connection-service lifetime.
 *
 * The factory is injected so lifecycle and mode rules can be unit tested without Bluetooth.
 */
class ProxyHost(
    private val lifecycleFactory: ((Flow15RelayEvent) -> Unit) -> ProxyLifecycle,
    private val onStatus: (ProxyStatus) -> Unit,
    private val onLog: (String, Boolean) -> Unit = { _, _ -> },
) {
    private var lifecycle: ProxyLifecycle? = null
    private var status = ProxyStatus.disabled()

    @Synchronized
    fun reconcile(mode: TransportMode, enabled: Boolean) {
        if (mode != TransportMode.REAL || !enabled) {
            stopLocked()
            return
        }
        if (lifecycle != null) return

        val created = try {
            lifecycleFactory(::onRelayEvent)
        } catch (error: Throwable) {
            failLocked(error)
            return
        }
        try {
            created.start()
            lifecycle = created
            status = ProxyStatus(ProxyStatusKind.LISTENING, activeSessions = 0, relayedBytes = 0)
            publishLocked("listening", error = false)
        } catch (error: Throwable) {
            runCatching { created.stop() }
            failLocked(error)
        }
    }

    @Synchronized
    fun stop() {
        stopLocked()
    }

    @Synchronized
    fun fail(message: String) {
        failLocked(IllegalStateException(message))
    }

    private fun stopLocked() {
        val wasRunning = lifecycle != null
        runCatching { lifecycle?.stop() }
        lifecycle = null
        if (wasRunning || status.kind != ProxyStatusKind.DISABLED) {
            status = ProxyStatus.disabled(status.relayedBytes)
            publishLocked("stopped", error = false)
        }
    }

    private fun failLocked(error: Throwable) {
        runCatching { lifecycle?.stop() }
        lifecycle = null
        status = ProxyStatus(
            kind = ProxyStatusKind.ERROR,
            error = error.message ?: error.javaClass.simpleName,
            relayedBytes = status.relayedBytes,
        )
        publishLocked("error: ${status.error}", error = true)
    }

    private fun onRelayEvent(event: Flow15RelayEvent) {
        synchronized(this) {
            if (lifecycle == null) return
            status = when (event) {
                is Flow15RelayEvent.SessionAccepted ->
                    status.copy(activeSessions = event.activeSessions)
                is Flow15RelayEvent.SessionRejected -> {
                    log("session rejected: ${event.reason}", error = true)
                    status
                }
                is Flow15RelayEvent.SessionClosed ->
                    status.copy(activeSessions = event.activeSessions)
                is Flow15RelayEvent.BytesRelayed ->
                    status.copy(relayedBytes = event.totalBytes)
            }
            when (event) {
                is Flow15RelayEvent.SessionAccepted ->
                    log("session ${event.sessionId} accepted (${event.activeSessions} active)", error = false)
                is Flow15RelayEvent.SessionClosed ->
                    log("session ${event.sessionId} closed (${event.activeSessions} active)", error = false)
                is Flow15RelayEvent.BytesRelayed -> Unit
                is Flow15RelayEvent.SessionRejected -> Unit
            }
            onStatus(status)
        }
    }

    private fun publishLocked(message: String, error: Boolean) {
        log(message, error)
        onStatus(status)
    }

    private fun log(message: String, error: Boolean) {
        runCatching {
            if (error) Log.e(TAG, message) else Log.i(TAG, message)
        }
        onLog("[$TAG] $message", error)
    }

    private companion object {
        const val TAG = "Flow15Proxy"
    }
}
