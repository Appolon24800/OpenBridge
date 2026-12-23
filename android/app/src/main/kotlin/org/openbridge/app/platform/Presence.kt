package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.openbridge.app.Native
import org.openbridge.app.Platform

/**
 * Listens for the advert of a watch that is away. A Galaxy Watch sends one while it has no data layer, and
 * stops when a phone is linked (docs/samsung/presence.md). The filter runs in the Bluetooth chip and the
 * scan uses the low power mode, so the phone sleeps until a watch is there.
 */
@SuppressLint("MissingPermission") // checked in listen
internal object Presence {
    private const val SAMSUNG = 0x0075

    /** Some firmware swaps the bytes of the company id. */
    private const val SAMSUNG_SWAPPED = 0x7500

    /** The start of the watch format, and Samsung's newer one, whose second and fourth byte name it. */
    private val patterns = listOf(
        byteArrayOf(1, 0, 2, 0, 1) to byteArrayOf(-1, -1, -1, -1, -1),
        byteArrayOf(0, 9, 0, 2) to byteArrayOf(0, -1, 0, -1),
    )

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = report(result)

        override fun onBatchScanResults(results: List<ScanResult>) = results.forEach(::report)

        override fun onScanFailed(errorCode: Int) = Native.watchListenFailed("Error $errorCode")
    }

    /** Throws when the scan cannot start. A later failure comes through `Native.watchListenFailed`. */
    fun listen(on: Boolean) {
        val scanner = Bluetooth.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (!on) {
            runCatching { scanner?.stopScan(callback) }
            return
        }
        checkNotNull(scanner) { "Bluetooth is off or unavailable" }
        if (!mayScan(Platform.context)) throw SecurityException("Scan permission not granted")
        val filters = listOf(SAMSUNG, SAMSUNG_SWAPPED).flatMap { company ->
            patterns.map { (data, mask) -> ScanFilter.Builder().setManufacturerData(company, data, mask).build() }
        }
        // Android reports a second start of the same scan as a failure.
        scanner.stopScan(callback)
        scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), callback)
    }

    private fun report(result: ScanResult) {
        val record = result.scanRecord ?: return
        Native.watchHeard(result.device.address, record.deviceName, result.rssi, record.bytes)
    }

    private val main = Handler(Looper.getMainLooper())
    private val wake = AlarmManager.OnAlarmListener { Native.woken() }

    /** `Native.woken` once this time passed, also when the phone sleeps. Android may add some minutes. */
    fun wakeIn(millis: Long) {
        val alarms = Platform.context.getSystemService(AlarmManager::class.java)
        val at = SystemClock.elapsedRealtime() + millis
        alarms.setWindow(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, millis / 2, "openbridge:listen", wake, main)
    }

    private val lock: PowerManager.WakeLock by lazy {
        Platform.context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "openbridge:watch-back")
            .apply { setReferenceCounted(false) }
    }

    /** Keeps the phone awake while it connects to a watch that came back. 0 ends it. */
    fun stayAwake(millis: Long) {
        if (millis > 0) lock.acquire(millis) else if (lock.isHeld) lock.release()
    }
}
