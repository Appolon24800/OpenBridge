// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.session

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/**
 * One connected byte link: an input/output stream pair plus the [Closeable] that tears it down. Closing
 * [closeable] must unblock a pending read (for sockets: the socket itself).
 */
public class StreamPair(
    public val input: InputStream,
    public val output: OutputStream,
    public val closeable: Closeable,
    /** Human-readable peer description for logs/UI. */
    public val label: String,
) : Closeable {
    override fun close() {
        closeable.close()
    }

    public companion object {
        /** A connected [socket] (TCP, or `RfcommSocketAdapter` for Bluetooth). */
        @Throws(IOException::class)
        public fun ofSocket(socket: Socket, label: String = socket.remoteSocketAddress?.toString() ?: "socket"): StreamPair =
            StreamPair(socket.getInputStream(), socket.getOutputStream(), socket, label)
    }
}

/**
 * Opens links for [SessionManager]: one call to [open] per (re)connect attempt. [open] blocks and is called
 * on the session worker thread; [cancel] is called from another thread to abort a blocking [open]
 * (it must make [open] throw, or return promptly).
 */
public interface StreamPairFactory {
    /** Shown in session states and logs, e.g. "RFCOMM AA:BB:… / 5e8945b0-…" or "TCP 127.0.0.1:5601". */
    public val description: String

    @Throws(IOException::class)
    public fun open(): StreamPair

    public fun cancel() {}
}

/** Plain TCP client link, used by the JVM tests and tools with the fake watch of testserver/. The app itself only opens RFCOMM links. */
public class TcpStreamPairFactory(
    public val host: String,
    public val port: Int,
    private val connectTimeoutMillis: Int = 10_000,
) : StreamPairFactory {
    init {
        require(host.isNotBlank()) { "host must not be blank" }
        require(port in 1..65535) { "port out of range: $port" }
    }

    private val pending = AtomicReference<Socket?>(null)

    @Volatile private var cancelled = false

    override val description: String get() = "TCP $host:$port"

    override fun open(): StreamPair {
        cancelled = false
        val socket = Socket()
        pending.set(socket)
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMillis)
            if (cancelled) throw IOException("TCP connect cancelled")
            return StreamPair.ofSocket(socket, description)
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            throw e
        } finally {
            pending.compareAndSet(socket, null)
        }
    }

    override fun cancel() {
        cancelled = true
        pending.getAndSet(null)?.let {
            try {
                it.close()
            } catch (_: IOException) {
            }
        }
    }

    public companion object {
        public const val DEFAULT_HOST: String = "127.0.0.1"
        public const val DEFAULT_PORT: Int = 5601

        /** Parses "host:port" (or "host", using [DEFAULT_PORT]). Returns null on bad input. */
        public fun parseHostPort(text: String): Pair<String, Int>? {
            val t = text.trim()
            if (t.isEmpty()) return null
            val colon = t.lastIndexOf(':')
            if (colon < 0) return t to DEFAULT_PORT
            val host = t.substring(0, colon).trim().removePrefix("[").removeSuffix("]")
            val port = t.substring(colon + 1).trim().toIntOrNull() ?: return null
            if (host.isEmpty() || port !in 1..65535) return null
            return host to port
        }
    }
}
