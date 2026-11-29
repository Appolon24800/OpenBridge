package org.openbridge.app.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Samsung Watch phone-switching GATT client.
 *
 * This implements only the non-Samsung path recovered from Galaxy Wearable:
 * plaintext TLV type 12 containing msg_popup_request{category:2}. It never
 * sends the legacy reset byte used by Samsung's fallback handler.
 */
class TransferGattClient(
    context: Context,
    private val address: String,
    private val onTrace: (String) -> Unit,
    private val onResult: (Result) -> Unit,
) {
    data class Result(val success: Boolean, val message: String)

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var characteristic: BluetoothGattCharacteristic? = null
    private var finished = false
    private var received = ByteArray(0)
    private var stage = "starting"
    private var requestSent = false
    private var mtuRequested = false
    private var servicesRequested = false
    private var servicesReady = false
    private var started = false

    private val timeout = Runnable { finish(false, "GATT transfer timed out at $stage") }

    @SuppressLint("MissingPermission")
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (finished) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finish(false, "GATT connection failed: status=$status")
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !mtuRequested) {
                mtuRequested = true
                stage = "connected, requesting MTU"
                try {
                    if (!g.requestMtu(MTU)) {
                        finish(false, "GATT MTU request could not be sent")
                    }
                } catch (e: SecurityException) {
                    finish(false, "GATT MTU permission denied: ${e.message}")
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                finish(false, "GATT disconnected")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (finished || servicesRequested) return
            stage = "MTU callback mtu=$mtu status=$status"
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finish(false, "GATT MTU request failed: status=$status")
            } else {
                onTrace("Transfer GATT negotiated MTU $mtu")
                servicesRequested = true
                try {
                    if (!g.discoverServices()) {
                        finish(false, "GATT service discovery could not start")
                    }
                } catch (e: SecurityException) {
                    finish(false, "GATT service discovery permission denied: ${e.message}")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (finished || servicesReady) return
            stage = "services callback status=$status"
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finish(false, "GATT service discovery failed: status=$status")
                return
            }
            val service = g.getService(TRANSFER_SERVICE)
                ?: return finish(false, "Watch transfer service not found")
            val data = service.getCharacteristic(TRANSFER_CHARACTERISTIC)
                ?: return finish(false, "Watch transfer characteristic not found")
            characteristic = data
            servicesReady = true
            stage = "enabling transfer notifications"
            try {
                if (!g.setCharacteristicNotification(data, true)) {
                    finish(false, "Could not enable transfer notifications")
                    return
                }
            } catch (e: SecurityException) {
                finish(false, "Transfer notification permission denied: ${e.message}")
                return
            }
            val cccd = data.getDescriptor(CCCD)
            if (cccd == null) {
                finish(false, "Transfer characteristic has no CCCD")
                return
            }
            stage = "waiting for transfer CCCD write"
            val queued = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            } catch (e: SecurityException) {
                finish(false, "Transfer CCCD permission denied: ${e.message}")
                return
            }
            if (!queued) finish(false, "Could not queue transfer CCCD write")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (finished || requestSent || descriptor.uuid != CCCD ||
                descriptor.characteristic != characteristic
            ) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finish(false, "Transfer CCCD write failed: status=$status")
                return
            }
            onTrace("Transfer GATT notifications enabled")
            sendPopupRequest(g)
        }

        private fun sendPopupRequest(g: BluetoothGatt) {
            requestSent = true
            val data = characteristic ?: return finish(false, "Transfer characteristic lost")
            val frame = popupRequestFrame()
            val queued = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(data, frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    data.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    @Suppress("DEPRECATION")
                    data.value = frame
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(data)
                }
            } catch (e: SecurityException) {
                finish(false, "Transfer request permission denied: ${e.message}")
                return
            }
            if (!queued) return finish(false, "Could not queue transfer request write")
            stage = "waiting for popup response"
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, data: BluetoothGattCharacteristic, status: Int) {
            if (finished || !requestSent || data != characteristic) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                onTrace("Transfer GATT popup request written")
            } else {
                finish(false, "Transfer request write failed: status=$status")
            }
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, data: BluetoothGattCharacteristic) {
            onCharacteristicChanged(g, data, data.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            data: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (finished || !requestSent || data != characteristic) return
            consume(value)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (started || finished) return
        started = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            finish(false, "GATT connection permission denied")
            return
        }
        val adapter = (appContext.getSystemService(android.bluetooth.BluetoothManager::class.java))?.adapter
            ?: return finish(false, "No Bluetooth adapter")
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
            ?: return finish(false, "Invalid watch address: $address")
        handler.postDelayed(timeout, TIMEOUT_MS)
        try {
            // Keep GATT callbacks, the timeout, and service teardown on the same looper.
            @Suppress("DEPRECATION")
            gatt = device.connectGatt(
                appContext, false, callback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler,
            )
        } catch (e: SecurityException) {
            finish(false, "GATT connection permission denied: ${e.message}")
            return
        }
        if (gatt == null) finish(false, "Could not open GATT connection")
    }

    @SuppressLint("MissingPermission")
    fun close() {
        finished = true
        handler.removeCallbacks(timeout)
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
    }

    private fun consume(chunk: ByteArray) {
        onTrace("Transfer GATT received a ${chunk.size}-byte notification")
        received += chunk
        while (received.size >= HEADER_SIZE) {
            val length = ByteBuffer.wrap(received, 1, 4).order(ByteOrder.BIG_ENDIAN).int
            if (length < 0 || length > MAX_PAYLOAD) {
                finish(false, "Invalid transfer payload length: $length")
                return
            }
            if (received.size < HEADER_SIZE + length) return
            val type = received[0].toInt() and 0xff
            val payload = received.copyOfRange(HEADER_SIZE, HEADER_SIZE + length)
            received = received.copyOfRange(HEADER_SIZE + length, received.size)
            onTrace("Transfer GATT received frame type $type, ${payload.size} payload bytes")
            if (type == TYPE_JSON || type == TYPE_NON_SAMSUNG_JSON) {
                val message = runCatching { JSONObject(payload.toString(Charsets.UTF_8)) }.getOrNull()
                if (message?.optString("msgId") == "msg_popup_response") {
                    handlePopupResponse(message.optJSONObject("data"))
                    return
                }
                onTrace("Ignored transfer JSON without a popup response")
            }
        }
    }

    private fun handlePopupResponse(data: JSONObject?) {
        val accepted = data?.opt("result") as? Boolean
        val category = data?.opt("category") as? Int
        onTrace("Transfer GATT popup reply result=$accepted category=$category")
        when {
            accepted == false -> finish(false, "Watch declined the transfer prompt")
            accepted == null || category == null -> finish(false, "Invalid watch transfer response")
            category == 0 -> finish(false, "Watch reports that transfer is unavailable in its current state")
            else -> finish(true, "On the watch, open Settings > General > Transfer watch")
        }
    }

    private fun popupRequestFrame(): ByteArray {
        val payload = """{"msgId":"msg_popup_request","sender":"phone","data":{"category":2}}"""
            .toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_NON_SAMSUNG_JSON.toByte())
            .putInt(payload.size)
            .put(payload)
            .array()
    }

    private fun finish(success: Boolean, message: String) {
        if (finished) return
        close()
        onResult(Result(success, message))
    }

    companion object {
        private const val MTU = 512
        private const val HEADER_SIZE = 5
        private const val TYPE_JSON = 2
        private const val TYPE_NON_SAMSUNG_JSON = 12
        private const val MAX_PAYLOAD = 1_048_576
        private const val TIMEOUT_MS = 60_000L
        private val TRANSFER_SERVICE =
            UUID.fromString("eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6")
        private val TRANSFER_CHARACTERISTIC =
            UUID.fromString("2fb6a5aa-1219-4129-bc97-dd4df70613cd")
        private val CCCD =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
