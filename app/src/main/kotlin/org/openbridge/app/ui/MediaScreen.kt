package org.openbridge.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.bridges.MediaState
import org.openbridge.datalayer.media.MediaCommand

/**
 * The Media screen: the switch, the session the phone plays, and buttons that run the same commands
 * the watch sends, to check the bridge without the watch.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaScreen(
    engine: CompanionEngine,
    onSelect: (Screen) -> Unit,
    onBack: () -> Unit,
) {
    val enabled by engine.mediaSettings.enabled.collectAsStateWithLifecycle()
    val developerMode by engine.developer.developerMode.collectAsStateWithLifecycle()
    val state by engine.mediaState.collectAsStateWithLifecycle()
    var displayedState by remember { mutableStateOf<MediaState?>(null) }
    LaunchedEffect(state) { displayedState = state }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(engine, lifecycleOwner) {
        var acquired = false
        fun acquire() {
            if (!acquired) {
                engine.acquireMedia()
                acquired = true
            }
        }
        fun release() {
            if (acquired) {
                engine.releaseMedia()
                acquired = false
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> acquire()
                Lifecycle.Event.ON_STOP -> release()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) acquire()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            release()
        }
    }

    // PlaybackState positions are snapshots. Refresh only while this screen is visible and playing.
    LaunchedEffect(displayedState?.playing, displayedState?.speed) {
        while (displayedState?.playing == true) {
            kotlinx.coroutines.delay(1_000L)
            val current = displayedState ?: break
            if (!current.playing) break
            val next = (current.positionMillis + (current.speed * 1_000L).toLong())
                .coerceAtLeast(0L)
                .let { position ->
                    if (current.durationMillis >= 0L) position.coerceAtMost(current.durationMillis) else position
                }
            displayedState = current.copy(positionMillis = next)
        }
    }
    val stateForDisplay = displayedState

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Media control") },
                navigationIcon = { BackButton(onBack) },
            )
        },
        bottomBar = { AppBottomBar(Screen.Media, onSelect) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Section("Control the phone's playback from the watch") {
                SwitchRow(
                    label = "Media control",
                    checked = enabled,
                    onChange = engine.mediaSettings::setEnabled,
                )
                Text(
                    "While the watch is connected, its media screen shows what the phone plays and can play, pause, " +
                        "skip and change the phone's volume.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Section("What the phone plays") {
                val current = stateForDisplay
                if (current == null) {
                    Text("No media session on the phone. Start playback in an app.")
                } else {
                    StatusRow("Title", current.title.ifBlank { "-" })
                    StatusRow("Artist", current.artist.ifBlank { "-" })
                    StatusRow("App", current.applicationLabel.ifBlank { current.packageName })
                    StatusRow("State", if (current.playing) "Playing" else "Paused")
                    StatusRow("Position", "${current.positionMillis / 1000} s of ${current.durationMillis / 1000} s")
                    StatusRow("Volume", "${current.volume} of ${current.maxVolume}${if (current.muted) " (muted)" else ""}")
                }
            }
            Section("Check the commands") {
                Text(
                    "These buttons run the commands the watch sends on the phone's session.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { engine.mediaCommand(MediaCommand.Play(true)) }, enabled = stateForDisplay != null) { Text("Play") }
                    OutlinedButton(onClick = { engine.mediaCommand(MediaCommand.Play(false)) }, enabled = stateForDisplay != null) { Text("Pause") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { engine.mediaCommand(MediaCommand.SeekToPrevious) }, enabled = stateForDisplay != null) { Text("Previous") }
                    OutlinedButton(onClick = { engine.mediaCommand(MediaCommand.SeekToNext) }, enabled = stateForDisplay != null) { Text("Next") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { engine.mediaCommand(MediaCommand.DecreaseDeviceVolume) }) { Text("Volume down") }
                    OutlinedButton(onClick = { engine.mediaCommand(MediaCommand.IncreaseDeviceVolume) }) { Text("Volume up") }
                }
            }
            // Protocol detail, for the developer only.
            if (developerMode) Section("Wire") {
                Text(
                    "The watch's media app finds the phone by the capability adaptive_media_bridging, sends its " +
                        "subscription on /adaptive_media_bridging/rpc/watch_request and gets the sessions on " +
                        "/adaptive_media_bridging/rpc/media_update.",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}
