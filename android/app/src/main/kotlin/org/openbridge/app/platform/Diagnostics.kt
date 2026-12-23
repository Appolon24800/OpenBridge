package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.openbridge.app.Native
import org.openbridge.app.Platform
import java.io.File
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * What only Android's side sees of the link, for the log the user can send: the events of the Bluetooth
 * stack, the state of the phone, and the lines Android's own code writes in this process. Rust takes the
 * accounts and most of each address out before it writes a line.
 */
@SuppressLint("MissingPermission") // a missing permission becomes a line of the log
internal object Diagnostics {
    private const val SYSTEM_LINES = 4000
    private const val DATA_LAYER = "5e8945b0-9525-11e3-a5e2-0800200c9a66"

    // Extras that hold a secret or say nothing.
    private val hidden = setOf("android.bluetooth.device.extra.PAIRING_KEY", "android.bluetooth.device.extra.CLASS")

    fun reportEvents(context: Context) {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            addAction(BluetoothDevice.ACTION_UUID)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 36) {
                addAction(BluetoothDevice.ACTION_KEY_MISSING)
                addAction(BluetoothDevice.ACTION_ENCRYPTION_CHANGE)
            }
        }
        // Exported for the Bluetooth stack, as in Bluetooth.kt. Only the system may send them.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { Native.diagnostic("Crash in ${thread.name}: ${error.stackTraceToString()}") }
            // The line is written by another thread.
            Thread.sleep(200)
            previous?.uncaughtException(thread, error)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = Native.diagnostic("Bluetooth ${describe(intent)}")
    }

    /** The action with all its extras: the useful ones, such as the reason of a failure, have no public name. */
    private fun describe(intent: Intent): String {
        val extras = intent.extras
        val values = extras?.keySet().orEmpty().minus(hidden).sorted().map { key ->
            @Suppress("DEPRECATION")
            val value = extras?.get(key)
            "${key.substringAfterLast('.')}=${if (value is Array<*>) services(value) else value}"
        }
        return "${intent.action?.substringAfterLast('.')} ${values.joinToString(", ")}"
    }

    private fun services(uuids: Array<*>): String {
        val names = uuids.map { it.toString().lowercase() }
        return "[data layer ${if (DATA_LAYER in names) "offered" else "NOT offered"}; ${names.joinToString(" ")}]"
    }

    /** Whether Android has a Bluetooth connection of any kind with the device. The call is not in the SDK. */
    fun isLinked(address: String): Boolean = linked(Bluetooth.ready().getRemoteDevice(address)) == true

    private fun linked(device: BluetoothDevice): Boolean? = runCatching {
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean
    }.getOrNull()

    /** Asks the device which services it offers now. The answer comes as an ACTION_UUID. */
    fun fetchServices(address: String): Boolean = Bluetooth.ready().getRemoteDevice(address).fetchUuidsWithSdp()

    /** One line per topic. A topic that cannot be read says why. */
    fun snapshot(): String {
        val context = Platform.context
        val topics = listOf<Pair<String, () -> Any?>>(
            "phone" to { "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${Build.DISPLAY}, patch ${Build.VERSION.SECURITY_PATCH}" },
            "times" to { "now ${Date()}, up for ${TimeUnit.MILLISECONDS.toMinutes(SystemClock.elapsedRealtime())} min, app for ${appMinutes()} min" },
            "user" to { "${Process.myUserHandle()}, uid ${Process.myUid()}, pid ${Process.myPid()}" },
            "permissions" to { Phone.permissions(context) },
            "bluetooth" to { bluetooth() },
            "paired" to { paired() },
            "associations" to { Association.addresses() },
            "other installations" to { installations(context) },
            "power" to { power(context) },
            "last ends of the app" to { ends(context) },
        )
        return topics.joinToString("\n") { (name, read) -> "$name: ${runCatching(read).getOrElse { "not read, $it" }}" }
    }

    private fun appMinutes(): Long =
        TimeUnit.MILLISECONDS.toMinutes(SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())

    private fun bluetooth(): String {
        val adapter = Bluetooth.adapter ?: return "none"
        val headset = adapter.getProfileConnectionState(BluetoothProfile.HEADSET)
        val audio = adapter.getProfileConnectionState(BluetoothProfile.A2DP)
        return "state ${adapter.state}, headset $headset, audio $audio, discovering ${adapter.isDiscovering}"
    }

    private fun paired(): String = Bluetooth.adapter?.bondedDevices.orEmpty().joinToString("") { device ->
        val address = if (Build.VERSION.SDK_INT >= 35) device.addressType else "?"
        "\n  ${device.address} ${device.name}, type ${device.type}, address type $address, class ${device.bluetoothClass}, " +
            "connected ${linked(device)}, ${services(device.uuids.orEmpty())}"
    }.ifEmpty { "nothing" }

    /** An older OpenBridge would hold the watch. Another profile of the phone is out of sight. */
    private fun installations(context: Context): String =
        listOf("org.openbridge", "dev.appolon.openbridge", "com.google.android.gms", "com.samsung.android.app.watchmanager")
            .joinToString(", ") { name ->
                val version = runCatching { context.packageManager.getPackageInfo(name, 0).versionName }.getOrDefault("no")
                "$name $version"
            }

    private fun power(context: Context): String {
        val power = context.getSystemService(PowerManager::class.java)
        val manager = context.getSystemService(ActivityManager::class.java)
        return "unrestricted battery ${power.isIgnoringBatteryOptimizations(context.packageName)}, " +
            "saver ${power.isPowerSaveMode}, idle ${power.isDeviceIdleMode}, background restricted ${manager.isBackgroundRestricted}"
    }

    private fun ends(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "unknown"
        val manager = context.getSystemService(ActivityManager::class.java)
        return manager.getHistoricalProcessExitReasons(null, 0, 8).joinToString("") {
            "\n  ${Date(it.timestamp)} reason ${it.reason}, status ${it.status}, importance ${it.importance}, ${it.description}"
        }
    }

    /** The last lines of this app in Android's log. Android gives an app its own lines only. */
    fun systemLog(): String {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "$SYSTEM_LINES").redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().use { it.readText() }
    }

    /** Puts a copy of the file in Downloads, and lets the user pick an app to send it with. */
    fun shareLog(path: String) {
        val context = Platform.context
        val file = File(path)
        val row = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
        }
        val copy = checkNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row)) { "Downloads takes no file" }
        checkNotNull(context.contentResolver.openOutputStream(copy)).use { out -> file.inputStream().use { it.copyTo(out) } }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.log", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        WindowRequests.share(Intent.createChooser(send, null))
    }
}
