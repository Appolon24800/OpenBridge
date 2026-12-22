package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.openbridge.app.Native
import org.openbridge.app.Platform
import java.util.UUID

/**
 * One GATT exchange with the watch, for "Phone switching": connect, raise the MTU, find the
 * characteristic, enable its notifications, write the request, and report what comes back. The bytes
 * and the time limit belong to Rust.
 *
 * Every step and every callback runs on the main looper, so nothing here needs a lock. Whatever goes
 * wrong, also at the start, is one "failed" event, and the connection is closed by then.
 */
internal object GattTransfer {
    private val handler = Handler(Looper.getMainLooper())
    private var running: Exchange? = null

    fun start(address: String, service: String, characteristic: String, mtu: Int, request: ByteArray) {
        // Parsed here, so that a malformed id reaches Rust as an error of this call.
        val exchange = Exchange(address, UUID.fromString(service), UUID.fromString(characteristic), mtu, request, handler)
        handler.post {
            running?.close()
            running = exchange
            exchange.connect()
        }
    }

    fun stop() {
        handler.post {
            running?.close()
            running = null
        }
    }
}

/** The descriptor that switches the notifications of a characteristic on. */
private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

@SuppressLint("MissingPermission") // each step runs in attempt, which reports a SecurityException
private class Exchange(
    private val address: String,
    private val service: UUID,
    private val characteristic: UUID,
    private val mtu: Int,
    private val request: ByteArray,
    private val handler: Handler,
) : BluetoothGattCallback() {
    private var gatt: BluetoothGatt? = null
    private var target: BluetoothGattCharacteristic? = null
    private var closed = false

    // The stack can repeat a callback; each step is taken once.
    private var mtuRequested = false
    private var servicesRequested = false
    private var servicesFound = false
    private var requestWritten = false

    fun connect() = attempt("connect") {
        val device = Bluetooth.ready().getRemoteDevice(address)
        @Suppress("DEPRECATION")
        gatt = device.connectGatt(
            Platform.context, false, this, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler,
        )
        gatt != null
    }

    fun close() {
        closed = true
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (closed) return
        when {
            status != BluetoothGatt.GATT_SUCCESS -> fail("GATT connection failed", status)
            newState == BluetoothProfile.STATE_DISCONNECTED -> fail("GATT disconnected", status)
            newState == BluetoothProfile.STATE_CONNECTED && !mtuRequested -> {
                mtuRequested = true
                attempt("request the MTU") { gatt.requestMtu(mtu) }
            }
        }
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        if (closed || servicesRequested) return
        if (status != BluetoothGatt.GATT_SUCCESS) return fail("GATT MTU request failed", status)
        servicesRequested = true
        attempt("start the service discovery") { gatt.discoverServices() }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (closed || servicesFound) return
        if (status != BluetoothGatt.GATT_SUCCESS) return fail("GATT service discovery failed", status)
        val found = gatt.getService(service) ?: return fail("Watch transfer service not found")
        val data = found.getCharacteristic(characteristic) ?: return fail("Watch transfer characteristic not found")
        val descriptor = data.getDescriptor(CCCD) ?: return fail("Transfer characteristic has no CCCD")
        servicesFound = true
        target = data
        attempt("enable the transfer notifications") {
            gatt.setCharacteristicNotification(data, true) && enableNotifications(gatt, descriptor)
        }
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (closed || requestWritten || descriptor.uuid != CCCD || descriptor.characteristic != target) return
        if (status != BluetoothGatt.GATT_SUCCESS) return fail("Transfer CCCD write failed", status)
        requestWritten = true
        Native.gattEvent("ready", status, null)
        attempt("write the transfer request") { writeRequest(gatt, descriptor.characteristic) }
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, data: BluetoothGattCharacteristic, status: Int) {
        if (closed || !requestWritten || data != target) return
        if (status != BluetoothGatt.GATT_SUCCESS) return fail("Transfer request write failed", status)
        Native.gattEvent("written", status, null)
    }

    @Deprecated("Android 12 and older call this one")
    @Suppress("DEPRECATION")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, data: BluetoothGattCharacteristic) {
        onCharacteristicChanged(gatt, data, data.value ?: return)
    }

    override fun onCharacteristicChanged(gatt: BluetoothGatt, data: BluetoothGattCharacteristic, value: ByteArray) {
        if (closed || !requestWritten || data != target) return
        Native.gattEvent("data", BluetoothGatt.GATT_SUCCESS, value)
    }

    private fun enableNotifications(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor): Boolean {
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeDescriptor(descriptor, enable) == BluetoothStatusCodes.SUCCESS
        }
        @Suppress("DEPRECATION")
        descriptor.value = enable
        @Suppress("DEPRECATION")
        return gatt.writeDescriptor(descriptor)
    }

    private fun writeRequest(gatt: BluetoothGatt, data: BluetoothGattCharacteristic): Boolean {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeCharacteristic(data, request, type) == BluetoothStatusCodes.SUCCESS
        }
        data.writeType = type
        @Suppress("DEPRECATION")
        data.value = request
        @Suppress("DEPRECATION")
        return gatt.writeCharacteristic(data)
    }

    /** Runs one step. Android refuses it by returning false or by throwing. */
    private fun attempt(step: String, action: () -> Boolean) {
        try {
            if (!action()) fail("Could not $step")
        } catch (e: Exception) {
            fail("Could not $step: ${e.message}")
        }
    }

    private fun fail(reason: String, status: Int = BluetoothGatt.GATT_FAILURE) {
        if (closed) return
        close()
        Native.gattEvent("failed", status, reason.toByteArray())
    }
}
