package org.openbridge.app.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The screens of the app. */
enum class Screen {
    /** The home screen: the watch and one line per service. */
    Watch,

    /** The health data of the watch on its way into Health Connect. */
    Health,

    Notifications,

    Media,

    Internet,

    /** Set up a watch: the bonded watches, system pairing, the permissions. Shown on top of the shell. */
    Setup,

    /** The developer tools. Opened by seven taps on the version line. */
    Developer,
}

/**
 * The router of the navigation shell: a back stack of [Screen]s, and the seven taps on the version line
 * that open the Developer screen. No Android classes.
 *
 * The app starts at [Screen.Watch]. An [initial] screen that is not the home screen means the shell was
 * recreated on another screen (the phone turned): the home screen is then what going back returns to.
 */
class Router(
    initial: Screen = Screen.Watch,
    developerUnlocked: Boolean = false,
    private val onDeveloperUnlocked: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /** Taps further apart than this start the count over. */
    private val tapWindowMillis: Long = 4_000L,
) {
    private val stack = mutableListOf(Screen.Watch).also { if (initial != Screen.Watch) it += initial }

    private val _current = MutableStateFlow(stack.last())
    val current: StateFlow<Screen> = _current.asStateFlow()

    private val _canGoBack = MutableStateFlow(stack.size > 1)
    val canGoBack: StateFlow<Boolean> = _canGoBack.asStateFlow()

    private val _developerUnlocked = MutableStateFlow(developerUnlocked)
    /** Set once the user tapped the version line seven times. Kept, so the Developer entry stays visible. */
    val developerUnlocked: StateFlow<Boolean> = _developerUnlocked.asStateFlow()

    private var taps = 0
    private var lastTap = Long.MIN_VALUE

    /** Shows [screen]. A screen is never stacked on itself. */
    fun open(screen: Screen) {
        if (stack.last() == screen) return
        stack += screen
        publish()
    }

    /**
     * One of the tabs at the bottom of the shell. The tab is already in the history: go back to it.
     * Otherwise show it. Going back from a tab that was pushed lands on the tab that was shown before.
     */
    fun openTab(screen: Screen) {
        val index = stack.indexOf(screen)
        if (index < 0) stack += screen else while (stack.size > index + 1) stack.removeAt(stack.lastIndex)
        publish()
    }

    /** Shows the previous screen. Returns false at the home screen, where the system leaves the app. */
    fun back(): Boolean {
        if (stack.size <= 1) return false
        stack.removeAt(stack.lastIndex)
        publish()
        return true
    }

    /** One tap on the version line. Returns true when this tap opened the Developer screen. */
    fun tapVersion(): Boolean {
        if (_developerUnlocked.value) {
            // Unlocked before: one tap opens the screen.
            open(Screen.Developer)
            return true
        }
        val now = clock()
        if (lastTap != Long.MIN_VALUE && now - lastTap > tapWindowMillis) taps = 0
        lastTap = now
        taps++
        if (taps < TAPS_TO_UNLOCK) return false
        taps = 0
        _developerUnlocked.value = true
        onDeveloperUnlocked()
        open(Screen.Developer)
        return true
    }

    private fun publish() {
        _current.value = stack.last()
        _canGoBack.value = stack.size > 1
    }

    companion object {
        const val TAPS_TO_UNLOCK = 7
    }
}
