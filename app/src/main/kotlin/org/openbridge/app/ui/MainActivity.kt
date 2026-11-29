package org.openbridge.app.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import org.openbridge.app.bridge
import org.openbridge.app.bridge.LogKind
import org.openbridge.app.companion.CompanionAssociation
import org.openbridge.app.scan.WatchScanner

class MainActivity : ComponentActivity() {
    private lateinit var scanner: WatchScanner
    private lateinit var association: CompanionAssociation
    private var scanAfterPermission = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val denied = result.filterValues { !it }.keys
            if (denied.isNotEmpty()) bridge.log(LogKind.ERROR, "Permissions denied: ${denied.joinToString()}")
            val resumeScan = scanAfterPermission
            scanAfterPermission = false
            if (resumeScan && scanner.hasScanPermission()) {
                scanner.loadBonded()
                scanner.start()
            } else {
                scanner.loadBonded()
            }
        }

    private val associationLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            bridge.log(
                LogKind.INFO,
                if (result.resultCode == RESULT_OK) "Companion association created" else "Companion association cancelled",
            )
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        scanner = WatchScanner(this)
        association = CompanionAssociation(this)
        if (savedInstanceState == null) requestRuntimePermissions()
        scanner.loadBonded()

        setContent {
            OpenBridgeTheme {
                var showSettings by rememberSaveable { mutableStateOf(false) }
                BackHandler(enabled = showSettings) { showSettings = false }
                if (showSettings) {
                    SettingsScreen(
                        controller = bridge,
                        association = association,
                        notificationListenerEnabled = { isNotificationListenerEnabled() },
                        onOpenNotificationListenerSettings = ::openNotificationListenerSettings,
                        onAssociate = ::startAssociation,
                        onBack = { showSettings = false },
                    )
                } else {
                    MainScreen(
                        controller = bridge,
                        scanner = scanner,
                        onRequestPermissions = { requestRuntimePermissions(scanAfterGrant = true) },
                        onOpenSettings = { showSettings = true },
                    )
                }
            }
        }
    }

    override fun onStop() {
        scanner.stop()
        super.onStop()
    }

    private fun requestRuntimePermissions(scanAfterGrant: Boolean = false) {
        scanAfterPermission = scanAfterGrant
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(wanted.toTypedArray())
    }

    private fun isNotificationListenerEnabled(): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun openNotificationListenerSettings() {
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun startAssociation() {
        val address = bridge.target.value?.address
        association.associate(
            address,
            onIntentSender = { associationLauncher.launch(IntentSenderRequest.Builder(it).build()) },
            onError = { bridge.log(LogKind.ERROR, "Companion association failed: $it") },
        )
    }
}
