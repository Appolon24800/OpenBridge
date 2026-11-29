// SPDX-License-Identifier: Apache-2.0
package org.openbridge.proxy

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import androidx.annotation.RequiresPermission
import org.openbridge.transport.bt.BluetoothSocketStreams
import org.openbridge.transport.bt.RfcommSocketAdapter
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** RFCOMM listener for one Wear proxy service. Only the selected watch can attach to its relay. */
public class Flow15AndroidServer(
    private val adapter: BluetoothAdapter,
    private val relay: Flow15Relay,
    private val watchAddress: String,
    public val serviceUuid: UUID = FLOW15_UUID,
    public val serviceName: String = "Flow15",
) : Closeable {
    private val running = AtomicBoolean(false)
    private var serverSocket: BluetoothServerSocket? = null
    private var thread: Thread? = null

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @SuppressLint("MissingPermission")
    public fun start() {
        check(running.compareAndSet(false, true)) { "Flow15 listener is already running" }
        val socket = adapter.listenUsingRfcommWithServiceRecord(serviceName, serviceUuid)
        serverSocket = socket
        thread = Thread({
            try {
                while (running.get()) {
                    val accepted = try {
                        socket.accept()
                    } catch (_: IOException) {
                        if (running.get()) continue
                        break
                    }
                    if (!watchAddress.equals(accepted.remoteDevice.address, ignoreCase = true)) {
                        runCatching { accepted.close() }
                        continue
                    }
                    relay.accept(
                        RfcommSocketAdapter(BluetoothSocketStreams(accepted, serviceUuid)),
                        legacyFlow = serviceUuid == FLOW_UUID,
                    )
                }
            } finally {
                try {
                    socket.close()
                } catch (_: IOException) {
                }
            }
        }, "openbridge-flow15-accept").also {
            it.isDaemon = true
            it.start()
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @SuppressLint("MissingPermission")
    override fun close() {
        stop()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @SuppressLint("MissingPermission")
    public fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        thread?.interrupt()
        thread = null
    }

    public companion object {
        public val FLOW_UUID: UUID = UUID.fromString("fafbdd20-83f0-4389-addf-917ac9dae5b2")
        public val FLOW15_UUID: UUID = UUID.fromString("e9dc66d5-e94f-4ba5-809d-cc5595eefa71")
    }
}
