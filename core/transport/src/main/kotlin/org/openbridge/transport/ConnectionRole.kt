/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

/**
 * Which side of the Wear OS data-layer link this process plays. The wire protocol is the same in both
 * directions; the role only decides who speaks first in the hello exchange.
 *
 * - [PHONE]: sends its `Connect` as soon as the link is up (what microG's `ServerMessageListener` does),
 *   then answers the peer's `Connect` with a `SyncStart`.
 * - [WATCH]: waits for the peer's `Connect`, then replies with its own `Connect` followed by a `SyncStart`.
 *   This keeps a watch-role node (the test server, or a phone-role unit test peer) from racing the phone.
 *
 * The real stock watch's ordering is not yet captured (docs/protocol/handshake-sequence.md steps 4-5),
 * so both behaviours can be overridden with [TransportConfig.sendConnectOnStart].
 */
public enum class ConnectionRole(public val sendsConnectFirst: Boolean) {
    PHONE(sendsConnectFirst = true),
    WATCH(sendsConnectFirst = false),
}

/** Lifecycle of a [TransportConnection]. */
public enum class ConnectionState {
    /** Created, [TransportConnection.start] not yet called. */
    NEW,

    /** Reader and writer running; the peer's `Connect` has not arrived yet. */
    HANDSHAKING,

    /** The peer's `Connect` arrived and our `Connect`/`SyncStart` were queued. */
    ESTABLISHED,

    /** Closed locally or by the peer. Terminal. */
    CLOSED,
}
