package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openbridge.proxy.Flow15RelayEvent

/**
 * The master switch of the notification bridge: whether the phone's notifications go to the watch.
 * The notification listener reads it; the companion service runs as long as the session does.
 */
class NotificationSettings(
    private val store: SettingsStore,
    private val log: LogStore,
    /**
     * Runs when the switch changes. With false the bridger forgets what it sent, so the notifications
     * already on the watch stay there until they are dismissed on the phone or on the watch.
     */
    private val onEnabledChanged: (Boolean) -> Unit = {},
) {
    private val _enabled = MutableStateFlow(store.getBoolean(KEY_BRIDGER_ENABLED, true))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun setEnabled(value: Boolean) {
        if (_enabled.value == value) return
        _enabled.value = value
        store.putBoolean(KEY_BRIDGER_ENABLED, value)
        onEnabledChanged(value)
        log.info(if (value) "Phone notifications go to the watch" else "Phone notifications no longer go to the watch")
    }

    companion object {
        const val KEY_BRIDGER_ENABLED = "bridger_enabled"
    }
}
