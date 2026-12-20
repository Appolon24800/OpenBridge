package org.openbridge.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.openbridge.app.R
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.app.engine.LogKind
import org.openbridge.bridges.ActiveMedia
import org.openbridge.bridges.MediaState
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.isActive
import java.text.DateFormat
import java.util.Date

/**
 * The home screen: the watch (name, connection state, one primary action) and one line per service with
 * its switch. The version line at the bottom opens the Developer screen after seven taps.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    engine: CompanionEngine,
    versionName: String,
    notificationAccess: () -> Boolean,
    onSelect: (Screen) -> Unit,
    onOpenNotifications: () -> Unit,
    onOpenHealth: () -> Unit,
    onOpenMedia: () -> Unit,
    onOpenInternet: () -> Unit,
    onOpenDeveloper: () -> Unit,
    onSetUpWatch: () -> Unit,
    onChangeWatch: () -> Unit,
    onTapVersion: () -> Unit,
    onRequestNotificationPermission: () -> Unit = {},
) {
    val state by engine.connection.state.collectAsStateWithLifecycle()
    val target by engine.connection.target.collectAsStateWithLifecycle()
    val lastConnected by engine.connection.lastConnectedMillis.collectAsStateWithLifecycle()
    val notifications by engine.notification.enabled.collectAsStateWithLifecycle()
    val proxyEnabled by engine.proxy.enabled.collectAsStateWithLifecycle()
    val proxyStatus by engine.proxy.status.collectAsStateWithLifecycle()
    val developerMode by engine.developer.developerMode.collectAsStateWithLifecycle()
    val mediaEnabled by engine.mediaSettings.enabled.collectAsStateWithLifecycle()
    val media by engine.media.media.collectAsStateWithLifecycle()
    val healthEnabled by engine.healthSettings.enabled.collectAsStateWithLifecycle()
    val health by engine.health.collectAsStateWithLifecycle()
    val mediaState by rememberMediaState(media)
    val loggedError by rememberLastError(engine)
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    // "N minutes ago" ticks once a minute, only while the screen is visible.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                nowMillis = System.currentTimeMillis()
                delay(60_000L)
            }
        }
    }
    // System state, re-read whenever the screen resumes (the user may come back from system settings).
    var listenerEnabled by remember { mutableStateOf(notificationAccess()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { listenerEnabled = notificationAccess() }

    val hasWatch = target != null
    val status = watchStatus(state, hasWatch = hasWatch)
    // Why a start did nothing (a missing permission, a service the system would not start) is in the log.
    val lastError = if (state is SessionState.Idle) loggedError?.let { homeErrorMessage(it, developerMode) } else null

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    if (developerMode) TextButton(onClick = onOpenDeveloper) { Text("Developer") }
                },
            )
        },
        bottomBar = { AppBottomBar(Screen.Watch, onSelect) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            WatchCard(
                name = target?.label ?: "No watch",
                status = status,
                state = state,
                lastError = lastError,
                lastConnectedMillis = lastConnected,
                onChange = if (hasWatch) onChangeWatch else null,
                onPrimary = {
                    when (status.primary) {
                        PrimaryAction.CONNECT -> {
                            onRequestNotificationPermission()
                            engine.connect()
                        }
                        PrimaryAction.DISCONNECT -> engine.disconnect()
                        PrimaryAction.SET_UP_WATCH -> onSetUpWatch()
                    }
                },
            )

            Text("Services", style = MaterialTheme.typography.titleMedium)
            ServiceLine(
                title = "Notifications",
                detail = when {
                    !notifications -> "Off"
                    !listenerEnabled -> "Notification access is off. Allow it for OpenBridge in the system settings."
                    else -> "Phone notifications appear on the watch"
                },
                checked = notifications,
                onCheckedChange = engine.notification::setEnabled,
                onClick = onOpenNotifications,
            )
            ServiceLine(
                title = "Media control",
                detail = mediaLine(mediaState, mediaEnabled),
                checked = mediaEnabled,
                onCheckedChange = engine.mediaSettings::setEnabled,
                onClick = onOpenMedia,
            )
            ServiceLine(
                title = "Internet over Bluetooth",
                detail = proxyLine(proxyStatus, proxyEnabled, state.isActive),
                checked = proxyEnabled,
                onCheckedChange = engine.proxy::setEnabled,
                onClick = onOpenInternet,
            )
            ServiceLine(
                title = "Health sync",
                detail = healthLine(health, healthEnabled, nowMillis),
                checked = healthEnabled,
                onCheckedChange = engine.healthSettings::setEnabled,
                onClick = onOpenHealth,
            )

            Spacer(Modifier.size(8.dp))
            Text(
                "OpenBridge $versionName",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onTapVersion)
                    .padding(8.dp),
            )
        }
    }
}

private const val LAST_ERROR_WINDOW = 5

@Composable
private fun WatchCard(
    name: String,
    status: WatchStatus,
    state: SessionState,
    lastError: String?,
    lastConnectedMillis: Long,
    onChange: (() -> Unit)?,
    onPrimary: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                if (onChange != null) TextButton(onClick = onChange) { Text("Change") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(12.dp).background(state.dotColor(), CircleShape))
                Spacer(Modifier.size(8.dp))
                Text(status.title, style = MaterialTheme.typography.titleMedium)
            }
            if (status.detail.isNotEmpty()) {
                Text(status.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (lastError != null) {
                Text(lastError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (!state.isActive && lastConnectedMillis > 0L) {
                Text(
                    "Last connected " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(lastConnectedMillis)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(onClick = onPrimary, modifier = Modifier.fillMaxWidth()) {
                Text(
                    when (status.primary) {
                        PrimaryAction.CONNECT -> "Connect"
                        PrimaryAction.DISCONNECT -> "Disconnect"
                        PrimaryAction.SET_UP_WATCH -> "Set up a watch"
                    },
                )
            }
        }
    }
}

/**
 * One service: its name, a line of state, and its switch. With [onClick] the row opens the service's
 * screen and only the switch toggles; without it the whole row toggles. The switch carries the title,
 * so TalkBack names it either way.
 */
