package org.openbridge.app.bridge

/**
 * Which link the session runs over.
 * - [REAL]: RFCOMM to the watch's data-layer service record 5e8945b0-9525-11e3-a5e2-0800200c9a66.
 * - [DEV_TCP]: plain TCP to the S1.3 fake watch (testserver). On a phone: `adb reverse tcp:5601 tcp:5601`
 *   on the dev machine, then connect to 127.0.0.1:5601. Debug builds only (INTERNET is a debug-only permission).
 */
enum class TransportMode(val tag: String, val title: String) {
    REAL("rfcomm", "Watch (RFCOMM)"),
    DEV_TCP("devtcp", "Dev TCP"),
}

/** The watch the user picked. [address] is the BR/EDR address used for RFCOMM. */
data class TargetDevice(val address: String, val label: String, val source: String)

enum class LogKind { IN, OUT, INFO, ERROR }

data class LogEntry(val id: Long, val timeMillis: Long, val kind: LogKind, val text: String)

enum class ProxyStatusKind { DISABLED, LISTENING, ERROR }

data class ProxyStatus(
    val kind: ProxyStatusKind,
    val error: String? = null,
    val activeSessions: Int = 0,
    val relayedBytes: Long = 0,
) {
    companion object {
        fun disabled(relayedBytes: Long = 0): ProxyStatus =
            ProxyStatus(ProxyStatusKind.DISABLED, relayedBytes = relayedBytes)
    }
}
