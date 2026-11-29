package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The switch of the media bridge: whether the watch may show and control the phone's media session. */
class MediaSettings(private val store: SettingsStore, private val log: LogStore) {
    private val _enabled = MutableStateFlow(store.getBoolean(KEY_MEDIA_ENABLED, true))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun setEnabled(value: Boolean) {
        if (_enabled.value == value) return
        _enabled.value = value
        store.putBoolean(KEY_MEDIA_ENABLED, value)
        log.info(if (value) "Media control on the watch is on" else "Media control on the watch is off")
    }

    companion object {
        const val KEY_MEDIA_ENABLED = "media_enabled"
    }
}
