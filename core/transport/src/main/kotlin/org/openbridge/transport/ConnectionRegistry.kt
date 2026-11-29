/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Thread-safe replacement for microG GmsCore WearableImpl.activeConnections (a plain HashMap read and
 * written from several threads, with unchecked get(nodeId).writeMessage(...) calls).
 */

package org.openbridge.transport

import org.openbridge.transport.proto.Connect
import java.util.concurrent.ConcurrentHashMap

/** Active connections by peer node id. All operations are thread-safe. */
public class ConnectionRegistry {
    private val connections = ConcurrentHashMap<String, TransportConnection>()

    /** Registers [connection] for [nodeId]; returns the connection it replaced, if any. */
    public fun register(nodeId: String, connection: TransportConnection): TransportConnection? =
        connections.put(nodeId, connection)

    /** Removes [nodeId] only if it still maps to [connection] (a newer reconnect is left alone). */
    public fun unregister(nodeId: String, connection: TransportConnection): Boolean =
        connections.remove(nodeId, connection)

    /** The open connection for [nodeId], or `null`. Never returns a closed connection. */
    public operator fun get(nodeId: String): TransportConnection? = connections[nodeId]?.takeIf { it.isOpen }

    public val nodeIds: Set<String> get() = connections.filterValues { it.isOpen }.keys.toSet()

    public val all: Collection<TransportConnection> get() = connections.values.filter { it.isOpen }

    public fun closeAll() {
        for ((nodeId, connection) in connections) {
            connections.remove(nodeId, connection)
            connection.close()
        }
    }

    /**
     * Wraps [delegate] so every connection registers itself under the peer's node id when its handshake
     * completes and unregisters when it goes down.
     */
    public fun tracking(delegate: TransportListener): TransportListener = TrackingListener(this, delegate)

    private class TrackingListener(
        private val registry: ConnectionRegistry,
        private val delegate: TransportListener,
    ) : TransportListener by delegate {
        override fun onHandshakeComplete(connection: TransportConnection, remote: Connect) {
            remote.id?.let { nodeId ->
                val previous = registry.register(nodeId, connection)
                if (previous != null && previous !== connection) previous.close()
            }
            delegate.onHandshakeComplete(connection, remote)
        }

        override fun onDisconnected(connection: TransportConnection, cause: Throwable?) {
            connection.peerNodeId?.let { registry.unregister(it, connection) }
            delegate.onDisconnected(connection, cause)
        }
    }
}
