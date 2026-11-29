package org.openbridge.bridges

/**
 * Narrow session boundary used by both bridges.
 *
 * Implementations must return false when no established peer is available. Bridges do not queue or replay
 * application messages after reconnect.
 */
public fun interface BridgeSession {
    public fun send(path: String, payload: ByteArray): Boolean
}
