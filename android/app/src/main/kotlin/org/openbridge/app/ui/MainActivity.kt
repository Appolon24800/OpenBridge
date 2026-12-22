package org.openbridge.app.ui

import android.annotation.SuppressLint
import android.app.NativeActivity
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.window.OnBackInvokedDispatcher
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.health.connect.client.PermissionController
import org.openbridge.app.Native
import org.openbridge.app.platform.WindowRequests
import org.openbridge.app.platform.WindowRequests.open

/**
 * The window. Slint draws everything in it from `libopenbridge.so`, which [NativeActivity] loads.
 *
 * Kotlin adds what needs an Activity: the parts the system bars cover, the splash until the interface has
 * drawn, the back gesture, and the questions the system asks the user.
 */
class MainActivity : NativeActivity() {
    private val splash = SplashHold(this)
    private val healthRequest = PermissionController.createRequestPermissionResultContract()
    private var nearbyDenials = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before super.onCreate, which starts the native side: it may ask for the window at once.
        WindowRequests.attach(this)
        super.onCreate(savedInstanceState)
        reportSafeArea()
        splash.start()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) takeBackGesture()
    }

    override fun onStart() {
        super.onStart()
        Native.windowVisible(true)
        // The app is opened: Rust connects when the connection setting is on and nothing runs.
        Native.resume()
    }

    override fun onResume() {
        super.onResume()
        // The user may come back from a page of the system settings.
        Native.permissionsChanged()
    }

    override fun onStop() {
        Native.windowVisible(false)
        super.onStop()
    }

    override fun onDestroy() {
        WindowRequests.detach(this)
        super.onDestroy()
    }

    /** Dark mode, the wallpaper's colors, the language: the manifest keeps the activity alive for all of them. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Native.themeChanged()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        splash.surfaceCreated()
    }

    /**
     * Reports what the system bars and the display cutout cover. Android 15 and later draw every window
     * edge to edge. The listener is on the content view because Slint takes the one of the decor view,
     * and it returns the insets unconsumed, so Slint still gets the keyboard.
     */
    private fun reportSafeArea() {
        WindowCompat.enableEdgeToEdge(window)
        val content = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { _, insets ->
            val covered = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            Native.safeArea(covered.top, covered.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(content)
    }

    // ------------------------------------------------------------------ back

    /**
     * From Android 13 the system calls this instead of sending the back key, so Slint never sees the key.
     * On Android 14 and later Slint registers a callback of its own at the default priority, which would
     * finish the activity. The overlay priority comes before it, and only the first callback is called.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun takeBackGesture() {
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY) {
            // The keyboard closes itself through a callback that this one also precedes.
            if (!hideKeyboard()) goBack()
        }
    }

    /**
     * Android 12 and older send the back key to Slint first. It comes here only when the interface did
     * not take it, so the interface must leave that key alone.
     */
    @Deprecated("Android 13 and later use the callback")
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation") // takeBackGesture has the versions that no longer call this
    override fun onBackPressed() = goBack()

    /** At the home screen the task goes to the background, as Android 12 and later do for a launcher activity. */
    private fun goBack() {
        if (!Native.back()) moveTaskToBack(true)
    }

    private fun hideKeyboard(): Boolean {
        val view = window.decorView
        val shown = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (shown) WindowCompat.getInsetsController(window, view).hide(WindowInsetsCompat.Type.ime())
        return shown
    }

    // ------------------------------------------------------------------ questions of the system

    fun askNearby(permissions: Array<String>) = requestPermissions(permissions, REQUEST_NEARBY)

    fun askNotifications(permission: String) = requestPermissions(arrayOf(permission), REQUEST_NOTIFICATIONS)

    /**
     * Health Connect's own request. From Android 14 its permissions are ordinary runtime permissions, and
     * the contract gives an intent that only ComponentActivity understands; the platform's request does
     * the same. Before, the intent opens the Health Connect app.
     */
    fun askHealth(permissions: Set<String>) {
        val intent = try {
            healthRequest.createIntent(this, permissions)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot ask for the Health Connect permissions: $e")
            return
        }
        if (intent.action == RequestMultiplePermissions.ACTION_REQUEST_PERMISSIONS) {
            requestPermissions(permissions.toTypedArray(), REQUEST_HEALTH)
            return
        }
        try {
            @Suppress("DEPRECATION") // the replacement needs ComponentActivity
            startActivityForResult(intent, REQUEST_HEALTH)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot open the Health Connect permissions: $e")
        }
    }

    fun showAssociation(dialog: IntentSender) {
        try {
            @Suppress("DEPRECATION") // the replacement needs ComponentActivity
            startIntentSenderForResult(dialog, REQUEST_ASSOCIATION, null, 0, 0, 0)
        } catch (e: IntentSender.SendIntentException) {
            Log.w(TAG, "Cannot show the companion association: $e")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_HEALTH -> Native.healthPermissionsAnswered(grantResults.count { it == PackageManager.PERMISSION_GRANTED })
            REQUEST_NEARBY -> nearbyAnswered(permissions, grantResults)
        }
        Native.permissionsChanged()
    }

    /**
     * After two refusals Android shows no question any more. The page of the app in the settings is then
     * the only place to allow the permission.
     */
    private fun nearbyAnswered(permissions: Array<out String>, results: IntArray) {
        val denied = permissions.filterIndexed { index, _ -> results[index] != PackageManager.PERMISSION_GRANTED }
        // An empty answer is a question the system took back.
        if (permissions.isEmpty()) return
        nearbyDenials = if (denied.isEmpty()) 0 else nearbyDenials + 1
        if (nearbyDenials >= 2 && denied.any { !shouldShowRequestPermissionRationale(it) }) {
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
        }
    }

    @Deprecated("The replacement needs ComponentActivity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_HEALTH) {
            Native.healthPermissionsAnswered(healthRequest.parseResult(resultCode, data).size)
        } else {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    private companion object {
        const val TAG = "OpenBridge"
        const val REQUEST_NEARBY = 1
        const val REQUEST_NOTIFICATIONS = 2
        const val REQUEST_HEALTH = 3
        const val REQUEST_ASSOCIATION = 4
    }
}
