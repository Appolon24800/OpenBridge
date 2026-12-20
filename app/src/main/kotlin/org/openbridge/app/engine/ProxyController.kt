package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openbridge.proxy.ActiveNetworkState
import org.openbridge.proxy.Flow15RelayEvent

enum class ProxyStatusKind { DISABLED, LISTENING, ERROR }

data class ProxyStatus(
    val kind: ProxyStatusKind,
    val error: String? = null,
    val activeSessions: Int = 0,
    /** Bytes relayed since the listener started. */
    val sessionBytes: Long = 0,
    /** Everything relayed since the app was installed. Kept across restarts. */
    val relayedBytes: Long = 0,
)

/** Lifecycle surface of the Flow15 listener, with an Android implementation supplied by the engine. */
interface ProxyLifecycle {
    fun start()

    fun stop()

    /** The phone's default network changed: the relay tells the watch. */
    fun networkChanged() {}
}

/**
 * Internet over Bluetooth for the watch: the switch, the listener and the counters.
 *
 * The listener (core/proxy, the RFCOMM server the watch's proxy dials) runs while the companion service
 * is up and the switch is on. The service reports its own start and stop through [serviceStarted] and
 * [serviceStopped]; a switch change applies at once. The bytes relayed are stored, so the counter
 * survives restarts.
 *
 * The listener factory is injected, so the rules can be unit tested without Bluetooth.
 */
