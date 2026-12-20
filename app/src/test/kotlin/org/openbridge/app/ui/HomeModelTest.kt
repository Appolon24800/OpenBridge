package org.openbridge.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.openbridge.app.engine.HealthStatus
import org.openbridge.app.engine.ProxyStatus
import org.openbridge.app.engine.ProxyStatusKind
import org.openbridge.datalayer.session.SessionState
import org.openbridge.bridges.MediaState
import org.openbridge.proxy.ActiveNetworkState
import org.openbridge.transport.proto.Connect

class HomeModelTest {
    private val connected = SessionState.Connected("RFCOMM X", 2, "73be8fe4", Connect(id = "73be8fe4"))

    @Test
    fun thePrimaryActionFollowsTheWatchAndTheSession() {
        assertEquals(PrimaryAction.SET_UP_WATCH, watchStatus(SessionState.Idle, hasWatch = false).primary)
        assertEquals("No watch is set up.", watchStatus(SessionState.Idle, hasWatch = false).detail)

        assertEquals(PrimaryAction.CONNECT, watchStatus(SessionState.Idle, hasWatch = true).primary)
        assertEquals(PrimaryAction.DISCONNECT, watchStatus(connected, hasWatch = true).primary)
        assertEquals(PrimaryAction.DISCONNECT, watchStatus(SessionState.Connecting("RFCOMM X", 1, SessionState.Phase.LINK, 1), true).primary)
        assertEquals(PrimaryAction.DISCONNECT, watchStatus(SessionState.Reconnecting("RFCOMM X", 2, 12_000, "Link lost"), true).primary)

        // A failure is not a running session: the button connects again.
        assertEquals(PrimaryAction.CONNECT, watchStatus(SessionState.Failed("RFCOMM X", "permission denied"), true).primary)
    }

    @Test
    fun theTitleAndDetailNameTheState() {
        assertEquals(WatchStatus("Connected", "", PrimaryAction.DISCONNECT), watchStatus(connected, true))
        assertEquals(
            WatchStatus("Connecting", "Attempt 1, opening the link", PrimaryAction.DISCONNECT),
            watchStatus(SessionState.Connecting("RFCOMM X", 1, SessionState.Phase.LINK, 1), true),
        )
        assertEquals(
            WatchStatus("Connecting", "Attempt 2, waiting for the watch", PrimaryAction.DISCONNECT),
            watchStatus(SessionState.Connecting("RFCOMM X", 2, SessionState.Phase.HANDSHAKE, 1), true),
        )
        assertEquals(
            WatchStatus("Reconnecting", "Retrying in 12 s. Bluetooth is off or unavailable", PrimaryAction.DISCONNECT),
            watchStatus(SessionState.Reconnecting("RFCOMM X", 3, 12_500, "Bluetooth is off or unavailable"), true),
        )
        assertEquals(
            WatchStatus("Not connected", "Connection failed: permission denied", PrimaryAction.CONNECT),
            watchStatus(SessionState.Failed("RFCOMM X", "permission denied"), true),
        )
        assertEquals(WatchStatus("Not connected", "", PrimaryAction.CONNECT), watchStatus(SessionState.Idle, true))
    }

