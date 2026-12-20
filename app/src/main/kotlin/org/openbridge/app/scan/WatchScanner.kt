package org.openbridge.app.scan

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.openbridge.transport.bt.SamsungAdvertisement

/** One device seen by the scanner (or from the bonded list). */
data class ScannedDevice(
    /** Address the advert came from (LE address; for a bonded device Android reports its identity address). */
    val address: String,
    val name: String?,
    val rssi: Int?,
    val advertisement: SamsungAdvertisement?,
    /** BR/EDR address derived from the advert's address key, when present (bt-surfaces.md §3.2). */
    val bredrAddress: String?,
    val bonded: Boolean,
    val lastSeenElapsed: Long,
    /** BR/EDR address retained from a matching Android bond when the live advert uses another address. */
    val bondedAddress: String? = null,
) {
    val isWatch: Boolean get() = advertisement?.isWatch == true

    /** The address to open RFCOMM to: derived BR/EDR, saved bond identity, or reported address. */
    val rfcommAddress: String get() = bredrAddress ?: bondedAddress ?: address

    /**
     * Whether [rfcommAddress] is known to be the Classic address of the device. False for a bare BLE
     * advert: its address rotates, and a data-layer connect to it fails (2026-11-28, 00:09 to 00:35).
     */
    val hasClassicAddress: Boolean get() = bredrAddress != null || bondedAddress != null

    val label: String get() = name ?: advertisement?.let { "Samsung ${it.deviceIdHex ?: "device"}" } ?: address

    /**
     * Samsung can report a different LE address from the saved BR/EDR identity. Keep one
     * device row when the advertisement and the bonded-device entry share a Bluetooth identity.
     */
    val displayKey: String get() = rfcommAddress.uppercase()

    fun matchesAddress(other: String): Boolean =
        address.equals(other, ignoreCase = true) ||
            bredrAddress.equals(other, ignoreCase = true) ||
            bondedAddress.equals(other, ignoreCase = true)
}

/** Drops live rows and clears stale adverts while retaining bonded rows. */
internal fun expireStale(devices: Collection<ScannedDevice>, nowElapsed: Long, timeoutMillis: Long): List<ScannedDevice> =
    devices.mapNotNull { device ->
        if (nowElapsed - device.lastSeenElapsed < timeoutMillis) device
        else if (device.bonded) device.copy(advertisement = null, rssi = null)
        else null
    }

internal fun mergeScanResult(current: List<ScannedDevice>, device: ScannedDevice): List<ScannedDevice> {
    val bredr = device.bredrAddress
    val matching = current.filter {
        it.matchesAddress(bredr ?: device.address) ||
            (bredr != null && it.address.equals(device.address, ignoreCase = true) &&
                it.bredrAddress == null && !it.bonded)
    }
    val old = matching.firstOrNull { it.bonded } ?: matching.firstOrNull()
    val merged = device.copy(
        name = device.name ?: matching.firstNotNullOfOrNull { it.name },
        advertisement = device.advertisement ?: old?.advertisement,
        bredrAddress = bredr ?: old?.bredrAddress,
        bonded = old?.bonded == true,
        bondedAddress = old?.bondedAddress ?: old?.takeIf { it.bonded }?.rfcommAddress,
    )
    return current - matching.toSet() + merged
}

/**
 * BLE scanner for Galaxy watches, configured like Galaxy Wearable's BluetoothLEScanner (bt-surfaces.md §3.1):
 * manufacturer-data filters for company id 0x0075 and the byte-swapped 0x7500 with an empty payload mask,
 * SCAN_MODE_LOW_LATENCY. Results are parsed with [SamsungAdvertisement]. Also lists bonded devices,
 * since a bonded watch may advertise with a resolvable address or not at all.
 */
class WatchScanner(context: Context) {
    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? = appContext.getSystemService(BluetoothManager::class.java)?.adapter

    private val _devices = MutableStateFlow<List<ScannedDevice>>(emptyList())
    val devices: StateFlow<List<ScannedDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryRunnable = object : Runnable {
        override fun run() {
            if (!_scanning.value) return
            expireNow()
            expiryHandler.postDelayed(this, ADVERT_TIMEOUT_MILLIS / 3)
        }
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = record(result)

        override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::record)

