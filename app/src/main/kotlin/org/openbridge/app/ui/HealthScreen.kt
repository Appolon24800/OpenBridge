package org.openbridge.app.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.platform.LocalContext
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.datalayer.session.isActive
import java.text.DateFormat
import java.util.Date

/**
 * The Health screen: the permissions of Health Connect, the switch of the write, what of the watch's
 * data is in Health Connect, and the buttons that ask the watch for more.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HealthScreen(
    engine: CompanionEngine,
    onSelect: (Screen) -> Unit,
    onBack: () -> Unit,
) {
    val enabled by engine.healthSettings.enabled.collectAsStateWithLifecycle()
    val write by engine.healthSettings.write.collectAsStateWithLifecycle()
    val health by engine.healthImport.status.collectAsStateWithLifecycle()
    val state by engine.connection.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmRemoval by remember { mutableStateOf(false) }
    var permissionsAtRequest by remember { mutableStateOf<Int?>(null) }
    var permissionRequestUnchanged by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { engine.healthImport.refresh() }

    // Health Connect asks the user, and returns the permissions granted.
    val contract = remember { PermissionController.createRequestPermissionResultContract() }
    val permissionLauncher = rememberLauncherForActivityResult(contract) { granted ->
        engine.log.info("Health Connect: ${granted.size} of ${engine.healthImport.permissions.size} permission(s) granted")
        permissionRequestUnchanged = permissionsAtRequest != null && granted.size == permissionsAtRequest
        permissionsAtRequest = null
        engine.healthImport.refresh()
    }

    if (confirmRemoval) {
        AlertDialog(
            onDismissRequest = { confirmRemoval = false },
            title = { Text("Remove from Health Connect?") },
            text = { Text("Every record OpenBridge wrote into Health Connect is deleted. The next sync writes the data of the watch again.") },
            confirmButton = {
                TextButton(onClick = { confirmRemoval = false; engine.healthImport.removeAll() }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmRemoval = false }) { Text("Cancel") } },
        )
    }

    val available = health.sdk == HealthConnectClient.SDK_AVAILABLE
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Health") },
                navigationIcon = { BackButton(onBack) },
            )
        },
        bottomBar = { AppBottomBar(Screen.Health, onSelect) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Section("Health sync") {
                SwitchRow(
                    label = "Health sync",
                    checked = enabled,
                    onChange = {
                        engine.healthSettings.setEnabled(it)
                        engine.healthImport.refresh()
                    },
                )
                Text(
                    "When on, OpenBridge receives health data from the watch and can write it to Health Connect. " +
                        "When off, received data waits until you turn health sync on again.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Section(if (available) "Health Connect" else "Health Connect is not available") {
                when (health.sdk) {
                    HealthConnectClient.SDK_AVAILABLE -> Unit
                    HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                        Text("Update Health Connect on this phone to write the data of the watch.", style = MaterialTheme.typography.bodySmall)
                    else -> Text("This phone has no Health Connect. The data of the watch is received but not written.", style = MaterialTheme.typography.bodySmall)
                }
                if (available) {
                    StatusRow("Permissions", "${health.granted} of ${health.needed}")
                    if (!health.allGranted) {
                        Text(
                            "Allow OpenBridge to write each kind of data. Health Connect asks for them once.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedButton(onClick = {
                            permissionsAtRequest = health.granted
                            permissionRequestUnchanged = false
                            permissionLauncher.launch(engine.healthImport.permissions)
                        }) { Text("Allow in Health Connect") }
                        if (permissionRequestUnchanged) {
                            Text(
                                "Health Connect did not change the permissions. Open its settings to choose them.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(onClick = {
                                runCatching {
                                    context.startActivity(HealthConnectClient.getHealthConnectManageDataIntent(context))
                                }.onFailure {
                                    context.startActivity(Intent("android.health.connect.action.HEALTH_CONNECT_SETTINGS"))
                                }
                            }) { Text("Open Health Connect settings") }
                        }
                    }
                }
            }
            Section("Write to Health Connect") {
                SwitchRow(
                    label = "Write to Health Connect",
                    checked = write,
                    enabled = available,
                    onChange = {
                        engine.healthSettings.setWrite(it)
                        engine.healthImport.refresh()
                    },
                )
                Text(
                    "When on, the health data the watch's Samsung Health sends goes into Health Connect: steps, distance, " +
                        "active calories, heart rate, heart rate variability, oxygen saturation, respiratory rate, sleep, " +
                        "workouts, floors, weight with body fat, height" +
                        (if (health.skinTemperature) " and skin temperature" else "") +
                        ". Apps read it there under OpenBridge. When off, received chunks wait in OpenBridge.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Section("Status") {
                StatusRow("Last sync", if (health.lastSyncTime > 0L) time(health.lastSyncTime) else "Nothing written yet")
                if (health.storedRecords > 0) StatusRow("Records in Health Connect", health.storedRecords.toString())
                if (health.pending > 0) StatusRow("Waiting to be written", health.pending.toString())
                if (health.busy) StatusRow("Writing", "in progress")
                // What this process did: the service writes before the screen is open, so these stay empty
                // until a chunk arrives while OpenBridge runs.
                if (health.receivedRows > 0 || health.writtenRows > 0 || health.refused > 0 || health.unsupported > 0) {
                    Text("Since OpenBridge started", style = MaterialTheme.typography.titleSmall)
                    StatusRow("Records received", health.receivedRows.toString())
                    StatusRow("Records written", health.records.toString())
                    if (health.duplicates > 0) StatusRow("Already written", health.duplicates.toString())
                    if (health.replaced > 0) StatusRow("Replaced", health.replaced.toString())
                    if (health.removed > 0) StatusRow("Removed", health.removed.toString())
                    if (health.refused > 0) StatusRow("Refused by Health Connect", health.refused.toString())
                    if (health.unsupported > 0) StatusRow("Not supported by this phone", health.unsupported.toString())
                }
                health.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
            Section("In Health Connect from OpenBridge") {
                if (health.counts.isEmpty()) {
                    Text("Nothing yet.")
                } else {
                    for ((type, label) in LABELS) {
                        health.counts[type]?.let { StatusRow(label, it.toString()) }
                    }
                }
            }
            Section("Ask the watch") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { engine.healthImport.requestRun(fromStart = false) }, enabled = state.isActive && enabled) { Text("Sync now") }
                    OutlinedButton(onClick = { engine.healthImport.requestRun(fromStart = true) }, enabled = state.isActive && enabled) { Text("Sync everything again") }
                }
                Text(
                    "The watch is asked while it is connected. A sync brings what changed since the last one. " +
                        "The second button asks for its whole window again; rows already written are recognised.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Section("Reset") {
                OutlinedButton(onClick = { confirmRemoval = true }, enabled = available) { Text("Remove from Health Connect") }
            }
        }
    }
}

/** The record types with the name the screen gives them, in the order of the list. */
private val LABELS: List<Pair<String, String>> = listOf(
    "StepsRecord" to "Steps",
    "DistanceRecord" to "Distance",
    "ActiveCaloriesBurnedRecord" to "Active calories",
    "HeartRateRecord" to "Heart rate",
    "HeartRateVariabilityRmssdRecord" to "Heart rate variability",
    "OxygenSaturationRecord" to "Oxygen saturation",
    "RespiratoryRateRecord" to "Respiratory rate",
    "SleepSessionRecord" to "Sleep",
    "ExerciseSessionRecord" to "Workouts",
    "FloorsClimbedRecord" to "Floors",
    "WeightRecord" to "Weight",
    "BodyFatRecord" to "Body fat",
    "BasalMetabolicRateRecord" to "Basal metabolic rate",
    "HeightRecord" to "Height",
    "SkinTemperatureRecord" to "Skin temperature",
)

private fun time(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(millis))
