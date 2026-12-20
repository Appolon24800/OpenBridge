package org.openbridge.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openbridge.app.companion.CompanionAssociation
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.app.engine.TargetDevice
import org.openbridge.app.scan.WatchScanner
import org.openbridge.datalayer.session.HandshakeConfig
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.NodeIds
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.isActive
import org.openbridge.datalayer.session.label
import org.openbridge.transport.bt.WearUuids

/**
 * The developer tools, opened by seven taps on the version line of the home screen: the session, the
 * devices, the phone-switching tools, the node identity, the sequence ids, the handshake fields, the
 * capability switches, the association and the frame log.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeveloperScreen(
    engine: CompanionEngine,
    scanner: WatchScanner,
    association: CompanionAssociation,
    versionName: String,
    notificationAccess: () -> Boolean,
    onOpenNotificationAccess: () -> Unit,
    onAssociate: () -> Unit,
    onRequestPermissions: () -> Unit,
    onBack: () -> Unit,
) {
    val state by engine.connection.state.collectAsStateWithLifecycle()
    val target by engine.connection.target.collectAsStateWithLifecycle()
    val identity by engine.developer.identity.collectAsStateWithLifecycle()
    val handshake by engine.developer.handshake.collectAsStateWithLifecycle()
    val seqIdStart by engine.developer.seqIdStart.collectAsStateWithLifecycle()
    val companionIdentity by engine.developer.companionIdentity.collectAsStateWithLifecycle()
    val pluginHandshake by engine.developer.pluginHandshake.collectAsStateWithLifecycle()
    val phoneName by engine.developer.phoneName.collectAsStateWithLifecycle()
    val singleAttempt by engine.developer.singleAttempt.collectAsStateWithLifecycle()
    val frameDumps by engine.developer.frameDumps.collectAsStateWithLifecycle()
    val lastTransferAccounts by engine.developer.lastTransferAccounts.collectAsStateWithLifecycle()
    val transferRunning by engine.connection.transferRunning.collectAsStateWithLifecycle()
    val log by engine.log.entries.collectAsStateWithLifecycle()
    val devices by scanner.devices.collectAsStateWithLifecycle()
    val scanning by scanner.scanning.collectAsStateWithLifecycle()
    val scanError by scanner.error.collectAsStateWithLifecycle()
    // System state, re-read whenever the screen resumes.
    var listenerEnabled by remember { mutableStateOf(notificationAccess()) }
    var associations by remember { mutableStateOf(association.associatedAddresses()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        listenerEnabled = notificationAccess()
        associations = association.associatedAddresses()
        scanner.loadBonded()
    }
    var watchesOnly by rememberSaveable { mutableStateOf(true) }
    var showTransferAccounts by remember { mutableStateOf(false) }

    val selectedDevice = devices.firstOrNull { it.rfcommAddress == target?.address || it.address == target?.address }
    val advert = selectedDevice?.advertisement
    val transferAction = transferActionFor(advert)

    if (showTransferAccounts) {
        // The accounts of the previous phone-switching connect prefill the field.
        TransferAccountsDialog(
            lastAccounts = lastTransferAccounts,
            onConfirm = { accounts ->
                showTransferAccounts = false
                engine.connect(accounts)
            },
            onDismiss = { showTransferAccounts = false },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Developer") },
                navigationIcon = { BackButton(onBack) },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .centeredContentWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
            SessionSection(engine, state, target, identity, transferRunning, onPhoneSwitching = { showTransferAccounts = true })

            Section("Devices") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    if (target != null) {
                        TextButton(onClick = { engine.connection.selectTarget(null) }) { Text("Forget") }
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
                                if (scanning) "Scanning for Samsung adverts (0x0075)..." else "No devices. Tap Scan.",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    }
                    items(shown, key = { it.displayKey }) { device ->
                        DeviceRow(device, selected = target?.address == device.rfcommAddress) {
                            if (device.hasClassicAddress) {
                                engine.connection.selectTarget(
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
                            } else {
                                engine.log.error(
                                    "Not usable as the watch: ${device.label} shows only its rotating Bluetooth LE " +
                                        "address ${device.address}. Pair the watch, then select its bonded entry.",
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    OutlinedButton(
                        onClick = engine::pairWatch,
                        enabled = target != null && !transferRunning && !state.isActive,
                    ) { Text("Pair watch") }
                    OutlinedButton(
                        onClick = {
                            scanner.stop()
                            engine.requestTransfer(advert, selectedDevice?.address)
                        },
                        enabled = engine.connection.canTransfer() && !transferRunning && transferAction != null,
                    ) { Text("Ask for transfer") }
                }
                Text(
                    when (transferAction) {
                        TransferAction.PAIR -> "The watch advertises its switching mode: pair it, then Phone switching within two minutes."
                        TransferAction.ASK -> "The watch accepts a transfer request now."
                        null -> "Phone switching over GATT needs a live advert of mode 3 or 4 (scan with the watch nearby)."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Section("Transport") {
                Text("Data-layer RFCOMM UUID: ${WearUuids.DATA_LAYER}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Text("One secure RFCOMM try per attempt; the session reconnects with backoff up to a minute.", style = MaterialTheme.typography.bodySmall)
            }

            IdentitySection(engine, identity, seqIdStart)
            HandshakeSection(engine, handshake, singleAttempt)

            Section("Samsung companion identity") {
                SwitchRow(
                    label = "Advertise the Galaxy Watch6 plugin identity",
                    checked = companionIdentity,
                    onChange = engine.developer::setCompanionIdentity,
                )
                Text(
                    "Once the watch has sent its SyncStart, OpenBridge publishes the capability " +
                        "wcs_extension/wcs_extension_for_wearable as com.samsung.wearable.watch6plugin, plus that plugin's " +
                        "trusted-peer entry for com.samsung.android.wcs.extension. The watch's extension uses the capability " +
                        "to pick its phone. Applies on the next connect.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Section("Phone name on the watch") {
                SwitchRow(
                    label = "Plugin handshake",
                    checked = pluginHandshake,
                    onChange = engine.developer::setPluginHandshake,
                )
                var name by rememberSaveable(phoneName) { mutableStateOf(phoneName) }
                OutlinedTextField(
                    name,
                    { name = it },
                    label = { Text("Phone name (empty = the model of the phone)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { engine.developer.setPhoneName(name) }, enabled = name.trim() != phoneName) { Text("Save name") }
                Text(
                    "After each connect OpenBridge sends the opening messages of the stock plugin, and the watch keeps " +
                        "this name for this phone; empty means the model of the phone.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Section("Frame log and dumps") {
                SwitchRow(
                    label = "Log every frame, here and in a CSV dump per session (files/sessions, newest 30 kept). Uses battery.",
                    checked = frameDumps,
                    onChange = { on ->
                        engine.developer.setFrameDumps(on)
                        if (on) engine.startFrameDump() else engine.stopFrameDump()
                    },
                )
                engine.currentDumpFile?.let { Text("Writing ${it.name}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Log (${log.size})", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = engine.log::clear) { Text("Clear") }
                }
                FrameLog(log, Modifier.fillMaxWidth().heightIn(max = 360.dp))
            }

            Section("Notification access") {
                Text(if (listenerEnabled) "Notification listener: enabled" else "Notification listener: NOT enabled")
                if (!listenerEnabled) {
                    Button(onClick = onOpenNotificationAccess) { Text("Open notification access settings") }
                }
            }

            Section("Companion association") {
                if (!association.isAvailable) {
                    Text("CompanionDeviceManager is not available on this device.")
                } else {
                    Text(
                        if (associations.isEmpty()) "No associations" else "Associated: ${associations.joinToString()}",
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        target?.let { "Request a COMPANION_DEVICE_WATCH association for ${it.label} (${it.address})." }
                            ?: "No target selected: the system dialog will list nearby watches by name.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(onClick = onAssociate) { Text("Associate watch") }
                }
            }

            Text("OpenBridge $versionName", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** The session: its state, the Connect and Disconnect buttons, and the entry to phone switching. */
