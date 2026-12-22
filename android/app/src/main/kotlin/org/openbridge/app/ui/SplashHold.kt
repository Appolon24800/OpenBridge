package org.openbridge.app.ui

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.window.SplashScreenView
import androidx.annotation.RequiresApi
import org.openbridge.app.Native

/**
 * Keeps the splash of the system until the interface has drawn.
 *
 * The interface draws through the surface of the window, which the native activity takes over from the
 * view tree. The system takes its splash away when the window reports a draw, and the view root reports
 * one at its first pass over a new surface, before anything is on it: the screen was black in between.
 *
 * So each pass of the view root is held until Rust says that its frames are drawn. A limit lets the passes
 * go in any case, so that an interface that fails to draw does not keep the splash.
 */
internal class SplashHold(private val activity: Activity) {
    private var drawn = false
    private var deadline = Long.MAX_VALUE

    /** The copy of the splash that Android 12 and later hand over. This view tree would never draw it. */
    private var copy: SplashScreenView? = null

    fun start() {
        activity.window.decorView.viewTreeObserver.addOnPreDrawListener {
            if (!drawn) check()
            drawn
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) keepCopy()
    }

    /** The window has a new surface with nothing on it: the passes wait again. */
    fun surfaceCreated() {
        drawn = false
        deadline = SystemClock.uptimeMillis() + LIMIT_MILLIS
    }

    private fun check() {
        val ready = Native.framesDrawn()
        if (!ready && SystemClock.uptimeMillis() < deadline) return
        if (!ready) Log.w("OpenBridge", "The splash left before the interface drew")
        drawn = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) copy?.remove()
        copy = null
    }

    /** Without a listener, the system would play its own exit over the copy. */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun keepCopy() {
        activity.splashScreen.setOnExitAnimationListener { view ->
            if (drawn) view.remove() else copy = view
        }
    }

    private companion object {
        const val LIMIT_MILLIS = 2_000L
    }
}