class ProxyController(
    private val store: SettingsStore,
    private val lifecycleFactory: ((Flow15RelayEvent) -> Unit) -> ProxyLifecycle,
    private val log: LogStore,
    /** The same lines also go to Android's log, tag "Flow15Proxy", for `adb logcat`. */
    private val logcat: (error: Boolean, message: String) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    private val persistIntervalMillis: Long = 30_000L,
    /** The byte counter reaches [status] at most this often; session events always do. */
    private val publishIntervalMillis: Long = 1_000L,
) {
    private val lock = Any()
    private var lifecycle: ProxyLifecycle? = null
    private var serviceUp = false
    private var current = ProxyStatus(ProxyStatusKind.DISABLED, relayedBytes = store.getLong(KEY_RELAYED_BYTES, 0L))
    private var lastPersist = Long.MIN_VALUE
    private var lastBytesPublish = Long.MIN_VALUE

    private val _enabled = MutableStateFlow(store.getBoolean(KEY_PROXY_ENABLED, true))
    /** The switch. The listener runs while the service is up and this is on. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _status = MutableStateFlow(current)
    val status: StateFlow<ProxyStatus> = _status.asStateFlow()

    private val _network = MutableStateFlow<ActiveNetworkState?>(null)
    /** The phone's default network, the one the watch's traffic leaves through. Null while unknown. */
    val network: StateFlow<ActiveNetworkState?> = _network.asStateFlow()

    /** From the engine's network monitor while the companion service is up. */
    fun networkChanged(network: ActiveNetworkState?) {
        val changed = _network.value != network
        _network.value = network
        if (!changed || network == null) return
        synchronized(lock) {
            if (lifecycle == null && serviceUp && _enabled.value) {
                reconcileLocked("the phone network became available")
            } else {
                runCatching { lifecycle?.networkChanged() }
            }
        }
    }

    /** Called by the Bluetooth state receiver when the adapter returns. */
    fun bluetoothStateChanged(enabled: Boolean) {
        if (enabled) synchronized(lock) { reconcileLocked("Bluetooth was enabled") }
    }

    /** Called when the data-layer session reaches Connected. */
    fun sessionConnected() = synchronized(lock) { reconcileLocked("the watch session connected") }

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        store.putBoolean(KEY_PROXY_ENABLED, value)
        reconcile(serviceUp, "the switch was turned ${if (value) "on" else "off"}")
    }

    /** The companion service is up: start the listener when the switch is on. */
    fun serviceStarted() = reconcile(serviceUp = true, reason = "the companion service started")

    /** The companion service went away: the listener goes with it. */
    fun serviceStopped() = reconcile(serviceUp = false, reason = "the companion service stopped")

    /** Starts or stops the listener so that it runs exactly while the service is up and the switch is on. */
    private fun reconcile(serviceUp: Boolean, reason: String) {
        synchronized(lock) {
            this.serviceUp = serviceUp
            reconcileLocked(reason)
        }
    }

    private fun reconcileLocked(reason: String) {
            if (!serviceUp || !_enabled.value) {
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
                current = ProxyStatus(ProxyStatusKind.LISTENING, relayedBytes = current.relayedBytes)
                publishLocked("listening ($reason)", error = false)
            } catch (error: Throwable) {
                runCatching { created.stop() }
                failLocked(error)
            }
    }

    private fun stopLocked() {
        val wasRunning = lifecycle != null
        runCatching { lifecycle?.stop() }
        lifecycle = null
        persistBytesLocked()
        if (wasRunning || current.kind != ProxyStatusKind.DISABLED) {
            current = ProxyStatus(ProxyStatusKind.DISABLED, relayedBytes = current.relayedBytes)
            publishLocked("stopped", error = false)
        }
    }

    private fun failLocked(error: Throwable) {
        runCatching { lifecycle?.stop() }
        lifecycle = null
        persistBytesLocked()
        current = ProxyStatus(
            kind = ProxyStatusKind.ERROR,
            error = error.message ?: error.javaClass.simpleName,
            relayedBytes = current.relayedBytes,
        )
        publishLocked("error: ${current.error}", error = true)
    }

    private fun onRelayEvent(event: Flow15RelayEvent) {
        synchronized(lock) {
            if (lifecycle == null) return
            when (event) {
                is Flow15RelayEvent.SessionAccepted -> {
                    current = current.copy(activeSessions = event.activeSessions)
                    logLocked("session ${event.sessionId} accepted (${event.activeSessions} active)", error = false)
                }
                is Flow15RelayEvent.SessionRejected -> logLocked("session rejected: ${event.reason}", error = true)
                is Flow15RelayEvent.SessionClosed -> {
                    current = current.copy(activeSessions = event.activeSessions)
                    logLocked("session ${event.sessionId} closed (${event.activeSessions} active)", error = false)
                }
                is Flow15RelayEvent.BytesRelayed -> {
                    val total = current.relayedBytes - current.sessionBytes + event.totalBytes
                    current = current.copy(sessionBytes = event.totalBytes, relayedBytes = total)
                    // The counter is stored every few seconds while traffic flows, and when the listener stops.
                    val now = clock()
                    if (lastPersist == Long.MIN_VALUE || now - lastPersist >= persistIntervalMillis) {
                        store.putLong(KEY_RELAYED_BYTES, total)
                        lastPersist = now
                    }
                    // Each relayed chunk is an event; the screens and the watchdog need about one a second.
                    if (lastBytesPublish != Long.MIN_VALUE && now - lastBytesPublish < publishIntervalMillis) return
                    lastBytesPublish = now
                }
            }
            _status.value = current
        }
    }

    private fun persistBytesLocked() {
        if (current.sessionBytes > 0) store.putLong(KEY_RELAYED_BYTES, current.relayedBytes)
        lastPersist = Long.MIN_VALUE
    }

    private fun publishLocked(message: String, error: Boolean) {
        logLocked(message, error)
        _status.value = current
    }

    private fun logLocked(message: String, error: Boolean) {
        runCatching { logcat(error, "[$TAG] $message") }
        log.log(if (error) LogKind.ERROR else LogKind.INFO, "[$TAG] $message")
    }

    companion object {
        const val KEY_PROXY_ENABLED = "proxy_enabled"
        const val KEY_RELAYED_BYTES = "proxy_bytes_relayed"
        const val TAG = "Flow15Proxy"
    }
}
