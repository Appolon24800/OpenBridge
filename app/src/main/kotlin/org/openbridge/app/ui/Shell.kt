package org.openbridge.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import org.openbridge.app.R
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openbridge.app.companion.CompanionAssociation
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.app.scan.WatchScanner

/** One tab: its screen, its label and its icon. */
private data class Tab(val screen: Screen, val label: String, val icon: Int)

/** The tabs at the bottom of the shell. The Developer screen has none. */
private val TABS = listOf(
    Tab(Screen.Watch, "Watch", R.drawable.ic_tab_watch),
    Tab(Screen.Health, "Health", R.drawable.ic_tab_health),
    Tab(Screen.Notifications, "Notifications", R.drawable.ic_tab_notifications),
    Tab(Screen.Media, "Media", R.drawable.ic_tab_media),
    Tab(Screen.Internet, "Internet", R.drawable.ic_tab_internet),
)

/**
 * The navigation shell: the screen of the router, the system back gesture, and the tabs at the bottom.
 * Each screen brings its own top bar.
 */
@Composable
fun OpenBridgeShell(
    router: Router,
    engine: CompanionEngine,
    scanner: WatchScanner,
    association: CompanionAssociation,
    versionName: String,
    notificationAccess: () -> Boolean,
    onOpenNotificationAccess: () -> Unit,
    onAssociate: () -> Unit,
    onRequestPermissions: () -> Unit,
    /** Asks for the runtime permissions without starting a scan afterwards. */
    onRequestNearbyPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
) {
    val screen by router.current.collectAsStateWithLifecycle()
    val canGoBack by router.canGoBack.collectAsStateWithLifecycle()
    BackHandler(enabled = canGoBack) { router.back() }
    Box(Modifier.fillMaxSize()) {
        when (screen) {
            Screen.Watch -> HomeScreen(
                engine = engine,
                versionName = versionName,
                notificationAccess = notificationAccess,
                onSelect = router::openTab,
                onOpenNotifications = { router.open(Screen.Notifications) },
                onOpenHealth = { router.open(Screen.Health) },
                onOpenMedia = { router.open(Screen.Media) },
                onOpenInternet = { router.open(Screen.Internet) },
                onOpenDeveloper = { router.open(Screen.Developer) },
                onSetUpWatch = { router.open(Screen.Setup) },
                onChangeWatch = { router.open(Screen.Setup) },
                onTapVersion = router::tapVersion,
                onRequestNotificationPermission = onRequestNotificationPermission,
            )
            Screen.Health -> HealthScreen(
                engine = engine,
                onSelect = router::openTab,
                onBack = { router.back() },
            )
            Screen.Notifications -> NotificationsScreen(
                engine = engine,
                notificationAccess = notificationAccess,
                onOpenNotificationAccess = onOpenNotificationAccess,
                onSelect = router::openTab,
                onBack = { router.back() },
            )
            Screen.Setup -> SetupScreen(
                engine = engine,
                scanner = scanner,
                notificationAccess = notificationAccess,
                onOpenNotificationAccess = onOpenNotificationAccess,
                onOpenBluetoothSettings = onOpenBluetoothSettings,
                onRequestNearbyPermission = onRequestNearbyPermission,
                onRequestNotificationPermission = onRequestNotificationPermission,
                onDone = { router.back() },
            )
            Screen.Media -> MediaScreen(
                engine = engine,
                onSelect = router::openTab,
                onBack = { router.back() },
            )
            Screen.Internet -> InternetScreen(
                engine = engine,
                onSelect = router::openTab,
                onBack = { router.back() },
            )
            Screen.Developer -> DeveloperScreen(
                engine = engine,
                scanner = scanner,
                association = association,
                versionName = versionName,
                notificationAccess = notificationAccess,
                onOpenNotificationAccess = onOpenNotificationAccess,
                onAssociate = onAssociate,
                onRequestPermissions = onRequestPermissions,
                onBack = { router.back() },
            )
        }
    }
}

/** The tabs. [onSelect] receives the tab's screen. */
@Composable
fun AppBottomBar(current: Screen, onSelect: (Screen) -> Unit) {
    NavigationBar {
        for (tab in TABS) {
            NavigationBarItem(
                selected = current == tab.screen,
                onClick = { onSelect(tab.screen) },
                icon = { Icon(painterResource(tab.icon), contentDescription = null) },
                label = { Text(tab.label) },
            )
        }
    }
}
