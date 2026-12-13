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
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    private var thread: Thread? = null

    /**
     * Listens until [stop]. The first listen happens here, so a refused one throws to the caller. When
     * Bluetooth restarts, the stack closes the socket and accept() fails at once; the listener then
     * listens again every few seconds until the adapter is back. Until 2026-12-13 it called accept() on
     * the dead socket in a loop, and the watch could not attach until the companion service restarted.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    @SuppressLint("MissingPermission")
    public fun start() {
        check(running.compareAndSet(false, true)) { "Flow15 listener is already running" }
        serverSocket = try {
            adapter.listenUsingRfcommWithServiceRecord(serviceName, serviceUuid)
        } catch (error: IOException) {
            running.set(false)
            throw error
        }
        thread = Thread({ acceptLoop() }, "openbridge-flow15-accept").also {
            it.isDaemon = true
            it.start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun acceptLoop() {
        while (running.get()) {
            val socket = serverSocket ?: relisten() ?: break
            val accepted = try {
                socket.accept()
            } catch (_: IOException) {
                closeQuietly(socket)
                serverSocket = null
                continue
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
        serverSocket?.let(::closeQuietly)
    }

    /**
     * A new server socket after the old one died, or null once [stop] was called. The first try is at
     * once, so a socket that failed while Bluetooth stayed on is replaced without a gap; while Bluetooth
     * is off each listen fails and the next try waits.
     */
    @SuppressLint("MissingPermission")
    private fun relisten(): BluetoothServerSocket? {
        var first = true
        while (running.get()) {
            if (!first) {
                try {
                    Thread.sleep(RELISTEN_DELAY_MILLIS)
                } catch (_: InterruptedException) {
                    return null
                }
                if (!running.get()) return null
            }
            first = false
            val socket = try {
                adapter.listenUsingRfcommWithServiceRecord(serviceName, serviceUuid)
            } catch (_: IOException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
            serverSocket = socket
            if (running.get()) return socket
            closeQuietly(socket)
            return null
        }
        return null
    }

    private fun closeQuietly(socket: BluetoothServerSocket) {
        try {
            socket.close()
        } catch (_: IOException) {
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
        serverSocket?.let(::closeQuietly)
        serverSocket = null
        thread?.interrupt()
        thread = null
    }

    public companion object {
        private const val RELISTEN_DELAY_MILLIS = 3_000L

        public val FLOW_UUID: UUID = UUID.fromString("fafbdd20-83f0-4389-addf-917ac9dae5b2")
        public val FLOW15_UUID: UUID = UUID.fromString("e9dc66d5-e94f-4ba5-809d-cc5595eefa71")
    }
}
