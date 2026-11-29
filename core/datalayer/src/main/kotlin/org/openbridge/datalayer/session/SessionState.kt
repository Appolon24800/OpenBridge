// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.session

import org.openbridge.transport.proto.Connect

/** Lifecycle of a [SessionManager], exposed as `StateFlow<SessionState>`. */
public sealed interface SessionState {
    /** Nothing running (initial state, and after [SessionManager.disconnect]). */
    public data object Idle : SessionState

    /**
     * An attempt is in progress. [phase] is [Phase.LINK] while the byte link is being opened and
     * [Phase.HANDSHAKE] once it is open and we wait for the peer's `Connect`.
     */
    public data class Connecting(
        val target: String,
        val attempt: Int,
        val phase: Phase,
        val session: Int,
    ) : SessionState

    /** The peer's `Connect` arrived (our `Connect` + `SyncStart` are queued): the data-layer session is up. */
    public data class Connected(
        val target: String,
        val session: Int,
        val peerNodeId: String?,
        val remoteConnect: Connect,
    ) : SessionState

    /** Waiting [delayMillis] before attempt [nextAttempt], after [reason]. */
    public data class Reconnecting(
        val target: String,
        val nextAttempt: Int,
        val delayMillis: Long,
        val reason: String,
    ) : SessionState

    /** Gave up (non-retryable error, reconnect disabled, or `maxAttempts` reached). Call connect() again to retry. */
    public data class Failed(val target: String, val reason: String, val cause: Throwable? = null) : SessionState

    public enum class Phase { LINK, HANDSHAKE }
}

/** Short label for UIs: "Idle", "Connecting", "Connected", "Reconnecting", "Failed". */
public val SessionState.label: String
    get() = when (this) {
        SessionState.Idle -> "Idle"
        is SessionState.Connecting -> "Connecting"
        is SessionState.Connected -> "Connected"
        is SessionState.Reconnecting -> "Reconnecting"
        is SessionState.Failed -> "Failed"
    }

/** True while a worker is running (connecting, connected or waiting to reconnect). */
public val SessionState.isActive: Boolean
    get() = this is SessionState.Connecting || this is SessionState.Connected || this is SessionState.Reconnecting