        override fun onScanFailed(errorCode: Int) {
            _scanning.value = false
            _error.value = "BLE scan failed (error $errorCode)"
        }
    }

    fun hasScanPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        granted(Manifest.permission.BLUETOOTH_SCAN)
    } else {
        granted(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    @SuppressLint("MissingPermission") // checked by hasScanPermission()
    fun start(): Boolean {
        if (_scanning.value) return true
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        when {
            adapter == null -> _error.value = "No Bluetooth adapter"
            scanner == null -> _error.value = "Bluetooth is off"
            !hasScanPermission() -> _error.value = "Scan permission not granted"
            else -> {
                expireNow()
                val filters = listOf(SamsungAdvertisement.COMPANY_ID, SamsungAdvertisement.COMPANY_ID_SWAPPED).map {
                    ScanFilter.Builder().setManufacturerData(it, ByteArray(0), ByteArray(0)).build()
                }
                val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
                return try {
                    scanner.startScan(filters, settings, callback)
                    _error.value = null
                    _scanning.value = true
                    expiryHandler.postDelayed(expiryRunnable, ADVERT_TIMEOUT_MILLIS / 3)
                    true
                } catch (e: SecurityException) {
                    _error.value = "Scan not permitted: ${e.message}"
                    false
                }
            }
        }
        return false
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!_scanning.value) return
        _scanning.value = false
        expiryHandler.removeCallbacks(expiryRunnable)
        try {
            adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: SecurityException) {
        }
    }

    /** Starts a new discovery session without carrying stale results into it. */
    fun prepareScan() {
        expiryHandler.removeCallbacks(expiryRunnable)
        _devices.value = emptyList()
        _error.value = null
    }

    /** Adds the bonded devices (needs BLUETOOTH_CONNECT on Android 12+). */
    @SuppressLint("MissingPermission")
    fun loadBonded() {
        val connectOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(Manifest.permission.BLUETOOTH_CONNECT)
        if (adapter == null || !connectOk) return
        val bonded = try {
            adapter.bondedDevices.orEmpty()
        } catch (_: SecurityException) {
            emptySet()
        }
        val now = SystemClock.elapsedRealtime()
        _devices.update { current ->
            val updated = current.toMutableList()
            for (d in bonded) {
                val existingIndex = updated.indexOfFirst { it.matchesAddress(d.address) }
                val existing = existingIndex.takeIf { it >= 0 }?.let(updated::get)
                val merged = existing?.copy(
                    bonded = true,
                    name = existing.name ?: d.name,
                    bondedAddress = d.address,
                ) ?: ScannedDevice(
                    address = d.address,
                    name = d.name,
                    rssi = null,
                    advertisement = null,
                    bredrAddress = null,
                    bonded = true,
                    lastSeenElapsed = now,
                    bondedAddress = d.address,
                )
                if (existingIndex >= 0) {
                    updated[existingIndex] = merged
                } else {
                    updated += merged
                }
            }
            sorted(updated)
        }
    }

    fun clear() {
        _devices.value = emptyList()
    }

    private fun expireNow() {
        val now = SystemClock.elapsedRealtime()
        _devices.update { expireStale(it, now, ADVERT_TIMEOUT_MILLIS) }
    }

    private fun record(result: ScanResult) {
        val address = result.device.address
        val ad = result.scanRecord?.bytes?.let(SamsungAdvertisement::fromScanRecord)
        val bredr = try {
            ad?.bredrAddress(address)
        } catch (_: IllegalArgumentException) {
            null
        }
        val device = ScannedDevice(
            address = address,
            name = result.scanRecord?.deviceName,
            rssi = result.rssi,
            advertisement = ad,
            bredrAddress = bredr,
            bonded = false,
            lastSeenElapsed = SystemClock.elapsedRealtime(),
        )
        _devices.update { current -> sorted(mergeScanResult(current, device)) }
    }

    private fun sorted(devices: Collection<ScannedDevice>): List<ScannedDevice> =
        devices.sortedWith(compareByDescending<ScannedDevice> { it.isWatch }.thenByDescending { it.rssi ?: Int.MIN_VALUE })

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        /** A transfer advert is usable for thirty seconds after the last scan result. */
        const val ADVERT_TIMEOUT_MILLIS = 30_000L
    }
}
