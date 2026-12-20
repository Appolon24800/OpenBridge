package org.openbridge.app.ui

import org.openbridge.app.scan.ScannedDevice

/** The steps of "Set up a watch", in order. */
enum class SetupStep { NEARBY_DEVICES, WATCH, PAIRING, NOTIFICATION_ACCESS }

/**
 * Where the setup stands. A connection can start once a watch is chosen and Nearby devices is allowed;
 * the notification access is needed for notifications only, so it can come later.
 */
data class SetupState(
    val hasWatch: Boolean,
    val nearbyDevices: Boolean,
    val notificationAccess: Boolean,
) {
    /** Every step with whether it is done. Pairing is done once a watch is chosen, bonded here or before. */
    val steps: List<Pair<SetupStep, Boolean>>
        get() = listOf(
            SetupStep.NEARBY_DEVICES to nearbyDevices,
            SetupStep.WATCH to hasWatch,
            SetupStep.PAIRING to hasWatch,
            SetupStep.NOTIFICATION_ACCESS to notificationAccess,
        )

    /** The first step that is not done, or null. */
    val next: SetupStep? get() = steps.firstOrNull { !it.second }?.first

    val canConnect: Boolean get() = hasWatch && nearbyDevices

    val complete: Boolean get() = next == null
}

private val WATCH_WORDS = listOf("watch", "gear", "wear")

/** Whether a bonded device is offered as a watch, by its name ("Galaxy Watch6 Classic", "Gear S3"). */
fun isWatchLike(name: String?): Boolean {
    val lower = name?.lowercase() ?: return false
    return WATCH_WORDS.any { it in lower }
}

/** The bonded devices as the setup shows them: watches first, each group by name. */
fun sortBonded(devices: List<ScannedDevice>): List<ScannedDevice> =
    devices.sortedWith(compareByDescending<ScannedDevice> { isWatchLike(it.name) || it.isWatch }.thenBy { it.label.lowercase() })
