// SPDX-License-Identifier: Apache-2.0
package org.openbridge.transport.bt

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException

/**
 * Presents a connected RFCOMM stream ([RfcommStreams], normally an Android `BluetoothSocket`) as a
 * connected [java.net.Socket], so socket-based code such as `WearableConnection.overSocket(...)` in
 * `:core:transport` runs over Bluetooth unchanged.
 *
 * Delegate pattern: streams, liveness and close go to [delegate]. The TCP-only parts of the `Socket`
 * API behave as follows:
 * - `connect`/`bind`: throw [SocketException]. The RFCOMM link is established by [RfcommClient] first.
 * - `shutdownInput`/`shutdownOutput`, `sendUrgentData`: throw [SocketException]. RFCOMM has no half-close
 *   and no urgent data.
 * - `setSoTimeout`: only `0` (infinite) is accepted. `BluetoothSocket` has no read timeout, and silently
 *   ignoring one would hide a hang. Use the transport's peer timeout for liveness instead.
 * - TCP tuning knobs (`TCP_NODELAY`, `SO_KEEPALIVE`, buffer sizes, linger, traffic class, OOB inline,
 *   reuse address): accepted and remembered, so getters return what was set, but they have no effect
 *   on RFCOMM.
 * - Addresses: [getRemoteSocketAddress] returns a [BluetoothSocketAddress]. There is no [InetAddress],
 *   so [getInetAddress]/[getLocalAddress] return `null` and the port getters return `0`/`-1`.
 *
 * [close] is idempotent and thread-safe, and closing the delegate unblocks a blocked reader.
 */
public class RfcommSocketAdapter(private val delegate: RfcommStreams) : Socket() {
    private val lock = Any()

    @Volatile
    private var closed = false

    // Values of the TCP knobs (see class docs). Defaults mirror java.net.Socket's.
    @Volatile private var tcpNoDelay = false
    @Volatile private var keepAlive = false
    @Volatile private var oobInline = false
    @Volatile private var reuseAddress = false
    @Volatile private var trafficClass = 0
    @Volatile private var soLinger = -1
    @Volatile private var sendBufferSize = DEFAULT_BUFFER_SIZE
    @Volatile private var receiveBufferSize = DEFAULT_BUFFER_SIZE

    /** The stream this socket wraps. */
    public val streams: RfcommStreams get() = delegate

    @Throws(IOException::class)
    override fun getInputStream(): InputStream {
        ensureOpen()
        return delegate.inputStream
    }

    @Throws(IOException::class)
    override fun getOutputStream(): OutputStream {
        ensureOpen()
        return delegate.outputStream
    }

    @Throws(IOException::class)
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        try {
            delegate.close()
        } finally {
            // Releases java.net.Socket's own (never connected) impl and makes super's state consistent.
            try {
                super.close()
            } catch (_: IOException) {
            }
        }
    }

    override fun isClosed(): Boolean = closed

    override fun isConnected(): Boolean = !closed && delegate.isConnected

    override fun isBound(): Boolean = isConnected

    override fun isInputShutdown(): Boolean = closed

    override fun isOutputShutdown(): Boolean = closed

    override fun connect(endpoint: SocketAddress?) {
        throw SocketException("RFCOMM socket is already connected by RfcommClient; connect() is not supported")
    }

    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        connect(endpoint)
    }

    override fun bind(bindpoint: SocketAddress?) {
        throw SocketException("bind() is not supported on an RFCOMM socket")
    }

    override fun shutdownInput() {
        throw SocketException("RFCOMM has no half-close; close() the socket instead")
    }

    override fun shutdownOutput() {
        throw SocketException("RFCOMM has no half-close; close() the socket instead")
    }

    override fun sendUrgentData(data: Int) {
        throw SocketException("RFCOMM has no urgent data")
    }

    override fun getRemoteSocketAddress(): SocketAddress =
        BluetoothSocketAddress(delegate.remoteAddress, delegate.serviceUuid)

    override fun getLocalSocketAddress(): SocketAddress? = null

    override fun getInetAddress(): InetAddress? = null

    override fun getLocalAddress(): InetAddress? = null

    override fun getPort(): Int = 0

    override fun getLocalPort(): Int = -1

    override fun setSoTimeout(timeout: Int) {
        ensureOpen()
        if (timeout != 0) throw SocketException("SO_TIMEOUT is not supported on RFCOMM (requested $timeout ms)")
    }

    override fun getSoTimeout(): Int {
        ensureOpen()
        return 0
    }

    override fun setTcpNoDelay(on: Boolean) {
        ensureOpen(); tcpNoDelay = on
    }

    override fun getTcpNoDelay(): Boolean {
        ensureOpen(); return tcpNoDelay
    }

    override fun setKeepAlive(on: Boolean) {
        ensureOpen(); keepAlive = on
    }

    override fun getKeepAlive(): Boolean {
        ensureOpen(); return keepAlive
    }

    override fun setOOBInline(on: Boolean) {
        ensureOpen(); oobInline = on
    }

    override fun getOOBInline(): Boolean {
        ensureOpen(); return oobInline
    }

    override fun setReuseAddress(on: Boolean) {
        ensureOpen(); reuseAddress = on
    }

    override fun getReuseAddress(): Boolean {
        ensureOpen(); return reuseAddress
    }

    override fun setTrafficClass(tc: Int) {
        require(tc in 0..255) { "tc is not in range 0 -- 255" }
        ensureOpen(); trafficClass = tc
    }

    override fun getTrafficClass(): Int {
        ensureOpen(); return trafficClass
    }

    override fun setSoLinger(on: Boolean, linger: Int) {
        ensureOpen()
        if (on) require(linger >= 0) { "invalid value for SO_LINGER" }
        soLinger = if (on) minOf(linger, 65535) else -1
    }

    override fun getSoLinger(): Int {
        ensureOpen(); return soLinger
    }

    override fun setSendBufferSize(size: Int) {
        require(size > 0) { "negative send size" }
        ensureOpen(); sendBufferSize = size
    }

    override fun getSendBufferSize(): Int {
        ensureOpen(); return sendBufferSize
    }

    override fun setReceiveBufferSize(size: Int) {
        require(size > 0) { "invalid receive size" }
        ensureOpen(); receiveBufferSize = size
    }

    override fun getReceiveBufferSize(): Int {
        ensureOpen(); return receiveBufferSize
    }

    override fun toString(): String =
        "RfcommSocketAdapter[${getRemoteSocketAddress()}, ${if (closed) "closed" else if (isConnected) "connected" else "disconnected"}]"

    private fun ensureOpen() {
        if (closed) throw SocketException("Socket is closed")
    }

    private companion object {
        private const val DEFAULT_BUFFER_SIZE = 64 * 1024
    }
}
