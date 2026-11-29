// SPDX-License-Identifier: Apache-2.0
package org.openbridge.bridges

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.openbridge.datalayer.session.KeyValueStore

/** Decides whether the notifications of an app go to the watch. */
public fun interface NotificationFilter {
    public fun allows(packageName: String): Boolean
}

/**
 * The per-app switches of the notification bridge, and the apps that posted notifications.
 *
 * An app is on until the user switches it off: [appsOff] lists the packages that are off. [seenApps]
 * lists the packages that posted a notification since OpenBridge was installed; with the apps that have
 * one now, they are the apps the Notifications screen offers first. Both sets are stored as sorted
 * package names, one per line, so they survive a restart. Pure Kotlin, no Android classes.
 *
 * Threading: every method may be called from any thread.
 */
public class NotificationAppRules(
    private val store: KeyValueStore,
    /** Runs after a switch changed, so the bridger can remove what is no longer allowed. */
    private val onSwitchChanged: (packageName: String, allowed: Boolean) -> Unit = { _, _ -> },
) : NotificationFilter {
    private val lock = Any()
    private val _appsOff = MutableStateFlow(decode(store.getString(KEY_APPS_OFF)))
    private val _seenApps = MutableStateFlow(decode(store.getString(KEY_SEEN_APPS)))

    /** The packages whose notifications do not go to the watch. */
    public val appsOff: StateFlow<Set<String>> = _appsOff.asStateFlow()

    /** The packages that posted a notification since OpenBridge was installed. */
    public val seenApps: StateFlow<Set<String>> = _seenApps.asStateFlow()

    public override fun allows(packageName: String): Boolean = packageName !in _appsOff.value

    /** Whether the notifications of [packageName] go to the watch. Unknown packages are on. */
    public fun isAllowed(packageName: String): Boolean = allows(packageName)

    /** Switches the notifications of [packageName] on the watch on or off. */
    public fun setAllowed(packageName: String, allowed: Boolean) {
        synchronized(lock) {
            val before = _appsOff.value
            val after = if (allowed) before - packageName else before + packageName
            if (after == before) return
            _appsOff.value = after
            store.putString(KEY_APPS_OFF, encode(after))
        }
        onSwitchChanged(packageName, allowed)
    }

    /** A notification of [packageName] was posted. */
    public fun notePosted(packageName: String): Unit = noteSeen(setOf(packageName))

    /** These packages have a notification now. */
    public fun noteActive(packages: Collection<String>): Unit = noteSeen(packages)

    private fun noteSeen(packages: Collection<String>) {
        if (packages.isEmpty()) return
        synchronized(lock) {
            val before = _seenApps.value
            val after = before + packages.filter { it.isNotBlank() }
            if (after == before) return
            _seenApps.value = after
            store.putString(KEY_SEEN_APPS, encode(after))
        }
    }

    /** Forgets the apps that are no longer installed: their switch and their record go. */
    public fun forget(uninstalled: Collection<String>) {
        if (uninstalled.isEmpty()) return
        synchronized(lock) {
            val off = _appsOff.value - uninstalled.toSet()
            val seen = _seenApps.value - uninstalled.toSet()
            if (off != _appsOff.value) {
                _appsOff.value = off
                store.putString(KEY_APPS_OFF, encode(off))
            }
            if (seen != _seenApps.value) {
                _seenApps.value = seen
                store.putString(KEY_SEEN_APPS, encode(seen))
            }
        }
    }

    public companion object {
        /** Keys of the two sets in the app settings file. */
        public const val KEY_APPS_OFF: String = "notification_apps_off"
        public const val KEY_SEEN_APPS: String = "notification_apps_seen"

        /** Sorted package names, one per line. */
        public fun encode(packages: Set<String>): String = packages.filter { it.isNotBlank() }.sorted().joinToString("\n")

        public fun decode(text: String?): Set<String> =
            text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }
}
