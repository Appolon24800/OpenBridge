package org.openbridge.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.openbridge.app.companion.CompanionAssociation
import org.openbridge.app.engine.CompanionEngine
import org.openbridge.app.scan.WatchScanner

/** The tabs at the bottom of the shell. The Developer screen has none. */
private val TABS = listOf(Screen.Watch to "Watch", Screen.Internet to "Internet")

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
                onOpenInternet = { router.open(Screen.Internet) },
                onOpenDeveloper = { router.open(Screen.Developer) },
                // Until the setup screen of stage 2 exists, the watch is picked in the device list.
                onSetUpWatch = { router.open(Screen.Developer) },
                onTapVersion = router::tapVersion,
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
        for ((screen, label) in TABS) {
            NavigationBarItem(
                selected = current == screen,
                onClick = { onSelect(screen) },
                icon = {},
                label = { Text(label) },
            )
        }
    }
}
