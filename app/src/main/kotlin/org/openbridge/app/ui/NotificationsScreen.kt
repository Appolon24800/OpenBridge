package org.openbridge.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.core.graphics.createBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openbridge.app.engine.CompanionEngine

/**
 * The Notifications screen: the master switch, the state of the notification access, and one line per
 * app with a switch. Apps that posted a notification come first, then the other installed apps.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationsScreen(
    engine: CompanionEngine,
    notificationAccess: () -> Boolean,
    onOpenNotificationAccess: () -> Unit,
    onSelect: (Screen) -> Unit,
    onBack: () -> Unit,
) {
    val enabled by engine.notification.enabled.collectAsStateWithLifecycle()
    val appsOff by engine.notification.rules.appsOff.collectAsStateWithLifecycle()
    val seen by engine.notification.rules.seenApps.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Every installed app with its label: read off the main thread, since there are many.
    val installed by produceState<Map<String, String>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { installedApps(context) }
    }
    val launcherPackages by produceState<Set<String>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { launcherApps(context) }
    }
    // System state, re-read whenever the screen resumes (the user may come back from system settings).
    var listenerEnabled by remember { mutableStateOf(notificationAccess()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { listenerEnabled = notificationAccess() }

    // Until the installed apps are known, only the apps that posted are shown, by package name.
    val list = remember(seen, appsOff, installed, launcherPackages) {
        if (installed != null && launcherPackages != null) notificationAppList(seen, appsOff, installed!!, launcherPackages!!)
        else null
    }
    val rows = list?.rows ?: seen.orEmpty().sorted().map { NotificationAppRow(it, it, posted = true, allowed = it !in appsOff) }
    LaunchedEffect(list?.uninstalled) {
        // An app that posted or was switched off and is no longer installed is forgotten.
        list?.uninstalled?.takeIf { it.isNotEmpty() }?.let { engine.notification.rules.forget(it) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Notifications") },
                navigationIcon = { BackButton(onBack) },
            )
        },
        bottomBar = { AppBottomBar(Screen.Notifications, onSelect) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            item {
                ListItem(
                    headlineContent = { Text("Show phone notifications on the watch") },
                    supportingContent = {
                        Text(
                            "Each phone notification appears on the watch. A dismissal on one side removes it on the other. " +
                                "Ongoing notifications and media controls stay on the phone.",
                        )
                    },
                    trailingContent = { Switch(checked = enabled, onCheckedChange = null) },
                    modifier = Modifier.toggleable(
                        value = enabled,
                        role = Role.Switch,
                        onValueChange = engine.notification::setEnabled,
                    ),
                )
            }
            item {
                ListItem(
                    headlineContent = { Text("Notification access") },
                    supportingContent = {
                        Text(if (listenerEnabled) "OpenBridge may read the phone's notifications." else "OpenBridge cannot read the phone's notifications until it is allowed.")
                    },
                    trailingContent = {
                        if (!listenerEnabled) TextButton(onClick = onOpenNotificationAccess) { Text("Allow") }
                    },
                )
            }
            item {
                val posted = rows.count { it.posted }
                Text(
                    when {
                        installed == null -> "Apps that posted notifications: $posted. Reading the installed apps..."
                        posted == 0 -> "Apps. No app has posted a notification yet."
                        else -> "Apps that posted notifications: $posted, then the other installed apps."
                    },
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
                )
            }
            items(rows, key = { it.packageName }) { row ->
                AppRow(row) { allowed -> engine.notification.setAppAllowed(row.packageName, allowed) }
            }
        }
    }
}

/** One installed app: its icon, its name and package, and whether its notifications go to the watch. */
@Composable
private fun AppRow(row: NotificationAppRow, onCheckedChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    // Keep icons across lazy-list disposal and load them away from the main thread.
    val icon by produceState<ImageBitmap?>(initialValue = null, row.packageName) {
        value = cachedAppIcon(context.packageManager, row.packageName)
    }
    ListItem(
        headlineContent = { Text(row.label) },
        supportingContent = { Text(row.packageName) },
        leadingContent = {
            val bitmap = icon
            if (bitmap != null) {
                Image(bitmap = bitmap, contentDescription = null, modifier = Modifier.size(40.dp))
            } else {
                androidx.compose.foundation.layout.Spacer(Modifier.size(40.dp))
            }
        },
        trailingContent = { Switch(checked = row.allowed, onCheckedChange = null) },
        modifier = Modifier.toggleable(
            value = row.allowed,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        ),
    )
}

/** Every installed app: package name to label. */
internal fun installedApps(context: Context): Map<String, String> {
    val pm = context.packageManager
    @Suppress("DEPRECATION")
    return pm.getInstalledApplications(0)
        .map { info -> info.packageName to appLabel(pm, info) }
        .toMap()
}

/** Packages that have a launcher entry are the manageable default list. */
internal fun launcherApps(context: Context): Set<String> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(intent, 0)
        .mapNotNull { resolve -> resolve.activityInfo?.applicationInfo?.packageName }
        .toSet()
}

private fun appLabel(pm: PackageManager, info: ApplicationInfo): String =
    runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName)

/** The app's icon drawn into a bitmap, or null when it cannot be loaded. */
internal fun appIcon(pm: PackageManager, packageName: String, sizePixels: Int): ImageBitmap? = runCatching {
    val bitmap = createBitmap(sizePixels, sizePixels, Bitmap.Config.ARGB_8888)
    drawable(pm, packageName).let { drawable: Drawable ->
        drawable.setBounds(0, 0, sizePixels, sizePixels)
        drawable.draw(Canvas(bitmap))
    }
    bitmap.asImageBitmap()
}.getOrNull()

private val iconCache = LruCache<String, ImageBitmap>(ICON_CACHE_SIZE)

private suspend fun cachedAppIcon(pm: PackageManager, packageName: String): ImageBitmap? {
    synchronized(iconCache) { iconCache.get(packageName) }?.let { return it }
    val loaded = withContext(Dispatchers.IO) { appIcon(pm, packageName, ICON_PIXELS) } ?: return null
    synchronized(iconCache) { iconCache.put(packageName, loaded) }
    return loaded
}

private fun drawable(pm: PackageManager, packageName: String): Drawable = pm.getApplicationIcon(packageName)

private const val ICON_PIXELS = 96
private const val ICON_CACHE_SIZE = 64
