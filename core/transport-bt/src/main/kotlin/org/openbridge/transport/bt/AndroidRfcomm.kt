// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import androidx.annotation.RequiresPermission
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** [PendingRfcomm] over an Android [BluetoothSocket]. */
public class BluetoothSocketStreams(
    public val socket: BluetoothSocket,
    override val serviceUuid: UUID? = null,
) : PendingRfcomm {
    // BluetoothDevice.getAddress() needs no runtime permission.
    override val remoteAddress: String get() = socket.remoteDevice.address

    override val isConnected: Boolean get() = socket.isConnected

    override val inputStream: InputStream
        @Throws(IOException::class) get() = socket.inputStream

    override val outputStream: OutputStream
        @Throws(IOException::class) get() = socket.outputStream

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @Throws(IOException::class)
    override fun connect() {
        socket.connect()
    }

    @Throws(IOException::class)
    override fun close() {
        socket.close()
    }
}

/** Android entry points for the RFCOMM client. */
public object AndroidRfcomm {
    /** Opens client sockets with `createRfcommSocketToServiceRecord` (secure) or the insecure variant. */
    public fun opener(adapter: BluetoothAdapter): RfcommOpener = RfcommOpener { address, uuid, secure ->
        val device = adapter.getRemoteDevice(address)
        socketFor(device, uuid, secure)
    }

    /** A not-yet-connected socket to [device] for [uuid]. */
    @SuppressLint("MissingPermission") // creating the socket object needs no permission; connect() does
    @Throws(IOException::class)
    public fun socketFor(device: BluetoothDevice, uuid: UUID, secure: Boolean = true): BluetoothSocketStreams {
        val socket = if (secure) {
            device.createRfcommSocketToServiceRecord(uuid)
        } else {
            device.createInsecureRfcommSocketToServiceRecord(uuid)
        }
        return BluetoothSocketStreams(socket, uuid)
    }

    /**
     * An [RfcommClient] that cancels discovery before each connect. Cancelling discovery needs
     * `BLUETOOTH_SCAN`; without it the call is skipped, since discovery is not running then either
     * (this app never starts classic discovery).
     */
    public fun client(
        adapter: BluetoothAdapter,
        policy: RfcommConnectPolicy = RfcommConnectPolicy(),
    ): RfcommClient = RfcommClient(
        opener = opener(adapter),
        policy = policy,
        beforeConnect = { cancelDiscoveryQuietly(adapter) },
    )

    /**
     * Connects to [device] / [uuid] and returns the link as a [java.net.Socket]. Blocks; call it off the
     * main thread.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @Throws(IOException::class)
    public fun connect(
        adapter: BluetoothAdapter,
        device: BluetoothDevice,
        uuid: UUID = WearUuids.DATA_LAYER,
        policy: RfcommConnectPolicy = RfcommConnectPolicy(),
    ): RfcommSocketAdapter = client(adapter, policy).connect(device.address, uuid)

    @SuppressLint("MissingPermission")
    private fun cancelDiscoveryQuietly(adapter: BluetoothAdapter) {
        try {
            adapter.cancelDiscovery()
        } catch (_: SecurityException) {
        }
    }
}