    @Test
    fun bytesAreShownWithAUnit() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("999 B", formatBytes(999))
        assertEquals("1.0 KB", formatBytes(1_000))
        assertEquals("12.3 KB", formatBytes(12_345))
        assertEquals("1.0 MB", formatBytes(1_000_000))
        assertEquals("1.0 MB", formatBytes(1_020_000))
        assertEquals("1.1 MB", formatBytes(1_060_000))
        assertEquals("1.0 GB", formatBytes(1_000_000_000))
        assertEquals("1.0 TB", formatBytes(1_000_000_000_000))
        assertEquals("0 B", formatBytes(-5))
    }

    @Test
    fun theMediaLineNamesTheSession() {
        assertEquals("Off", mediaLine(MediaState(true, title = "Song"), enabled = false))
        assertEquals("No media session on the phone", mediaLine(null, enabled = true))
        assertEquals("Playing: Song", mediaLine(MediaState(true, title = "Song"), true))
        assertEquals("Paused: Song", mediaLine(MediaState(false, title = "Song"), true))
        assertEquals("Paused: Player", mediaLine(MediaState(false, title = "", applicationLabel = "Player"), true))
        assertEquals("No media", mediaLine(MediaState(false), true))
    }

    @Test
    fun thePhoneNetworkHasAName() {
        assertEquals("Cellular", networkLabel(ActiveNetworkState(0, 0)))
        assertEquals("Wi-Fi", networkLabel(ActiveNetworkState(1, 0)))
        assertEquals("Bluetooth", networkLabel(ActiveNetworkState(2, 0)))
        assertEquals("Ethernet", networkLabel(ActiveNetworkState(3, 0)))
        assertEquals("VPN", networkLabel(ActiveNetworkState(4, 0)))
        assertEquals("Cellular (metered)", networkLabel(ActiveNetworkState(0, 1)))
        assertEquals("No network", networkLabel(ActiveNetworkState(-1, 0)))
        assertEquals("Unknown", networkLabel(ActiveNetworkState(9, 0)))
        assertEquals("Unknown", networkLabel(null))
    }

    @Test
    fun theInternetLineNamesTheProxyStateAndTheBytes() {
        assertEquals("Off. 0 B relayed", proxyLine(ProxyStatus(ProxyStatusKind.DISABLED), enabled = false))
        assertEquals("Starts with the connection. 5.0 KB relayed", proxyLine(ProxyStatus(ProxyStatusKind.DISABLED, relayedBytes = 5_000), enabled = true))
        assertEquals("Ready. 5.0 KB relayed", proxyLine(ProxyStatus(ProxyStatusKind.LISTENING, relayedBytes = 5_000), true))
        assertEquals("Ready, 2 session(s). 5.0 KB relayed", proxyLine(ProxyStatus(ProxyStatusKind.LISTENING, activeSessions = 2, relayedBytes = 5_000), true))
        assertEquals("Error: Bluetooth is off. 0 B relayed", proxyLine(ProxyStatus(ProxyStatusKind.ERROR, error = "Bluetooth is off"), true))
        assertEquals("Error: unknown error. 0 B relayed", proxyLine(ProxyStatus(ProxyStatusKind.ERROR), true))
    }

    @Test
    fun homeErrorsAreUserFacingOutsideDeveloperMode() {
        assertEquals("Allow Nearby devices in Setup", homeErrorMessage("Permissions denied: android.permission.BLUETOOTH_CONNECT", false))
        assertEquals("Turn on Bluetooth", homeErrorMessage("Bluetooth is off", false))
        assertEquals("The watch is not reachable", homeErrorMessage("Connection failed: link lost", false))
        assertEquals("raw detail", homeErrorMessage("raw detail", true))
    }

    @Test
    fun theHealthLineFollowsTheSwitchAndWhatArrived() {
        assertEquals("Off", healthLine(HealthStatus(watch = "SM-R960", messages = 3), enabled = false, nowMillis = 0L))
        assertEquals("Waiting for the watch's Samsung Health", healthLine(HealthStatus(), enabled = true, nowMillis = 0L))
        assertEquals("Watch SM-R960. No health data received yet", healthLine(HealthStatus(watch = "SM-R960"), enabled = true, nowMillis = 0L))

        val status = HealthStatus(watch = "SM-R960", messages = 2, lastMessage = "REQUEST sleep", lastAtMillis = 100_000L)
        assertEquals("Watch SM-R960. 2 message(s) from the watch, the last just now (REQUEST sleep)", healthLine(status, enabled = true, nowMillis = 100_000L))
        assertEquals("Watch SM-R960. 2 message(s) from the watch, the last 1 minute ago (REQUEST sleep)", healthLine(status, enabled = true, nowMillis = 160_000L))
        assertEquals("Watch SM-R960. 2 message(s) from the watch, the last 3 minutes ago (REQUEST sleep)", healthLine(status, enabled = true, nowMillis = 280_000L))
        // A clock that went backwards is not an age below zero.
        org.junit.Assert.assertTrue(healthLine(status, enabled = true, nowMillis = 50_000L).contains("just now"))
    }
}
