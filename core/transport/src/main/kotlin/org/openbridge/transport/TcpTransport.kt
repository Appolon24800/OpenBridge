/*
 * SPDX-FileCopyrightText: 2015, microG Project Team
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Ported from microg/Wearable SocketConnectionThread.java (serverListen, clientConnect).
 * Modified by OpenBridge contributors, 2026: the server serves any number of concurrent peers (upstream ran
 * one session at a time on the accept thread), tracks them in a thread-safe set and closes them on close();
 * bind address/port are parameters (port 0 = ephemeral, for tests). Intended for tests and the testserver.
 */

package org.openbridge.transport

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap

/** Builds a (not yet started) connection for an accepted or connected socket. */
public fun interface ConnectionFactory {
    @Throws(IOException::class)
    public fun create(socket: Socket): WearableConnection
}

/** TCP listener that runs one [WearableConnection] per accepted socket. */
public class TcpConnectionServer @JvmOverloads constructor(
    private val factory: ConnectionFactory,
    port: Int = 0,
    bindAddress: InetAddress = InetAddress.getLoopbackAddress(),
    private val logger: TransportLogger = TransportLogger.NONE,
) : Closeable {
    private val serverSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(bindAddress, port))
    }
    private val active: MutableSet<WearableConnection> = ConcurrentHashMap.newKeySet()
    private val acceptThread = Thread(::acceptLoop, "wear-tcp-accept-${serverSocket.localPort}").apply { isDaemon = true }

    @Volatile private var closed = false

    /** The bound port (useful with port 0). */
    public val localPort: Int get() = serverSocket.localPort

    /** Connections accepted and still open. */
    public val connections: Collection<WearableConnection> get() = active.filter { it.isOpen }

    public fun start(): TcpConnectionServer {
        acceptThread.start()
        return this
    }

    private fun acceptLoop() {
        while (!closed) {
            val socket = try {
                serverSocket.accept()
            } catch (e: SocketException) {
                if (!closed) logger.log(TransportLogger.Level.WARN, "accept failed", e)
                break
            } catch (e: IOException) {
                logger.log(TransportLogger.Level.WARN, "accept failed", e)
                continue
            }
            try {
                socket.tcpNoDelay = true
                val connection = factory.create(socket)
                active.removeIf { !it.isOpen }
                active += connection
                connection.start()
                if (closed) connection.close()
            } catch (e: Exception) {
                logger.log(TransportLogger.Level.WARN, "Could not start connection for ${socket.remoteSocketAddress}", e)
                try {
                    socket.close()
                } catch (ignored: IOException) {
                }
            }
        }
    }

    /** Stops accepting and closes every connection it started. */
    override fun close() {
        closed = true
        try {
            serverSocket.close()
        } catch (e: IOException) {
            logger.log(TransportLogger.Level.DEBUG, "Error closing server socket", e)
        }
        for (connection in active) connection.close()
        active.clear()
    }
}

/** TCP client side (upstream `SocketConnectionThread.clientConnect`). */
public object TcpConnector {
    /** Connects to [host]:[port] and returns the started connection. */
    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    public fun connect(
        port: Int,
        factory: ConnectionFactory,
        host: InetAddress = InetAddress.getLoopbackAddress(),
        connectTimeoutMillis: Int = 10_000,
    ): WearableConnection {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMillis)
            return factory.create(socket).also { it.start() }
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }
}
