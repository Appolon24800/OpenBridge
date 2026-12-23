package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import org.openbridge.app.Native
import org.openbridge.app.Platform
import java.io.IOException

/** The Bluetooth adapter, the paired devices, and the reports of their changes. */
@SuppressLint("MissingPermission") // a missing permission throws SecurityException, which Rust tells apart
internal object Bluetooth {
    val adapter: BluetoothAdapter?
        get() = Platform.context.getSystemService(BluetoothManager::class.java)?.adapter

    fun isOn(): Boolean = adapter?.isEnabled == true

    /** The adapter for a connection. Off is an [IOException]: a later attempt can succeed. */
    fun ready(): BluetoothAdapter {
        requireConnectPermission()
        return adapter?.takeIf { it.isEnabled } ?: throw IOException("Bluetooth is off or unavailable")
    }

    fun requireConnectPermission() {
        if (!mayConnect(Platform.context)) throw SecurityException("BLUETOOTH_CONNECT not granted")
    }

    fun bonded(): String {
        requireConnectPermission()
        val devices = adapter?.bondedDevices.orEmpty()
        val rows = devices.map { jsonObject("address" to it.address, "name" to it.name, "fixed" to isFixed(it)) }
        return jsonArray(rows).toString()
    }

    /**
     * False when the address may be a private one of Bluetooth LE, which changes and takes no classic
     * connection. The call that names the fixed address behind it is not open to apps.
     */
    private fun isFixed(device: BluetoothDevice): Boolean =
        Build.VERSION.SDK_INT >= 35 && device.addressType == BluetoothDevice.ADDRESS_TYPE_PUBLIC

    /** Asks Android to pair. Android 17 can be told that the pairing is over Bluetooth Classic. */
    fun createBond(address: String): Boolean {
        val device = ready().getRemoteDevice(address)
        return if (Build.VERSION.SDK_INT >= 37) device.createBond(BluetoothDevice.TRANSPORT_BREDR) else device.createBond()
    }

    /** Reports the state of the adapter, the pairings and the unlocks for as long as the process lives. */
    fun reportChanges(context: Context) {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            if (Build.VERSION.SDK_INT >= 36) addAction(BluetoothDevice.ACTION_KEY_MISSING)
        }
        // Exported, because the Bluetooth stack sends those about a device and is not the system's own user.
        // Only the system may send them.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        val unlocked = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = Native.unlocked()
        }
        // Exported, because the system's interface sends it, which is not the system's own user either.
        ContextCompat.registerReceiver(
            context, unlocked, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_EXPORTED,
        )
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> reportState(intent)
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> Native.bondedChanged()
                BluetoothDevice.ACTION_ACL_CONNECTED -> address(intent)?.let(Native::deviceNear)
                BluetoothDevice.ACTION_KEY_MISSING -> address(intent)?.let(Native::keyMissing)
            }
        }

        private fun address(intent: Intent): String? =
            IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)?.address
    }

    private fun reportState(intent: Intent) {
        when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
            BluetoothAdapter.STATE_ON -> Native.bluetoothChanged(true)
            BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> Native.bluetoothChanged(false)
        }
    }
}
