package org.openbridge.app.ui

import org.openbridge.app.engine.HealthStatus
import org.openbridge.app.engine.ProxyStatus
import org.openbridge.app.engine.ProxyStatusKind
import org.openbridge.bridges.MediaState
import org.openbridge.proxy.ActiveNetworkState
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.isActive
import java.util.Locale

/** What the one button on the home screen does. */
enum class PrimaryAction { CONNECT, DISCONNECT, SET_UP_WATCH }

/** The connection part of the home screen. */
data class WatchStatus(
    val title: String,
    val detail: String,
    val primary: PrimaryAction,
)

/**
 * The title, the detail line and the primary action for a session state. Without a saved watch the
 * button sets one up; while a session runs it disconnects; otherwise it connects.
 */
fun watchStatus(state: SessionState, hasWatch: Boolean): WatchStatus {
    val active = state.isActive
    val primary = when {
        active -> PrimaryAction.DISCONNECT
        hasWatch -> PrimaryAction.CONNECT
        else -> PrimaryAction.SET_UP_WATCH
    }
    val (title, detail) = when (state) {
        is SessionState.Connected -> "Connected" to ""
        is SessionState.Connecting ->
            "Connecting" to if (state.phase == SessionState.Phase.LINK) "Attempt ${state.attempt}, opening the link" else "Attempt ${state.attempt}, waiting for the watch"
        is SessionState.Reconnecting -> "Reconnecting" to "Retrying in ${state.delayMillis / 1000} s. ${state.reason}"
        is SessionState.Failed -> "Not connected" to "Connection failed: ${state.reason}"
        SessionState.Idle -> "Not connected" to if (hasWatch) "" else "No watch is set up."
    }
    return WatchStatus(title, detail, primary)
}

/** "7 B", "12.3 KB", "1.02 MB", "3.4 GB", "1.00 TB". Never negative. */
fun formatBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0L).toDouble()
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var unit = 0
    var scaled = value
    while (unit < units.lastIndex && scaled >= 1000) {
        scaled /= 1000
        unit++
    }
    return if (unit == 0) "${bytes.coerceAtLeast(0L)} ${units[0]}"
    else String.format(Locale.ROOT, "%.1f ${units[unit]}", scaled)
}

/** The line of the Media service on the home screen. */
fun mediaLine(state: MediaState?, enabled: Boolean): String {
    if (!enabled) return "Off"
    if (state == null) return "No media session on the phone"
    val what = state.title.takeIf { it.isNotBlank() } ?: state.applicationLabel.takeIf { it.isNotBlank() } ?: return "No media"
    return (if (state.playing) "Playing: " else "Paused: ") + what
}

/**
 * The phone's network in the words of the Internet screen. The types are those of the proxy protocol
 * (Flow15Protocol.kt): 0 cellular, 1 Wi-Fi, 2 Bluetooth, 3 Ethernet, 4 VPN, -1 none.
 */
fun networkLabel(network: ActiveNetworkState?): String {
    val name = when (network?.networkType) {
        0 -> "Cellular"
        1 -> "Wi-Fi"
        2 -> "Bluetooth"
        3 -> "Ethernet"
        4 -> "VPN"
        -1 -> "No network"
        else -> "Unknown"
    }
    return if (network?.isMetered == 1) "$name (metered)" else name
}

/** The line of the Health service on the home screen. */
fun healthLine(status: HealthStatus, enabled: Boolean, nowMillis: Long): String {
    if (!enabled) return "Off"
    if (status.watch == null) return "Waiting for the watch's Samsung Health"
    val watch = "Watch ${status.watch}. "
    if (status.messages == 0) return "${watch}No health data received yet"
    val age = ((nowMillis - status.lastAtMillis).coerceAtLeast(0L) + 59_999L) / 60_000L
    val ago = if (age < 1L) "just now" else if (age == 1L) "1 minute ago" else "$age minutes ago"
    return "${watch}${status.messages} message(s) from the watch, the last $ago (${status.lastMessage})"
}

/** The line of the Internet service on the home screen. */
fun proxyStatusText(status: ProxyStatus, enabled: Boolean, connected: Boolean): String = when (status.kind) {
    ProxyStatusKind.ERROR -> "Error: ${status.error ?: "unknown error"}"
    ProxyStatusKind.LISTENING -> buildString {
        append("Ready")
        if (status.activeSessions > 0) append(", ").append(status.activeSessions).append(" session(s)")
    }
    ProxyStatusKind.DISABLED -> if (enabled && !connected) "Starts with the connection" else if (enabled) "Starting" else "Off"
}

fun proxyLine(status: ProxyStatus, enabled: Boolean, connected: Boolean = false): String {
    val head = proxyStatusText(status, enabled, connected)
    return "$head. ${formatBytes(status.relayedBytes)} relayed"
}
