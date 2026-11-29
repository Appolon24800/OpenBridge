package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The switch of the health sync: whether this phone is the phone of the watch's Samsung Health. On, the
 * connection advertises the capability the watch looks for and answers its request. Applies on the next
 * connect, like every companion record.
 */
class HealthSettings(private val store: SettingsStore, private val log: LogStore, default: Boolean = DEFAULT_ENABLED) {
    private val _enabled = MutableStateFlow(store.getBoolean(KEY_HEALTH_ENABLED, default))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun setEnabled(value: Boolean) {
        if (_enabled.value == value) return
        _enabled.value = value
        store.putBoolean(KEY_HEALTH_ENABLED, value)
        log.info(if (value) "Health sync is on. It starts at the next connection." else "Health sync is off")
    }

    companion object {
        const val KEY_HEALTH_ENABLED = "health_enabled"

        /** On: the user asked for the watch's health data on this phone. */
        const val DEFAULT_ENABLED = true
    }
}
