package org.openbridge.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.app.engine.TargetDevice
import org.openbridge.app.scan.WatchScanner

/**
 * Set up a watch: the bonded watches, then pairing through the system settings, then the permissions.
 * Shown when no watch is saved, and from "Change" on the home screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetupScreen(
    engine: CompanionEngine,
    scanner: WatchScanner,
    notificationAccess: () -> Boolean,
    onOpenNotificationAccess: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onRequestNearbyPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit = {},
    onDone: () -> Unit,
) {
    val target by engine.connection.target.collectAsStateWithLifecycle()
    val lastAccounts by engine.developer.lastTransferAccounts.collectAsStateWithLifecycle()
    val devices by scanner.devices.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var nearby by remember { mutableStateOf(hasNearbyPermission(context)) }
    var listenerEnabled by remember { mutableStateOf(notificationAccess()) }
    var showAccounts by remember { mutableStateOf(false) }
    // The user comes back from the Bluetooth settings or the system permissions: read the state again.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scanner.loadBonded()
        nearby = hasNearbyPermission(context)
        listenerEnabled = notificationAccess()
    }
    val bonded = sortBonded(devices.filter { it.bonded })
    val state = SetupState(hasWatch = target != null, nearbyDevices = nearby, notificationAccess = listenerEnabled)

    if (showAccounts) {
        TransferAccountsDialog(
            lastAccounts = lastAccounts,
            onConfirm = { accounts ->
                showAccounts = false
                onDone()
                onRequestNotificationPermission()
                engine.connect(accounts)
            },
            onDismiss = { showAccounts = false },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Set up a watch") },
                navigationIcon = { BackButton(onDone) },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StepTitle(1, "Allow Nearby devices", done = nearby)
            Text("OpenBridge talks to the watch over Bluetooth. Nothing works without this permission.", style = MaterialTheme.typography.bodyMedium)
            if (!nearby) {
                Button(onClick = onRequestNearbyPermission) { Text("Allow Nearby devices") }
            }

            StepTitle(2, "Pick your watch", done = state.hasWatch)
            if (!nearby) {
                Text("Allow Nearby devices first to see paired watches.", style = MaterialTheme.typography.bodyMedium)
            } else if (bonded.isEmpty()) {
                Text("No watch is paired with this phone yet. Pair one in the next step.", style = MaterialTheme.typography.bodyMedium)
            }
            if (nearby) for (device in bonded) {
                DeviceRow(device, selected = target?.address == device.rfcommAddress) {
                    engine.connection.selectTarget(TargetDevice(device.rfcommAddress, device.label, "bonded"))
                }
                HorizontalDivider()
            }
            if (target != null) {
                TextButton(onClick = { engine.connection.selectTarget(null) }) { Text("Forget this watch") }
            }

            StepTitle(3, "Pair a new watch", done = state.hasWatch)
            Text(
                "Pair the watch from the phone's Bluetooth settings; the code shows on both devices. " +
                    "A watch that is new or was reset is ready for it. A watch that has another phone: " +
                    "choose Transfer watch on it first, pair it here, then use Phone switching below within two minutes.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(onClick = onOpenBluetoothSettings) { Text("Open Bluetooth settings") }

            StepTitle(4, "Allow notification access", done = listenerEnabled)
            Text("Needed to show the phone's notifications on the watch. You can do this later in Notifications.", style = MaterialTheme.typography.bodyMedium)
            if (!listenerEnabled) {
                OutlinedButton(onClick = onOpenNotificationAccess) { Text("Allow notification access") }
            }

            StepTitle(null, "Is the watch still with another phone?")
            Text(
                "OpenBridge checks the Google accounts of the watch locally, without signing in. " +
                    "For a watch that was moved to this phone by Transfer watch, enter the account it uses.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(onClick = { showAccounts = true }, enabled = target != null) { Text("Phone switching") }

            Spacer(Modifier.size(8.dp))
            Button(
                onClick = {
                    onDone()
                    onRequestNotificationPermission()
                    engine.connect()
                },
                enabled = state.canConnect,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Connect") }
        }
    }
}

/** A step of the setup: its number, its title, and a mark when it is done. [number] null for an optional part. */
@Composable
private fun StepTitle(number: Int?, title: String, done: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
        Text(when { done -> "Done"; number != null -> "$number"; else -> "" }, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(44.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

/** Whether OpenBridge may connect to Bluetooth devices (Android 12+) or needs nothing (before). */
internal fun hasNearbyPermission(context: android.content.Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
