// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.session

import org.openbridge.transport.ConnectionRole
import org.openbridge.transport.RpcSequence
import org.openbridge.transport.SeqIdProvider
import org.openbridge.transport.TransportConfig
import org.openbridge.transport.TransportLogger
import org.openbridge.transport.proto.Connect

/**
 * The handshake values we put on the wire. Every default is read from core/transport
 * (`TransportConfig.microgConnect` and `TransportConfig`'s defaults), so this class never invents a value;
 * every field can be overridden for the H2 experiments (the stock watch's expectations are UNKNOWN,
 * handshake-sequence.md §2.2).
 *
 * - [syncStartVersion]: `SyncStart.version` ("version" in the docs; microG 2).
 * - [unknown4], [peerVersion], [peerMinimumVersion]: `Connect` fields 4, 5, 6. `null` leaves a field unset.
 *   microG sends unknown4=3, peerVersion=1 and no peerMinimumVersion.
 * - [handshakeTimeoutMillis]: how long a link may stay open without the peer's `Connect` before the
 *   attempt counts as failed (and is retried). `null` waits forever (useful to watch a silent watch in H2).
 * - [heartbeatAfterRpc], [rpcGeneration], [maxOutboundPieceSize]: host-adoption.md §3.4 variables
 *   `HEARTBEAT_AFTER_RPC`, `RPC_GENERATION`, `MAX_OUTBOUND_PIECE`; they pass straight through to
 *   `TransportConfig` (microG defaults, no splitting).
 */
public data class HandshakeConfig(
    val syncStartVersion: Int = TRANSPORT_DEFAULTS.syncStartVersion,
    val unknown4: Int? = MICROG_CONNECT.unknown4,
    val peerVersion: Int? = MICROG_CONNECT.peerVersion,
    val peerMinimumVersion: Int? = MICROG_CONNECT.peerMinimumVersion,
    val sendConnectFirst: Boolean = ConnectionRole.PHONE.sendsConnectFirst,
    /** Advertise the session as a phone-switching session (Connect.isMigrating). */
    val isMigrating: Boolean = false,
    val sendSyncStart: Boolean = TRANSPORT_DEFAULTS.sendSyncStart,
    val heartbeatAfterHandshake: Boolean = TRANSPORT_DEFAULTS.heartbeatAfterHandshake,
    val cloudSeqId: Long? = TRANSPORT_DEFAULTS.cloudSeqId,
    val heartbeatAfterRpc: Boolean = TRANSPORT_DEFAULTS.heartbeatAfterRpc,
    val heartbeatIntervalMillis: Long? = TRANSPORT_DEFAULTS.heartbeatIntervalMillis,
    val peerTimeoutMillis: Long? = TRANSPORT_DEFAULTS.peerTimeoutMillis,
    val rpcGeneration: Int = TRANSPORT_DEFAULTS.rpcGeneration,
    val maxOutboundPieceSize: Int? = TRANSPORT_DEFAULTS.maxOutboundPieceSize,
    val handshakeTimeoutMillis: Long? = 30_000,
) {
    init {
        require(handshakeTimeoutMillis == null || handshakeTimeoutMillis > 0) { "handshakeTimeoutMillis must be > 0" }
        require(maxOutboundPieceSize == null || maxOutboundPieceSize > 0) { "maxOutboundPieceSize must be > 0" }
    }

    /** Our `Connect` for [identity]: microG's template with this config's overrides applied. */
    public fun buildConnect(identity: NodeIdentity): Connect =
        TransportConfig.microgConnect(
            nodeId = identity.nodeId,
            name = identity.name,
            peerAndroidId = identity.peerAndroidId,
            networkId = identity.effectiveNetworkId,
        ).copy(
            unknown4 = unknown4,
            peerVersion = peerVersion,
            peerMinimumVersion = peerMinimumVersion,
            // Stock normal sessions omit field 9. Emit it only for the transfer handshake.
            isMigrating = isMigrating.takeIf { it },
        )

    /** The PHONE-role [TransportConfig] for one session. [rpcSequence] numbers the RPCs over every session; null is microG's per-connection counter. */
    public fun toTransportConfig(
        identity: NodeIdentity,
        seqIds: SeqIdProvider,
        logger: TransportLogger,
        rpcSequence: RpcSequence? = null,
    ): TransportConfig = TransportConfig(
        role = ConnectionRole.PHONE,
        localConnect = buildConnect(identity),
        sendConnectOnStart = sendConnectFirst,
        sendSyncStart = sendSyncStart,
        syncStartVersion = syncStartVersion,
        heartbeatAfterHandshake = heartbeatAfterHandshake,
        cloudSeqId = cloudSeqId,
        seqIds = seqIds,
        heartbeatAfterRpc = heartbeatAfterRpc,
        heartbeatIntervalMillis = heartbeatIntervalMillis,
        peerTimeoutMillis = peerTimeoutMillis,
        rpcGeneration = rpcGeneration,
        rpcSequence = rpcSequence,
        maxOutboundPieceSize = maxOutboundPieceSize,
        logger = logger,
    )

    public companion object {
        private val MICROG_CONNECT: Connect = TransportConfig.microgConnect(nodeId = "0", name = "template")
        private val TRANSPORT_DEFAULTS: TransportConfig =
            TransportConfig(role = ConnectionRole.PHONE, localConnect = MICROG_CONNECT)
    }
}

/**
 * Reconnect backoff: the delay before retry `n` (1-based) is `initialDelayMillis * multiplier^(n-1)`,
 * capped at [maxDelayMillis] (handshake-sequence.md §4.2 suggests 1 s, 2 s, 4 s … cap 60 s).
 * [maxAttempts] counts consecutive failed attempts, including links that drop within 10 seconds of
 * the handshake. A link that lasts at least 10 seconds resets the count. `null` retries indefinitely.
 */
public data class ReconnectPolicy(
    val enabled: Boolean = true,
    val initialDelayMillis: Long = 1_000,
    val multiplier: Double = 2.0,
    val maxDelayMillis: Long = 60_000,
    val maxAttempts: Int? = null,
) {
    init {
        require(initialDelayMillis >= 0 && maxDelayMillis >= 0) { "delays must be >= 0" }
        require(multiplier >= 1.0) { "multiplier must be >= 1" }
        require(maxAttempts == null || maxAttempts >= 1) { "maxAttempts must be >= 1" }
    }

    /** Delay after [failures] consecutive failures (>= 1). */
    public fun delayAfter(failures: Int): Long {
        require(failures >= 1)
        var delay = initialDelayMillis.toDouble()
        repeat(failures - 1) {
            delay *= multiplier
            if (delay >= maxDelayMillis) return maxDelayMillis
        }
        return minOf(delay, maxDelayMillis.toDouble()).toLong()
    }

    public companion object {
        public val NONE: ReconnectPolicy = ReconnectPolicy(enabled = false)
    }
}
