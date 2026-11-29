package org.openbridge.app.engine

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import org.openbridge.datalayer.session.StreamPair
import org.openbridge.datalayer.session.StreamPairFactory
import org.openbridge.transport.bt.AndroidRfcomm
import org.openbridge.transport.bt.RfcommClient
import org.openbridge.transport.bt.RfcommConnectPolicy
import org.openbridge.transport.bt.WearUuids
import java.io.IOException

/**
 * Opens the data-layer link to a watch: secure RFCOMM to its `5e8945b0-…` service record
 * (docs/protocol/bt-surfaces.md). One factory per session run; [open] is called once per connect
 * attempt on the session's worker thread.
 */
class WatchLinkFactory(private val context: Context) : (String) -> StreamPairFactory {
    override fun invoke(address: String): StreamPairFactory = RfcommLink(context.applicationContext, address)
}

private class RfcommLink(private val context: Context, private val address: String) : StreamPairFactory {
    private var client: RfcommClient? = null

    override val description: String = "RFCOMM $address / ${WearUuids.DATA_LAYER}"

    @SuppressLint("MissingPermission") // the permission is checked first
    override fun open(): StreamPair {
        // A missing permission ends the run: retrying cannot help until the user grants it.
        if (!hasConnectPermission(context)) throw SecurityException("BLUETOOTH_CONNECT not granted")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        // No adapter, or Bluetooth off, is not final: the session retries with backoff and connects when
        // Bluetooth comes back.
        if (adapter == null || !adapter.isEnabled) throw IOException("Bluetooth is off or unavailable")
        // One secure RFCOMM try per SessionManager attempt; SessionManager owns the backoff.
        val rfcomm = AndroidRfcomm.client(adapter, RfcommConnectPolicy(maxAttempts = 1))
        client = rfcomm
        return StreamPair.ofSocket(rfcomm.connect(address, WearUuids.DATA_LAYER), description)
    }

    override fun cancel() {
        client?.cancel()
    }
}

internal fun hasConnectPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
