package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openbridge.datalayer.session.HandshakeConfig
import org.openbridge.datalayer.session.ReconnectPolicy
import org.openbridge.datalayer.session.SessionManager
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.StreamPairFactory
import org.openbridge.datalayer.session.isActive

/** The watch OpenBridge connects to. [address] is the BR/EDR address used for RFCOMM. */
data class TargetDevice(val address: String, val label: String, val source: String)

/**
 * The data-layer session with the watch: which watch it is, whether it should run, and its state.
 *
 * The session itself is a [SessionManager] of core/datalayer. This class saves the target watch, holds
 * the "connection enabled" decision ([CompanionPolicy]) and starts and ends the session. The companion
 * service keeps the process alive while a session runs; nothing here needs Android. The link to the
 * watch comes from [link], one factory per (re)connect attempt, and [handshake] is read at every connect,
 * so a change of the handshake settings applies on the next connect.
 */
class ConnectionController(
    private val store: SettingsStore,
    private val session: SessionManager,
    private val link: (address: String) -> StreamPairFactory,
    private val handshake: () -> HandshakeConfig,
    private val log: LogStore,
    private val reconnectPolicy: (() -> ReconnectPolicy)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val policy = CompanionPolicy(store)

    private val _target = MutableStateFlow(loadTarget(store))
    val target: StateFlow<TargetDevice?> = _target.asStateFlow()

    /** The state of the data-layer session. */
    val state: StateFlow<SessionState> = session.state

    private val _connectionEnabled = MutableStateFlow(policy.connectionEnabled)
    val connectionEnabled: StateFlow<Boolean> = _connectionEnabled.asStateFlow()

    private val _transferRunning = MutableStateFlow(false)
    /** A phone-switching request over the Samsung transfer channel (GATT) is running. */
    val transferRunning: StateFlow<Boolean> = _transferRunning.asStateFlow()

    private val _lastConnectedMillis = MutableStateFlow(store.getLong(KEY_LAST_CONNECTED, 0L))
    /** When the watch was last connected, in ms, or 0 if it never was. */
    val lastConnectedMillis: StateFlow<Long> = _lastConnectedMillis.asStateFlow()

    /** Whether a watch is saved. */
    val hasWatch: Boolean get() = _target.value != null

    /** Picks the watch. Refused while a session runs or a phone-switching request is in progress. */
    fun selectTarget(device: TargetDevice?) {
        if (session.state.value.isActive || _transferRunning.value) {
            log.info("Disconnect before changing the target watch")
            return
        }
        _target.value = device
        saveTarget(store, device)
        log.info(if (device == null) "Target cleared" else "Target: ${device.label} (${device.address})")
    }

    /** The companion service was started by something else than the user (see [CompanionPolicy.resume]). */
    fun resume(): CompanionDecision {
        val decision = policy.resume(hasWatch)
        _connectionEnabled.value = policy.connectionEnabled
        return decision
    }

    /**
     * The user tapped Connect. Turns the connection setting on and starts the session to the saved
     * watch. With [transferAccounts] the session is a phone-switching one (docs/samsung/transfer-channel.md).
     * Returns false when no watch is saved or a session already runs.
     */
    fun connect(transferAccounts: Set<String>? = null): Boolean {
        val decision = policy.userConnect(hasWatch)
        _connectionEnabled.value = policy.connectionEnabled
        if (decision == CompanionDecision.STOP) {
            log.error("Pick a target device first")
            return false
        }
        return startSession(transferAccounts)
    }

    /** The user tapped Disconnect. Ends the session and turns the connection setting off. */
    fun disconnect() {
        policy.userDisconnect()
        _connectionEnabled.value = false
        session.disconnect(awaitMillis = 0L)
    }

    /** The session gave up. See [CompanionPolicy.sessionFailed]. */
    fun sessionFailed() {
        policy.sessionFailed()
        _connectionEnabled.value = false
    }

    /** Ends the session without touching the connection setting (the companion service is going away). */
    fun endSession() {
        session.disconnect(awaitMillis = 0L)
    }

    /**
     * Starts the session to the saved watch without touching the setting. Called by the companion
     * service once it is up. Returns false when a session already runs or no watch is saved.
     */
    fun startSession(transferAccounts: Set<String>? = null): Boolean {
        if (session.state.value.isActive) {
            log.info("Session already running")
            return false
        }
        if (_transferRunning.value) {
            log.error("Cannot connect while a BLE transfer is running")
            return false
        }
        val device = _target.value ?: run {
            log.error("Pick a target device first")
            return false
        }
        session.handshake = handshake()
        // Developer options are read for every connect, including a connect after disconnect.
        reconnectPolicy?.let { session.reconnect = it() }
        val started = session.connect(link(device.address), transferAccounts, retryBeforeFirstHandshake = true)
        if (started) log.info("Connecting to ${device.label} (${device.address})")
        return started
    }

    /** The companion service reports every new session state here. */
    fun noteState(state: SessionState) {
        if (state !is SessionState.Connected) return
        _lastConnectedMillis.value = clock()
        store.putLong(KEY_LAST_CONNECTED, _lastConnectedMillis.value)
    }

    /** The phone-switching request over GATT can only run with a saved watch and no session. */
    fun canTransfer(): Boolean = hasWatch && !session.state.value.isActive && !_transferRunning.value

    fun setTransferRunning(running: Boolean) {
        _transferRunning.value = running
    }

    companion object {
        const val KEY_ADDRESS = "target_address"
        const val KEY_LABEL = "target_label"
        const val KEY_SOURCE = "target_source"
        const val KEY_LAST_CONNECTED = "last_connected"

        fun loadTarget(store: SettingsStore): TargetDevice? {
            val address = store.getString(KEY_ADDRESS) ?: return null
            return TargetDevice(address, store.getString(KEY_LABEL) ?: address, store.getString(KEY_SOURCE) ?: "saved")
        }

        fun saveTarget(store: SettingsStore, device: TargetDevice?) {
            if (device == null) {
                store.putString(KEY_ADDRESS, null)
                store.putString(KEY_LABEL, null)
                store.putString(KEY_SOURCE, null)
            } else {
                store.putString(KEY_ADDRESS, device.address)
                store.putString(KEY_LABEL, device.label)
                store.putString(KEY_SOURCE, device.source)
            }
        }
    }
}