@Composable
fun ServiceLine(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
    onClick: (() -> Unit)? = null,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(detail) },
        trailingContent = {
            Switch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = if (onClick != null) onCheckedChange else null,
                modifier = Modifier.semantics { contentDescription = title },
            )
        },
        modifier = if (onClick != null) {
            Modifier.clickable(enabled = enabled, onClick = onClick)
        } else {
            Modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
        },
    )
}

@Composable
private fun rememberLastError(engine: CompanionEngine): androidx.compose.runtime.State<String?> {
    val errors = remember(engine.log.entries) {
        engine.log.entries
            .map { entries -> entries.takeLast(LAST_ERROR_WINDOW).lastOrNull { it.kind == LogKind.ERROR }?.text }
            .distinctUntilChanged()
    }
    return errors.collectAsStateWithLifecycle(initialValue = null)
}

@Composable
private fun rememberMediaState(media: ActiveMedia): androidx.compose.runtime.State<MediaState?> =
    androidx.compose.runtime.produceState<MediaState?>(initialValue = null, media.revision) {
        value = withContext(Dispatchers.Default) { media.port?.snapshot() }
    }

internal fun homeErrorMessage(raw: String, developerMode: Boolean): String? {
    if (developerMode) return raw
    val normalized = raw.lowercase()
    return when {
        "post_notifications" in normalized -> "Allow notifications in Setup"
        "permission" in normalized || "bluetooth_scan" in normalized || "bluetooth_connect" in normalized ->
            "Allow Nearby devices in Setup"
        "bluetooth is off" in normalized || "bluetooth off" in normalized -> "Turn on Bluetooth"
        "not reachable" in normalized || "link lost" in normalized || "connection failed" in normalized ->
            "The watch is not reachable"
        else -> "OpenBridge could not connect"
    }
}

/** The color of the state dot: green when connected, amber while trying, red after a failure. */
internal fun SessionState.dotColor(): Color = when (this) {
    is SessionState.Connected -> Color(0xFF2E7D32)
    is SessionState.Connecting, is SessionState.Reconnecting -> Color(0xFFF9A825)
    is SessionState.Failed -> Color(0xFFC62828)
    SessionState.Idle -> Color(0xFF757575)
}
