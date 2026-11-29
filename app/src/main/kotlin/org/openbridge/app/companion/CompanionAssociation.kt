package org.openbridge.app.companion

import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.regex.Pattern

/**
 * CompanionDeviceManager association with the watch, as Galaxy Wearable does on non-Samsung phones
 * (bt-surfaces.md §4: BluetoothDeviceFilter by address, single device, profile COMPANION_DEVICE_WATCH).
 * The association gives background-start and presence privileges for the connection service.
 */
class CompanionAssociation(context: Context) {
    private val appContext = context.applicationContext
    private val cdm: CompanionDeviceManager? = appContext.getSystemService(CompanionDeviceManager::class.java)

    val isAvailable: Boolean get() = cdm != null

    /** Addresses (upper-case) this app is associated with. */
    fun associatedAddresses(): List<String> {
        val manager = cdm ?: return emptyList()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.myAssociations.mapNotNull { info: AssociationInfo -> info.deviceMacAddress?.toString()?.uppercase() }
        } else {
            @Suppress("DEPRECATION")
            manager.associations.map { it.uppercase() }
        }
    }

    /**
     * Starts the system association dialog for [address]. [onIntentSender] receives the chooser to launch
     * (StartIntentSenderForResult); [onError] gets a message on failure.
     */
    fun associate(address: String?, onIntentSender: (IntentSender) -> Unit, onError: (String) -> Unit) {
        val manager = cdm ?: return onError("CompanionDeviceManager unavailable")
        val filter = BluetoothDeviceFilter.Builder().apply {
            if (address != null) {
                setAddress(address)
            } else {
                setNamePattern(Pattern.compile("(?i).*(watch|gear).*"))
            }
        }.build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(address != null)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setDeviceProfile(AssociationRequest.DEVICE_PROFILE_WATCH) // android.app.role.COMPANION_DEVICE_WATCH
                }
            }
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.associate(request, ContextCompat.getMainExecutor(appContext), object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) = onIntentSender(intentSender)

                override fun onAssociationCreated(associationInfo: AssociationInfo) = Unit

                override fun onFailure(error: CharSequence?) = onError(error?.toString() ?: "association failed")
            })
        } else {
            @Suppress("DEPRECATION")
            manager.associate(request, object : CompanionDeviceManager.Callback() {
                @Deprecated("Deprecated in API 33")
                override fun onDeviceFound(chooserLauncher: IntentSender) = onIntentSender(chooserLauncher)

                override fun onFailure(error: CharSequence?) = onError(error?.toString() ?: "association failed")
            }, Handler(Looper.getMainLooper()))
        }
    }
}
