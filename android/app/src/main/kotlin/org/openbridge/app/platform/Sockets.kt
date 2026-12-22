package org.openbridge.app.platform

import android.annotation.SuppressLint
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** The RFCOMM sockets Rust holds, by the number it knows them by. */
@SuppressLint("MissingPermission") // a missing permission throws SecurityException, which Rust tells apart
internal object Sockets {
    private val open = ConcurrentHashMap<Int, Closeable>()
    private val lastHandle = AtomicInteger()

    /** A socket to a service of a device. Secure, as the stock companion app opens it. */
    fun open(address: String, uuid: String): Int =
        keep(Bluetooth.ready().getRemoteDevice(address).createRfcommSocketToServiceRecord(UUID.fromString(uuid)))

    fun connect(handle: Int) {
        cancelDiscovery()
        socket(handle).connect()
    }

    fun listen(name: String, uuid: String): Int =
        keep(Bluetooth.ready().listenUsingRfcommWithServiceRecord(name, UUID.fromString(uuid)))

    fun accept(handle: Int): Int {
        val server = open[handle] as? BluetoothServerSocket ?: throw closed(handle)
        return keep(server.accept())
    }

    fun remoteAddress(handle: Int): String = socket(handle).remoteDevice.address

    fun read(handle: Int, buffer: ByteArray): Int = socket(handle).inputStream.read(buffer)

    fun write(handle: Int, data: ByteArray) {
        val stream = socket(handle).outputStream
        stream.write(data)
        stream.flush()
    }

    /** Also ends a connect, an accept or a read that another thread waits in. */
    fun close(handle: Int) {
        val socket = open.remove(handle) ?: return
        runCatching { socket.close() }
    }

    private fun keep(socket: Closeable): Int {
        val handle = lastHandle.incrementAndGet()
        open[handle] = socket
        return handle
    }

    private fun socket(handle: Int): BluetoothSocket = open[handle] as? BluetoothSocket ?: throw closed(handle)

    private fun closed(handle: Int) = IOException("Socket $handle is closed")

    /** A running discovery slows down or breaks an RFCOMM connect. Without BLUETOOTH_SCAN there is none to stop. */
    private fun cancelDiscovery() {
        try {
            Bluetooth.adapter?.cancelDiscovery()
        } catch (_: SecurityException) {
        }
    }
}
