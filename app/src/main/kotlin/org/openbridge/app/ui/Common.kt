package org.openbridge.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.openbridge.app.engine.LogEntry
import org.openbridge.app.engine.LogKind
import org.openbridge.app.scan.ScannedDevice
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A back button as the navigation icon of a top bar. */
@Composable
fun BackButton(onBack: () -> Unit) {
    TextButton(onClick = onBack) { Text("Back") }
}

/** A titled card. */
@Composable
fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** A switch with its label on the left. */
@Composable
fun SwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** A label and its value on one line. */
@Composable
fun StatusRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
    }
}

/** One scanned or bonded device. */
@Composable
fun DeviceRow(device: ScannedDevice, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row {
            RadioButton(selected = selected, onClick = null)
            Text(device.label, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, modifier = Modifier.weight(1f))
            device.rssi?.let { Text("$it dBm", style = MaterialTheme.typography.bodySmall) }
        }
        val details = buildString {
            append(device.rfcommAddress)
            if (device.bredrAddress != null && device.bredrAddress != device.rfcommAddress) {
                append(" (advert address ").append(device.address).append(")")
            }
            if (device.bonded) append(" · bonded")
            if (!device.hasClassicAddress) append(" · Bluetooth LE address only, unusable until the watch is paired")
            device.advertisement?.let { append('\n').append(it.describe()) }
        }
        Text(details, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

/** The app log, newest line last, scrolling to the end as lines arrive. */
@Composable
fun FrameLog(entries: List<LogEntry>, modifier: Modifier) {
    val state = rememberLazyListState()
    LaunchedEffect(entries.lastOrNull()?.id) {
        if (entries.isNotEmpty()) state.animateScrollToItem(entries.size - 1)
    }
    val time = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT) }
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

/** Keeps long screens readable on tablets and in landscape. Put this on the scrollable content. */
fun Modifier.centeredContentWidth() = fillMaxWidth().widthIn(max = 600.dp)

/**
 * The accounts of the watch for a phone-switching connection: one Google account email per line,
 * prefilled with the accounts of the last attempt.
 */
@Composable
fun TransferAccountsDialog(
    lastAccounts: String,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var accountNames by remember(lastAccounts) { mutableStateOf(lastAccounts) }
    val accounts = accountNames.lineSequence().map(String::trim).filter(String::isNotEmpty).toSet()
    AlertDialog(
        onDismissRequest = onDismiss,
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
            TextButton(enabled = accounts.isNotEmpty(), onClick = { onConfirm(accounts) }) { Text("Connect") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

fun LogKind.tag(): String = when (this) {
    LogKind.IN -> "IN "
    LogKind.OUT -> "OUT"
    LogKind.INFO -> "   "
    LogKind.ERROR -> "ERR"
}
