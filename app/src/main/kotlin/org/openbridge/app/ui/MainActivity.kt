package org.openbridge.app.ui

import android.Manifest
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.net.toUri
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.openbridge.app.companion.CompanionAssociation
import org.openbridge.app.engine.LogKind
import org.openbridge.app.engine.engine
import org.openbridge.app.scan.WatchScanner

class MainActivity : ComponentActivity() {
    private lateinit var scanner: WatchScanner
    private lateinit var association: CompanionAssociation
    private var scanAfterPermission = false
    private var nearbyPermissionRequest = false
    private var nearbyDenialCount = 0
    private var notificationPermissionRequested = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val denied = result.filterValues { !it }.keys
            if (denied.isNotEmpty()) engine.log.error("Permissions denied: ${denied.joinToString()}")
            if (denied.any(::isNearbyPermission)) nearbyDenialCount++ else if (result.keys.any(::isNearbyPermission)) nearbyDenialCount = 0
            if (nearbyPermissionRequest && nearbyDenialCount >= 2 && denied.any(::isNearbyPermission) && denied.any { !shouldShowRequestPermissionRationale(it) }) {
                openAppDetailsSettings()
            }
            nearbyPermissionRequest = false
            val resumeScan = scanAfterPermission
            scanAfterPermission = false
            if (resumeScan && scanner.hasScanPermission()) {
                scanner.loadBonded()
                scanner.start()
            } else {
                scanner.loadBonded()
            }
        }

    /** A pairing made from this app (Developer, "Pair watch") ends while this activity stays resumed: list the bond at once. */
    private val bondReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (intent.action == android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                scanner.loadBonded()
            }
        }
    }

    private val associationLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            engine.log.log(
                LogKind.INFO,
                if (result.resultCode == RESULT_OK) "Companion association created" else "Companion association cancelled",
            )
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        scanner = WatchScanner(this)
        association = CompanionAssociation(this)
        scanner.loadBonded()
        // The app is opened: connect when the connection setting is on and nothing runs.
        engine.startIfEnabled()
        val versionName = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""

        setContent {
            OpenBridgeTheme {
                // The shown screen survives the activity being recreated; the rest of the router is rebuilt.
                var screen by rememberSaveable { mutableStateOf(Screen.Watch) }
                val router = remember {
                    Router(
                        initial = screen,
                        developerUnlocked = engine.developer.developerMode.value,
                        onDeveloperUnlocked = engine.developer::unlockDeveloper,
                    )
                }
                LaunchedEffect(router) { router.current.collect { screen = it } }
                OpenBridgeShell(
                    router = router,
                    engine = engine,
                    scanner = scanner,
                    association = association,
                    versionName = versionName,
                    notificationAccess = ::isNotificationListenerEnabled,
                    onOpenNotificationAccess = ::openNotificationListenerSettings,
                    onAssociate = ::startAssociation,
                    onRequestPermissions = { requestNearbyPermissions(scanAfterGrant = true) },
                    onRequestNearbyPermission = { requestNearbyPermissions() },
                    onRequestNotificationPermission = ::requestNotificationPermission,
                    onOpenBluetoothSettings = ::openBluetoothSettings,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            bondReceiver,
            IntentFilter(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    override fun onStop() {
        scanner.stop()
        unregisterReceiver(bondReceiver)
        super.onStop()
    }

    private fun requestNearbyPermissions(scanAfterGrant: Boolean = false) {
        scanAfterPermission = scanAfterGrant
        nearbyPermissionRequest = true
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        permissionLauncher.launch(wanted.toTypedArray())
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || notificationPermissionRequested) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        notificationPermissionRequested = true
        permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
    }

    // Only compares names: the constants are inlined strings, harmless on API 29 and 30.
    @android.annotation.SuppressLint("InlinedApi")
    private fun isNearbyPermission(permission: String): Boolean =
        permission == Manifest.permission.BLUETOOTH_SCAN ||
            permission == Manifest.permission.BLUETOOTH_CONNECT ||
            permission == Manifest.permission.ACCESS_FINE_LOCATION

    private fun openAppDetailsSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
    }

    private fun isNotificationListenerEnabled(): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun openNotificationListenerSettings() {
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun openBluetoothSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            .onFailure { engine.log.error("Cannot open Bluetooth settings: ${it.message}") }
    }

    private fun startAssociation() {
        val address = engine.connection.target.value?.address
        association.associate(
            address,
            onIntentSender = { associationLauncher.launch(IntentSenderRequest.Builder(it).build()) },
            onError = { engine.log.error("Companion association failed: $it") },
        )
    }
}
