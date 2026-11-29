package org.openbridge.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openbridge.app.bridge.BridgeController
import org.openbridge.app.bridge.LogEntry
import org.openbridge.app.bridge.LogKind
import org.openbridge.app.bridge.ProxyStatus
import org.openbridge.app.bridge.ProxyStatusKind
import org.openbridge.app.bridge.TargetDevice
import org.openbridge.app.bridge.TransportMode
import org.openbridge.app.scan.ScannedDevice
import org.openbridge.app.scan.WatchScanner
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.TcpStreamPairFactory
import org.openbridge.datalayer.session.isActive
import org.openbridge.datalayer.session.label
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    controller: BridgeController,
    scanner: WatchScanner,
    onRequestPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val state by controller.sessionState.collectAsStateWithLifecycle()
    val mode by controller.mode.collectAsStateWithLifecycle()
    val identity by controller.identity.collectAsStateWithLifecycle()
    val target by controller.target.collectAsStateWithLifecycle()
    val devEndpoint by controller.devEndpoint.collectAsStateWithLifecycle()
    val log by controller.log.collectAsStateWithLifecycle()
    val proxyStatus by controller.proxyStatus.collectAsStateWithLifecycle()
    val transferRunning by controller.transferRunning.collectAsStateWithLifecycle()
    val devices by scanner.devices.collectAsStateWithLifecycle()
    val scanning by scanner.scanning.collectAsStateWithLifecycle()
    val scanError by scanner.error.collectAsStateWithLifecycle()
    var watchesOnly by rememberSaveable { mutableStateOf(true) }
    var showTransferAccounts by remember { mutableStateOf(false) }
    val selectedDevice = devices.firstOrNull {
        it.rfcommAddress == target?.address || it.address == target?.address
    }
    val advert = selectedDevice?.advertisement
    val transferAction = transferActionFor(advert)
    val transferButtonLabel = when (transferAction) {
        TransferAction.PAIR -> "Pair watch"
        TransferAction.ASK -> "Ask for transfer"
        null -> "Waiting for transfer mode"
    }

    if (showTransferAccounts) {
        // The accounts of the previous phone-switching connect prefill the field.
        val lastTransferAccounts by controller.lastTransferAccounts.collectAsStateWithLifecycle()
        var accountNames by remember(lastTransferAccounts) { mutableStateOf(lastTransferAccounts) }
        val accounts = accountNames.lineSequence().map(String::trim).filter(String::isNotEmpty).toSet()
        AlertDialog(
            onDismissRequest = { showTransferAccounts = false },
            title = { Text("Match watch accounts") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter the Google account email addresses already on the watch, one per line. OpenBridge checks them locally without signing in.")
                    OutlinedTextField(
                        value = accountNames,
                        onValueChange = { accountNames = it },
                        label = { Text("Account email addresses") },
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Email),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = accounts.isNotEmpty(),
                    onClick = {
                        showTransferAccounts = false
                        controller.connect(accounts)
                    },
                ) { Text("Connect") }
            },
            dismissButton = {
                TextButton(onClick = { showTransferAccounts = false }) { Text("Cancel") }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("OpenBridge") },
                actions = { TextButton(onClick = onOpenSettings) { Text("Settings") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StatusCard(
                state = state,
                identity = identity,
                canConnect = !state.isActive && !transferRunning &&
                    controller.canConnect(mode, target, devEndpoint),
                onConnectTransfer = if (mode == TransportMode.REAL) ({ showTransferAccounts = true }) else null,
                onConnect = {
                    val transfer = mode == TransportMode.REAL &&
                        (transferAction == TransferAction.PAIR || controller.handshake.value.isMigrating)
                    if (transfer) showTransferAccounts = true else controller.connect()
                },
                onDisconnect = controller::disconnect,
                canTransfer = controller.canTransfer() && !transferRunning && transferAction != null,
                transferButtonLabel = transferButtonLabel,
                onTransfer = {
                    scanner.stop()
                    when (transferAction) {
                        TransferAction.PAIR -> controller.pairTransferWatch()
                        TransferAction.ASK -> controller.transferWatch(advert, selectedDevice?.address)
                        null -> Unit
                    }
                },
            )
            ProxyStatusLine(proxyStatus)

            // Transport selection (host-adoption.md PC-5: runtime-selectable link)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Transport", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                FilterChip(
                    selected = mode == TransportMode.REAL,
                    onClick = { controller.setMode(TransportMode.REAL) },
                    label = { Text(TransportMode.REAL.title) },
                )
                if (controller.devTcpAvailable) {
                    FilterChip(
                        selected = mode == TransportMode.DEV_TCP,
                        onClick = { controller.setMode(TransportMode.DEV_TCP) },
                        label = { Text(TransportMode.DEV_TCP.title) },
                    )
                } else {
                    Text("DEV-TCP: debug builds only", style = MaterialTheme.typography.bodySmall)
                }
            }

            if (mode == TransportMode.DEV_TCP) {
                var endpoint by rememberSaveable(devEndpoint) { mutableStateOf(devEndpoint) }
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = {
                        endpoint = it
                        controller.setDevEndpoint(it)
                    },
                    label = { Text("Fake watch host:port") },
                    singleLine = true,
                    isError = TcpStreamPairFactory.parseHostPort(endpoint) == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "On-device dev mode: run the S1.3 testserver on the dev machine and forward the port " +
                        "with `adb reverse tcp:5601 tcp:5601`, then connect to 127.0.0.1:5601.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                // Target picker (REAL: RFCOMM)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Devices", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    FilterChip(selected = watchesOnly, onClick = { watchesOnly = !watchesOnly }, label = { Text("Watches only") })
                    if (scanning) {
                        OutlinedButton(onClick = scanner::stop) { Text("Stop") }
                    } else {
                        Button(onClick = {
                            scanner.prepareScan()
                            if (!scanner.hasScanPermission()) {
                                onRequestPermissions()
                                return@Button
                            }
                            scanner.loadBonded()
                            scanner.start()
                        }) { Text("Scan") }
                    }
                }
                scanError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                val shown = devices
                    .filter { !watchesOnly || it.isWatch || it.bonded }
                    .distinctBy { it.displayKey }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                    if (shown.isEmpty()) {
                        item {
                            Text(
                                if (scanning) "Scanning for Samsung adverts (0x0075)…" else "No devices. Tap Scan.",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    }
                    items(shown, key = { it.displayKey }) { device ->
                        DeviceRow(device, selected = target?.address == device.rfcommAddress) {
                            controller.selectTarget(
                                TargetDevice(
                                    address = device.rfcommAddress,
                                    label = device.label,
                                    source = when {
                                        device.bredrAddress != null -> "BLE advert (derived BR/EDR address)"
                                        device.advertisement != null -> "BLE advert"
                                        else -> "bonded"
                                    },
                                ),
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }

            // Frame log
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Frame log (${log.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = controller::clearLog) { Text("Clear") }
            }
            FrameLog(log, Modifier.weight(1f).fillMaxWidth())
        }
    }
}

@Composable
private fun ProxyStatusLine(status: ProxyStatus) {
    val text = when (status.kind) {
        ProxyStatusKind.DISABLED -> "Proxy off"
        ProxyStatusKind.LISTENING ->
            "Proxy listening · ${status.activeSessions} session(s)"
        ProxyStatusKind.ERROR -> "Proxy error: ${status.error ?: "unknown error"}"
    }
    Text(
        "$text · relayed ${status.relayedBytes} bytes",
        style = MaterialTheme.typography.bodySmall,
        color = if (status.kind == ProxyStatusKind.ERROR) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}

@Composable
private fun StatusCard(
    state: SessionState,
    identity: NodeIdentity,
    canConnect: Boolean,
    onConnectTransfer: (() -> Unit)?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    canTransfer: Boolean,
    transferButtonLabel: String,
    onTransfer: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(12.dp).background(state.dotColor(), CircleShape))
                Text("  ${state.label}", fontWeight = FontWeight.SemiBold)
                Text(
                    "  · node ${identity.nodeId} \"${identity.name}\"",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                when (state) {
                    is SessionState.Connected ->
                        "Peer ${state.peerNodeId ?: "?"} (\"${state.remoteConnect.name}\") via ${state.target}"
                    is SessionState.Connecting ->
                        "Attempt ${state.attempt}, ${state.phase.name.lowercase()}: ${state.target}"
                    is SessionState.Reconnecting ->
                        "Retry ${state.nextAttempt} in ${state.delayMillis} ms — ${state.reason}"
                    is SessionState.Failed -> state.reason
                    SessionState.Idle -> "Pick a transport and connect."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onConnect, enabled = canConnect) { Text("Connect") }
                if (onConnectTransfer != null) {
                    OutlinedButton(onClick = onConnectTransfer, enabled = canConnect) { Text("Phone switching") }
                }
                OutlinedButton(onClick = onDisconnect, enabled = state.isActive) { Text("Disconnect") }
            }
            if (canTransfer) {
                OutlinedButton(onClick = onTransfer) { Text(transferButtonLabel) }
            }
        }
    }
}

