package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import org.openbridge.app.Native
import org.openbridge.app.Platform

/**
 * The Bluetooth LE scan for Galaxy watches, configured like the one of Galaxy Wearable
 * (docs/protocol/bt-surfaces.md, section 3.1): filters on the manufacturer data of Samsung's company id
 * 0x0075 and its byte-swapped form 0x7500 with an empty mask, in the low latency mode.
 *
 * A scan that cannot start is reported like one that fails later, through `Native.scanFailed`.
 */
@SuppressLint("MissingPermission") // checked in start
internal object Scan {
    private const val SAMSUNG = 0x0075
    private const val SAMSUNG_SWAPPED = 0x7500

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = report(result)

        override fun onBatchScanResults(results: List<ScanResult>) = results.forEach(::report)

        override fun onScanFailed(errorCode: Int) = Native.scanFailed("Bluetooth scan failed (error $errorCode)")
    }

    fun start() {
        val scanner = Bluetooth.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        when {
            scanner == null -> Native.scanFailed("Bluetooth is off or unavailable")
            !mayScan(Platform.context) -> Native.scanFailed("Scan permission not granted")
            else -> try {
                // Android reports a second start of the same scan as a failure.
                scanner.stopScan(callback)
                scanner.startScan(filters(), settings(), callback)
            } catch (e: SecurityException) {
                Native.scanFailed("Scan not permitted: ${e.message}")
            }
        }
    }

    fun stop() {
        try {
            Bluetooth.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: SecurityException) {
            // Without the permission no scan runs.
        }
    }

    private fun filters(): List<ScanFilter> = listOf(SAMSUNG, SAMSUNG_SWAPPED).map { company ->
        ScanFilter.Builder().setManufacturerData(company, ByteArray(0), ByteArray(0)).build()
    }

    private fun settings(): ScanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()

    private fun report(result: ScanResult) {
        val record = result.scanRecord ?: return
        Native.scanResult(result.device.address, record.deviceName, result.rssi, record.bytes)
    }
}
