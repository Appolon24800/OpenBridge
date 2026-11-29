// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketAddress
import java.util.Locale
import java.util.UUID

/**
 * The parts of an RFCOMM byte stream that the [RfcommSocketAdapter] delegates to.
 *
 * Android's `BluetoothSocket` is final and cannot be faked in a JVM unit test, so the adapter and the
 * [RfcommClient] talk to this interface instead. [BluetoothSocketStreams] is the production implementation.
 */
public interface RfcommStreams : Closeable {
    /** Remote Bluetooth address, `AA:BB:CC:DD:EE:FF`. */
    public val remoteAddress: String

    /** The service UUID this stream was opened for, if known. */
    public val serviceUuid: UUID?

    /** True once the underlying socket is connected and not yet closed. */
    public val isConnected: Boolean

    @get:Throws(IOException::class)
    public val inputStream: InputStream

    @get:Throws(IOException::class)
    public val outputStream: OutputStream

    /** Closes the stream. Must unblock a reader blocked in [inputStream] and a pending [PendingRfcomm.connect]. */
    @Throws(IOException::class)
    override fun close()
}

/** An [RfcommStreams] that is not yet connected. [connect] blocks until the link is up or fails. */
public interface PendingRfcomm : RfcommStreams {
    @Throws(IOException::class)
    public fun connect()
}

/** [SocketAddress] for an RFCOMM peer, returned by [RfcommSocketAdapter.getRemoteSocketAddress]. */
public class BluetoothSocketAddress(address: String, public val serviceUuid: UUID? = null) : SocketAddress() {
    /** Normalised (upper-case) Bluetooth address. */
    public val address: String = BluetoothAddresses.normalize(address)

    override fun equals(other: Any?): Boolean =
        other is BluetoothSocketAddress && other.address == address && other.serviceUuid == serviceUuid

    override fun hashCode(): Int = address.hashCode() * 31 + (serviceUuid?.hashCode() ?: 0)

    override fun toString(): String = if (serviceUuid == null) "bt://$address" else "bt://$address/$serviceUuid"

    private companion object {
        private const val serialVersionUID: Long = 1L
    }
}

/** Pure helpers for `AA:BB:CC:DD:EE:FF` style Bluetooth device addresses. */
public object BluetoothAddresses {
    private val PATTERN = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

    public fun isValid(address: String): Boolean = PATTERN.matches(address)

    /** Upper-cases [address] after validating it; throws [IllegalArgumentException] for anything else. */
    public fun normalize(address: String): String {
        require(isValid(address)) { "Not a Bluetooth address: '$address'" }
        return address.uppercase(Locale.ROOT)
    }

    /** Parses [address] into its 6 bytes, most significant first (the order Android prints). */
    public fun toBytes(address: String): ByteArray {
        val normalized = normalize(address)
        return ByteArray(6) { i -> normalized.substring(i * 3, i * 3 + 2).toInt(16).toByte() }
    }

    public fun fromBytes(bytes: ByteArray): String {
        require(bytes.size == 6) { "A Bluetooth address has 6 bytes, got ${bytes.size}" }
        return bytes.joinToString(":") { String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF) }
    }
}
