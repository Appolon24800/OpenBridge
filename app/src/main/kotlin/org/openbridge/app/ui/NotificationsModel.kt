package org.openbridge.app.ui

/** One app of the Notifications screen. */
data class NotificationAppRow(
    val packageName: String,
    val label: String,
    /** The app posted a notification since OpenBridge was installed, or has one now. */
    val posted: Boolean,
    /** Whether its notifications go to the watch. */
    val allowed: Boolean,
)

/**
 * The rows of the Notifications screen and the apps that cannot be listed because they are gone.
 * Apps that posted come first, each group sorted by label.
 */
data class NotificationAppList(val rows: List<NotificationAppRow>, val uninstalled: Set<String>)

/**
 * Builds the list. [installed] maps every installed package to its label. Posted packages always appear,
 * including system apps without a launcher entry. Other rows come from [launcherPackages]. An app that
 * posted or was switched off but is no longer installed is in [NotificationAppList.uninstalled].
 */
fun notificationAppList(
    seen: Set<String>,
    appsOff: Set<String>,
    installed: Map<String, String>,
    launcherPackages: Set<String> = installed.keys,
): NotificationAppList {
    val gone = (seen + appsOff) - installed.keys
    val posted = (seen - gone).map { row(it, installed, posted = true, appsOff) }.sortedBy { it.label.lowercase() }
    val others = ((installed.keys - seen) intersect launcherPackages)
        .map { row(it, installed, posted = false, appsOff) }
        .sortedBy { it.label.lowercase() }
    return NotificationAppList(posted + others, gone)
}

private fun row(packageName: String, installed: Map<String, String>, posted: Boolean, appsOff: Set<String>) =
    NotificationAppRow(packageName, installed.getValue(packageName), posted, packageName !in appsOff)