@Composable
private fun SessionSection(
    engine: CompanionEngine,
    state: SessionState,
    target: TargetDevice?,
    identity: NodeIdentity,
    transferRunning: Boolean,
    onPhoneSwitching: () -> Unit,
) {
    Section("Session") {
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
                is SessionState.Connected -> "Peer ${state.peerNodeId ?: "?"} (\"${state.remoteConnect.name}\") via ${state.target}"
                is SessionState.Connecting -> "Attempt ${state.attempt}, ${state.phase.name.lowercase()}: ${state.target}"
                is SessionState.Reconnecting -> "Retry ${state.nextAttempt} in ${state.delayMillis} ms: ${state.reason}"
                is SessionState.Failed -> state.reason
                SessionState.Idle -> if (target == null) "No watch selected." else "Idle. Pick Scan to see the watch's advert."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { engine.connect() }, enabled = !state.isActive && !transferRunning && target != null) { Text("Connect") }
                OutlinedButton(onClick = engine::disconnect, enabled = state.isActive) { Text("Disconnect") }
            }
            OutlinedButton(onClick = onPhoneSwitching, enabled = !state.isActive && !transferRunning && target != null) { Text("Phone switching") }
        }
    }
}

/** Section 2.3 identity variables. Everything applies on the next connect. */
@Composable
private fun IdentitySection(engine: CompanionEngine, identity: NodeIdentity, seqIdStart: Long) {
    Section("Local node (2.3)") {
        var nodeId by rememberSaveable(identity.nodeId) { mutableStateOf(identity.nodeId) }
        var name by rememberSaveable(identity.name) { mutableStateOf(identity.name) }
        var peerAndroidId by rememberSaveable(identity.peerAndroidId) { mutableStateOf(identity.peerAndroidId.toString()) }
        var networkId by rememberSaveable(identity.networkId ?: "") { mutableStateOf(identity.networkId ?: "") }
        var hexLen by rememberSaveable { mutableStateOf(NodeIds.DEFAULT_HEX_LENGTH.toString()) }
        var seqStart by rememberSaveable(seqIdStart) { mutableStateOf(seqIdStart.toString()) }
        var error by rememberSaveable { mutableStateOf<String?>(null) }

        OutlinedTextField(nodeId, { nodeId = it.trim().lowercase() }, label = { Text("Node id (hex)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(name, { name = it }, label = { Text("Node name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(peerAndroidId, { peerAndroidId = it }, label = { Text("peerAndroidId (0 = none)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(networkId, { networkId = it }, label = { Text("networkId (empty = node id)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(seqStart, { seqStart = it }, label = { Text("Sync-table seq-id start (SEQ_ID_START)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val parsed = NodeIds.normalize(nodeId)
                val androidId = peerAndroidId.trim().toLongOrNull()
                when {
                    nodeId.isBlank() -> error = "Node id must not be empty"
                    parsed == null -> error = "Node id must be lowercase hex"
                    name.isBlank() -> error = "Node name must not be empty"
                    androidId == null -> error = "peerAndroidId must be a number"
                    seqStart.trim().toLongOrNull() == null -> error = "Seq-id start must be a number"
                    else -> {
                        error = null
                        engine.developer.updateIdentity(
                            NodeIdentity(nodeId = parsed, name = name.trim(), peerAndroidId = androidId, networkId = networkId.trim().takeIf { it.isNotEmpty() }),
                        )
                        engine.developer.updateSeqIdStart(seqStart.trim().toLongOrNull() ?: 0L)
                    }
                }
            }) { Text("Save identity") }
            OutlinedTextField(
                hexLen,
                { hexLen = it },
                label = { Text("hex len") },
                singleLine = true,
                modifier = Modifier.size(width = 96.dp, height = 56.dp),
            )
            OutlinedButton(onClick = {
                hexLen.toIntOrNull()?.takeIf { it in 1..64 }?.let(engine.developer::regenerateNodeId)
                    ?: run { error = "hex len must be 1..64" }
            }) { Text("Regenerate id") }
        }
        Text(
            "Paste a captured stock node id above to act as that phone. Saved values apply on the next connect.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Section 3.4 handshake variables: every field of HandshakeConfig. An empty field is unset. */
@Composable
private fun HandshakeSection(engine: CompanionEngine, config: HandshakeConfig, singleAttempt: Boolean) {
    Section("Handshake overrides (3.4)") {
        var syncVersion by rememberSaveable(config.syncStartVersion) { mutableStateOf(config.syncStartVersion.toString()) }
        var unknown4 by rememberSaveable(config.unknown4) { mutableStateOf(config.unknown4?.toString() ?: "") }
        var peerVersion by rememberSaveable(config.peerVersion) { mutableStateOf(config.peerVersion?.toString() ?: "") }
        var peerMinVersion by rememberSaveable(config.peerMinimumVersion) { mutableStateOf(config.peerMinimumVersion?.toString() ?: "") }
        var timeout by rememberSaveable(config.handshakeTimeoutMillis) { mutableStateOf(config.handshakeTimeoutMillis?.toString() ?: "") }
        var cloudSeqId by rememberSaveable(config.cloudSeqId) { mutableStateOf(config.cloudSeqId?.toString() ?: "") }
        var heartbeatMs by rememberSaveable(config.heartbeatIntervalMillis) { mutableStateOf(config.heartbeatIntervalMillis?.toString() ?: "") }
        var peerTimeoutMs by rememberSaveable(config.peerTimeoutMillis) { mutableStateOf(config.peerTimeoutMillis?.toString() ?: "") }
        var rpcGeneration by rememberSaveable(config.rpcGeneration) { mutableStateOf(config.rpcGeneration.toString()) }
        var maxPiece by rememberSaveable(config.maxOutboundPieceSize) { mutableStateOf(config.maxOutboundPieceSize?.toString() ?: "") }
        var sendConnectFirst by rememberSaveable(config.sendConnectFirst) { mutableStateOf(config.sendConnectFirst) }
        var isMigrating by rememberSaveable(config.isMigrating) { mutableStateOf(config.isMigrating) }
        var sendSyncStart by rememberSaveable(config.sendSyncStart) { mutableStateOf(config.sendSyncStart) }
        var heartbeatAfterRpc by rememberSaveable(config.heartbeatAfterRpc) { mutableStateOf(config.heartbeatAfterRpc) }
        var error by rememberSaveable { mutableStateOf<String?>(null) }

        fun int(text: String): Int? = text.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
        fun long(text: String): Long? = text.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()

        Text("Empty field = unset (the default for that field). Defaults: docs/samsung/host-adoption.md section 3.4.", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(syncVersion, { syncVersion = it }, label = { Text("syncStartVersion") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(rpcGeneration, { rpcGeneration = it }, label = { Text("rpcGeneration (not used: RPCs take a stored generation per process)") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(unknown4, { unknown4 = it }, label = { Text("Connect.unknown4") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(cloudSeqId, { cloudSeqId = it }, label = { Text("cloudSeqId") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(peerVersion, { peerVersion = it }, label = { Text("peerVersion") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(peerMinVersion, { peerMinVersion = it }, label = { Text("peerMinVersion") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(heartbeatMs, { heartbeatMs = it }, label = { Text("heartbeatMs") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(peerTimeoutMs, { peerTimeoutMs = it }, label = { Text("peerTimeoutMs") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        OutlinedTextField(timeout, { timeout = it }, label = { Text("handshakeTimeoutMs") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(maxPiece, { maxPiece = it }, label = { Text("maxOutboundPiece (empty = no splitting)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        SwitchRow("sendConnectFirst (phone sends Connect first)", sendConnectFirst) { sendConnectFirst = it }
        SwitchRow("isMigrating (phone-switching session)", isMigrating) { isMigrating = it }
        SwitchRow("sendSyncStart (answer peer's Connect with SyncStart)", sendSyncStart) { sendSyncStart = it }
        SwitchRow("heartbeatAfterRpc (empty Heartbeat after every inbound RPC)", heartbeatAfterRpc) { heartbeatAfterRpc = it }
        SwitchRow("singleAttempt (end a session after its first failed reconnect)", singleAttempt, onChange = engine.developer::setSingleAttempt)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val ints = listOf(syncVersion, rpcGeneration, unknown4, peerVersion, peerMinVersion, maxPiece)
                val longs = listOf(cloudSeqId, heartbeatMs, peerTimeoutMs, timeout)
                if (ints.any { it.isNotBlank() && int(it) == null } || longs.any { it.isNotBlank() && long(it) == null }) {
                    error = "Some fields are not valid numbers"
                    return@Button
                }
                error = null
                engine.developer.updateHandshake(
                    HandshakeConfig(
                        syncStartVersion = int(syncVersion) ?: 2,
                        unknown4 = int(unknown4),
                        peerVersion = int(peerVersion),
                        peerMinimumVersion = int(peerMinVersion),
                        sendConnectFirst = sendConnectFirst,
                        isMigrating = isMigrating,
                        sendSyncStart = sendSyncStart,
                        cloudSeqId = long(cloudSeqId),
                        heartbeatAfterRpc = heartbeatAfterRpc,
                        heartbeatIntervalMillis = long(heartbeatMs)?.takeIf { it > 0 },
                        peerTimeoutMillis = long(peerTimeoutMs)?.takeIf { it > 0 },
                        rpcGeneration = int(rpcGeneration) ?: 1,
                        maxOutboundPieceSize = int(maxPiece)?.takeIf { it > 0 },
                        handshakeTimeoutMillis = long(timeout)?.takeIf { it > 0 },
                    ),
                )
            }) { Text("Apply handshake") }
            TextButton(onClick = { engine.developer.updateHandshake(HandshakeConfig()) }) { Text("Reset to 3.4 defaults") }
        }
        Text(
            "Current: $config",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
