package org.openbridge.app.platform

import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.IntentSender
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.openbridge.app.Platform
import java.util.regex.Pattern

/**
 * The association with the watch in Android's CompanionDeviceManager, as Galaxy Wearable makes it on
 * phones of other brands (docs/protocol/bt-surfaces.md, section 4): a filter on the address, a single
 * device, and the watch profile. It lets the connection service start from the background.
 */
internal object Association {
    private const val TAG = "OpenBridge"

    private val manager: CompanionDeviceManager?
        get() = Platform.context.getSystemService(CompanionDeviceManager::class.java)

    fun addresses(): String {
        val manager = manager ?: return "[]"
        val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.myAssociations.mapNotNull { it.deviceMacAddress?.toString() }
        } else {
            @Suppress("DEPRECATION")
            manager.associations
        }
        return jsonArray(addresses.map { it.uppercase() }).toString()
    }

    /** Shows the dialog of the system. Its answer is in [addresses] when the window is back. */
    fun associate(address: String?) = WindowRequests.onWindow {
        val manager = manager ?: return@onWindow
        // The deprecated callback form works on every version this app runs on.
        try {
            @Suppress("DEPRECATION")
            manager.associate(request(address), callback, Handler(Looper.getMainLooper()))
        } catch (e: RuntimeException) {
            // This runs on the main thread, where an exception would end the process.
            Log.w(TAG, "Cannot ask for the companion association: $e")
        }
    }

    private val callback = object : CompanionDeviceManager.Callback() {
        /** From Android 13. */
        override fun onAssociationPending(intentSender: IntentSender) = WindowRequests.showAssociation(intentSender)

        @Deprecated("Android 12 and older call this one")
        override fun onDeviceFound(intentSender: IntentSender) = WindowRequests.showAssociation(intentSender)

        override fun onFailure(error: CharSequence?) {
            Log.w(TAG, "The companion association failed: $error")
        }
    }

    private fun request(address: String?): AssociationRequest {
        val filter = BluetoothDeviceFilter.Builder()
        if (address != null) {
            filter.setAddress(address)
        } else {
            filter.setNamePattern(Pattern.compile("(?i).*(watch|gear).*"))
        }
        val request = AssociationRequest.Builder().addDeviceFilter(filter.build()).setSingleDevice(address != null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) request.setDeviceProfile(AssociationRequest.DEVICE_PROFILE_WATCH)
        return request.build()
    }
}
