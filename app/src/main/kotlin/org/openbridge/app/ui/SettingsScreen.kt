package org.openbridge.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openbridge.app.bridge.BridgeController
import org.openbridge.app.companion.CompanionAssociation
import org.openbridge.datalayer.session.HandshakeConfig
import org.openbridge.datalayer.session.NodeIdentity
import org.openbridge.datalayer.session.NodeIds
import org.openbridge.transport.bt.WearUuids

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    controller: BridgeController,
    association: CompanionAssociation,
    notificationListenerEnabled: () -> Boolean,
    onOpenNotificationListenerSettings: () -> Unit,
    onAssociate: () -> Unit,
    onBack: () -> Unit,
) {
    val target by controller.target.collectAsStateWithLifecycle()
    val identity by controller.identity.collectAsStateWithLifecycle()
    val handshake by controller.handshake.collectAsStateWithLifecycle()
    val seqIdStart by controller.seqIdStart.collectAsStateWithLifecycle()
    val mode by controller.mode.collectAsStateWithLifecycle()
    val proxyEnabled by controller.proxyEnabled.collectAsStateWithLifecycle()
    val companionIdentity by controller.companionIdentity.collectAsStateWithLifecycle()
    val bridgerEnabled by controller.bridgerEnabled.collectAsStateWithLifecycle()
    // Re-read system state whenever the screen resumes (the user may come back from system settings).
    var listenerEnabled by remember { mutableStateOf(notificationListenerEnabled()) }
    var associations by remember { mutableStateOf(association.associatedAddresses()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        listenerEnabled = notificationListenerEnabled()
        associations = association.associatedAddresses()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            IdentitySection(controller, identity, seqIdStart)
            HandshakeSection(controller, handshake)

            Section("Watch internet proxy") {
                SwitchRow(
                    label = "Proxy (watch internet)",
                    checked = proxyEnabled,
                    enabled = mode == org.openbridge.app.bridge.TransportMode.REAL,
                    onChange = controller::setProxyEnabled,
                )
                if (mode != org.openbridge.app.bridge.TransportMode.REAL) {
                    Text("Disabled in Dev TCP mode.", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(
                        "The phone listens for the watch on Flow15 RFCOMM.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Section("Samsung companion identity") {
                SwitchRow(
                    label = "Advertise the Galaxy Watch6 plugin identity",
                    checked = companionIdentity,
                    onChange = controller::setCompanionIdentity,
                )
                Text(
                    "Once the watch has sent its SyncStart, OpenBridge publishes the capability " +
                        "wcs_extension/wcs_extension_for_wearable as com.samsung.wearable.watch6plugin, plus that plugin's " +
                        "trusted-peer entry for com.samsung.android.wcs.extension. The watch's extension uses the capability " +
                        "to pick its phone. Applies on the next connect.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Section("Notification access") {
                Text(if (listenerEnabled) "Notification listener: enabled" else "Notification listener: NOT enabled")
                if (!listenerEnabled) {
                    Button(onClick = onOpenNotificationListenerSettings) { Text("Open notification access settings") }
                }
                SwitchRow(
                    label = "Show phone notifications on the watch",
                    checked = bridgerEnabled,
                    enabled = mode == org.openbridge.app.bridge.TransportMode.REAL,
                    onChange = controller::setBridgerEnabled,
                )
                Text(
                    "Each phone notification is sent to the watch as a data item of Google's notification " +
                        "bridge; the watch shows it, and a dismissal on either side removes it on the other. " +
                        "Ongoing notifications and media controls are left out. Needs notification access.",
                    style = MaterialTheme.typography.bodySmall,
                )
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
        }
    }
}

/** §2.3 identity variables (PC-5). Everything applies on the next connect. */
@Composable
private fun IdentitySection(controller: BridgeController, identity: NodeIdentity, seqIdStart: Long) {
    Section("Local node (§2.3)") {
        var nodeId by rememberSaveable(identity.nodeId) { mutableStateOf(identity.nodeId) }
        var name by rememberSaveable(identity.name) { mutableStateOf(identity.name) }
        var peerAndroidId by rememberSaveable(identity.peerAndroidId) { mutableStateOf(identity.peerAndroidId.toString()) }
        var networkId by rememberSaveable(identity.networkId ?: "") { mutableStateOf(identity.networkId ?: "") }
        var hexLen by rememberSaveable { mutableStateOf(NodeIds.DEFAULT_HEX_LENGTH.toString()) }
        var seqStart by rememberSaveable(seqIdStart) { mutableStateOf(seqIdStart.toString()) }
        var error by rememberSaveable { mutableStateOf<String?>(null) }

        Text("Data-layer RFCOMM UUID: ${WearUuids.DATA_LAYER}", style = MaterialTheme.typography.bodySmall)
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
                        controller.updateIdentity(
                            NodeIdentity(
                                nodeId = parsed,
                                name = name.trim(),
                                peerAndroidId = androidId,
                                networkId = networkId.trim().takeIf { it.isNotEmpty() },
                            ),
                        )
                        controller.updateSeqIdStart(seqStart.trim().toLongOrNull() ?: 0L)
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
                hexLen.toIntOrNull()?.takeIf { it in 1..64 }?.let(controller::regenerateNodeId)
                    ?: run { error = "hex len must be 1..64" }
            }) { Text("Regenerate id") }
        }
        Text(
            "NODE_ID_SOURCE: \"Regenerate\" = random (given hex length); paste a captured/stock id above to test " +
                "random_format_from_capture / reuse_own_stock. Saved values apply on the next connect.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** §3.4 handshake variables (PC-5): every field of HandshakeConfig, empty field = unset (null). */
@Composable
private fun HandshakeSection(controller: BridgeController, config: HandshakeConfig) {
    Section("Handshake overrides (§3.4)") {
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

        Text("Empty field = unset/null (the default for that field). Defaults: docs/samsung/host-adoption.md §3.4.", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(syncVersion, { syncVersion = it }, label = { Text("syncStartVersion") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(rpcGeneration, { rpcGeneration = it }, label = { Text("rpcGeneration") }, singleLine = true, modifier = Modifier.weight(1f))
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
                controller.updateHandshake(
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
            TextButton(onClick = { controller.updateHandshake(HandshakeConfig()) }) { Text("Reset to §3.4 defaults") }
        }
        Text(
            "Current: $config",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}