@Composable
private fun DeviceRow(device: ScannedDevice, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row {
            Text(device.label, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            device.rssi?.let { Text("$it dBm", style = MaterialTheme.typography.bodySmall) }
        }
        val details = buildString {
            append(device.address)
            if (device.bredrAddress != null) append(" → BR ").append(device.bredrAddress)
            else if (device.bondedAddress != null) append(" · bond ").append(device.bondedAddress)
            if (device.bonded) append(" · bonded")
            device.advertisement?.let { append('\n').append(it.describe()) }
        }
        Text(details, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun FrameLog(entries: List<LogEntry>, modifier: Modifier) {
    val state = rememberLazyListState()
    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) state.animateScrollToItem(entries.size - 1)
    }
    val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    LazyColumn(modifier.background(MaterialTheme.colorScheme.surfaceVariant).padding(6.dp), state = state) {
        items(entries, key = { it.id }) { e ->
            Text(
                "${time.format(Date(e.timeMillis))} ${e.kind.tag()} ${e.text}",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = if (e.kind == LogKind.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun LogKind.tag(): String = when (this) {
    LogKind.IN -> "IN "
    LogKind.OUT -> "OUT"
    LogKind.INFO -> "   "
    LogKind.ERROR -> "ERR"
}

private fun SessionState.dotColor(): Color = when (this) {
    is SessionState.Connected -> Color(0xFF2E7D32)
    is SessionState.Connecting, is SessionState.Reconnecting -> Color(0xFFF9A825)
    is SessionState.Failed -> Color(0xFFC62828)
    SessionState.Idle -> Color(0xFF757575)
}
