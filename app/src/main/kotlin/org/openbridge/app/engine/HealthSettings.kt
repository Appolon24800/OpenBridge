package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The switches of the health sync: whether this phone is the phone of the watch's Samsung Health, and
 * whether what the watch sends goes into Health Connect. The first applies on the next connect, like
 * every companion record; the second at once.
 */
class HealthSettings(private val store: SettingsStore, private val log: LogStore, default: Boolean = DEFAULT_ENABLED) {
    private val _enabled = MutableStateFlow(store.getBoolean(KEY_HEALTH_ENABLED, default))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _write = MutableStateFlow(store.getBoolean(KEY_HEALTH_WRITE, DEFAULT_WRITE))
    val write: StateFlow<Boolean> = _write.asStateFlow()

    fun setEnabled(value: Boolean) {
        if (_enabled.value == value) return
        _enabled.value = value
        store.putBoolean(KEY_HEALTH_ENABLED, value)
        log.info(if (value) "Health sync is on. It starts at the next connection." else "Health sync is off")
    }

    fun setWrite(value: Boolean) {
        if (_write.value == value) return
        _write.value = value
        store.putBoolean(KEY_HEALTH_WRITE, value)
        log.info(if (value) "Writing the health data of the watch to Health Connect is on" else "Writing the health data of the watch to Health Connect is off")
    }

    companion object {
        const val KEY_HEALTH_ENABLED = "health_enabled"

        /** On: the user asked for the watch's health data on this phone. */
        const val DEFAULT_ENABLED = true

        const val KEY_HEALTH_WRITE = "health_write"

        /** On: the data goes into Health Connect, where the other apps read it. */
        const val DEFAULT_WRITE = true
    }
}
