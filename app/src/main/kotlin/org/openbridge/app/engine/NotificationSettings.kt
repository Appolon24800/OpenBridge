package org.openbridge.app.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openbridge.bridges.NotificationAppRules

/**
 * The settings of the notification bridge: the master switch (whether the phone's notifications go to
 * the watch) and the per-app switches. The notification listener reads them; the companion service
 * runs as long as the session does.
 */
class NotificationSettings(
    private val store: SettingsStore,
    private val log: LogStore,
    /** The per-app switches and the apps that posted. [NotificationAppRules]. */
    val rules: NotificationAppRules,
    /**
     * Runs when the master switch changes. Off: the bridger forgets what it sent, so the notifications
     * already on the watch stay there until they are dismissed on the phone or on the watch. On: the
     * bridger lists the phone's notifications again.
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

    /** Whether the notifications of [packageName] go to the watch. Unknown packages are on. */
    fun isAppAllowed(packageName: String): Boolean = rules.isAllowed(packageName)

    fun setAppAllowed(packageName: String, allowed: Boolean) = rules.setAllowed(packageName, allowed)

    /** A notification of [packageName] was posted on the phone. */
    fun notePosted(packageName: String) = rules.notePosted(packageName)

    /** These packages have a notification on the phone now. */
    fun noteActive(packageNames: Collection<String>) = rules.noteActive(packageNames)

    companion object {
        const val KEY_BRIDGER_ENABLED = "bridger_enabled"
    }
}
