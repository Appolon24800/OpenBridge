package org.openbridge.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.app.engine.ProxyStatusKind
import org.openbridge.datalayer.session.SessionState
import org.openbridge.datalayer.session.isActive

/** Internet over Bluetooth: the switch, the proxy state, the bytes relayed, and how to check it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InternetScreen(
    engine: CompanionEngine,
    onSelect: (Screen) -> Unit,
    onBack: () -> Unit,
) {
    val enabled by engine.proxy.enabled.collectAsStateWithLifecycle()
    val status by engine.proxy.status.collectAsStateWithLifecycle()
    val state by engine.connection.state.collectAsStateWithLifecycle()
    val network by engine.proxy.network.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Internet over Bluetooth") },
                navigationIcon = { BackButton(onBack) },
            )
        },
        bottomBar = { AppBottomBar(Screen.Internet, onSelect) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .centeredContentWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
            Section("Share the phone's internet") {
                SwitchRow(
                    label = "Internet over Bluetooth",
                    checked = enabled,
                    onChange = engine.proxy::setEnabled,
                )
                Text(
                    "The watch's apps use the phone's network through OpenBridge while the watch is connected.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Section("Status") {
                StatusRow(
                    "Proxy",
                    proxyStatusText(status, enabled, state.isActive),
                )
                StatusRow("Watch sessions", status.activeSessions.toString())
                StatusRow("Bytes relayed", formatBytes(status.relayedBytes))
                if (status.kind == ProxyStatusKind.LISTENING) {
                    StatusRow("Since the listener started", formatBytes(status.sessionBytes))
                    StatusRow("Phone network in use", networkLabel(network))
                }
            }
            Section("How to check it") {
                Text(
                    "The watch uses this connection only when its own Wi-Fi is off. Turn Wi-Fi off on the " +
                        "watch, open a page or an app that needs the network, and watch the bytes relayed grow.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "The traffic leaves through the phone's default network. A VPN on the phone counts as that network.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            }
        }
    }
}
