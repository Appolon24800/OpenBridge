package org.openbridge.app.engine

/** What the companion service does with what started it. */
enum class CompanionDecision {
    /** Run the service and connect to the saved watch. */
    CONNECT,

    /** Do not run the service, or stop it now. */
    STOP,
}

/**
 * Decides whether OpenBridge connects to the saved watch. The companion service asks it on every start,
 * so the same rules apply after a boot, after an app update, after the system restarted the service,
 * when the app is opened, and when the user taps Connect or Disconnect.
 *
 * One setting drives it, "connection enabled" in [store]. Connect turns it on. Disconnect turns it off,
 * and then nothing connects again until the user connects. A session that gave up (a missing
 * permission, a refused phone switching) turns it off too, as before this class existed: the user sees
 * the reason and connects again.
 *
 * No Android classes: the service, the boot receiver and the tests share this one object.
 */
class CompanionPolicy(private val store: SettingsStore) {

    /** The stored setting: whether OpenBridge should keep a connection to the watch. */
    val connectionEnabled: Boolean get() = store.getBoolean(KEY_CONNECTION_ENABLED, false)

    /**
     * The service was started by something else than the user (boot, app update, restart by the system,
     * app opened). Connect when the user left the connection on and a watch is saved.
     */
    fun resume(hasWatch: Boolean): CompanionDecision {
        if (!connectionEnabled) return CompanionDecision.STOP
        if (!hasWatch) {
            // Nothing to connect to, so the setting must not start the service again and again.
            store.putBoolean(KEY_CONNECTION_ENABLED, false)
            return CompanionDecision.STOP
        }
        return CompanionDecision.CONNECT
    }

    /** The user tapped Connect. */
    fun userConnect(hasWatch: Boolean): CompanionDecision {
        if (!hasWatch) return CompanionDecision.STOP
        store.putBoolean(KEY_CONNECTION_ENABLED, true)
        return CompanionDecision.CONNECT
    }

    /** The user tapped Disconnect. The session ends and nothing reconnects until the user connects. */
    fun userDisconnect(): CompanionDecision {
        store.putBoolean(KEY_CONNECTION_ENABLED, false)
        return CompanionDecision.STOP
    }

    /**
     * The session gave up, for a reason the retry loop cannot fix (a missing permission, a refused phone
     * switching). The setting goes off, so nothing starts the service again until the user connects.
     */
    fun sessionFailed(): CompanionDecision {
        store.putBoolean(KEY_CONNECTION_ENABLED, false)
        return CompanionDecision.STOP
    }

    companion object {
        const val KEY_CONNECTION_ENABLED = "connection_enabled"
    }
}
