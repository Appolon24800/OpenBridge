/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

import org.openbridge.transport.proto.Connect

/** Supplies the per-node sequence ids advertised in our `SyncStart` table. */
public fun interface SeqIdProvider {
    public fun currentSeqId(nodeId: String): Long
}

/** Minimal logging hook so the library never writes to stdout (upstream used `System.out`). */
public fun interface TransportLogger {
    public fun log(level: Level, message: String, error: Throwable?)

    public enum class Level { DEBUG, INFO, WARN }

    public companion object {
        public val NONE: TransportLogger = TransportLogger { _, _, _ -> }
    }
}

/**
 * Configuration of one [WearableConnection]. Defaults reproduce microG's behaviour where it is known;
 * values the docs mark UNKNOWN (heartbeat interval, outbound piece size, channel flow control) default
 * to "off" so we never invent protocol behaviour the watch did not ask for.
 */
public data class TransportConfig(
    val role: ConnectionRole,
    /** Our hello. `id` (the local node id) is required. See [microgConnect] for upstream's values. */
    val localConnect: Connect,
    /** Send our `Connect` as soon as the link starts (else: after the peer's `Connect`). */
    val sendConnectOnStart: Boolean = role.sendsConnectFirst,
    /** Answer the peer's `Connect` with a `SyncStart` (microG MessageHandler.onConnect). */
    val sendSyncStart: Boolean = true,
    /** `SyncStart.version`; microG sends 2. */
    val syncStartVersion: Int = 2,
    /** Send one empty `Heartbeat` immediately after the handshake sync message. */
    val heartbeatAfterHandshake: Boolean = false,
    /** Value of the leading `"cloud"` sync-table entry; `null` omits the entry. microG sends 1. */
    val cloudSeqId: Long? = 1L,
    /** Seq ids for the local and peer entries of our sync table. */
    val seqIds: SeqIdProvider = SeqIdProvider { 0L },
    /** Reply to every inbound RPC with an empty `Heartbeat` (microG MessageHandler.onRpcRequest). */
    val heartbeatAfterRpc: Boolean = true,
    /** Send a `Heartbeat` after this much outbound idle time once established; `null` = never. */
    val heartbeatIntervalMillis: Long? = null,
    /** Close the link if nothing at all is received for this long; `null` = never. */
    val peerTimeoutMillis: Long? = null,
    /** Largest inbound frame we buffer (upstream MAX_PIECE_SIZE, 20 MiB). */
    val maxFrameSize: Int = 20 * 1024 * 1024,
    /**
     * Frames above [maxFrameSize] but at most this size are read and discarded (the stream stays in sync).
     * A length prefix above this is treated as a desynchronised stream and closes the link.
     */
    val maxSkippableFrameSize: Long = 256L * 1024 * 1024,
    /** Upper bound for a reassembled multi-piece message. */
    val maxMessageSize: Int = 64 * 1024 * 1024,
    /** Split outbound messages into `MessagePiece`s of at most this many data bytes; `null` = never split. */
    val maxOutboundPieceSize: Int? = null,
    /** Max un-acked outbound data requests per channel; `null` = no flow control (acks still tracked). */
    val channelSendWindow: Int? = null,
    /** How long [WearableChannel.send] waits for window space. */
    val channelWindowTimeoutMillis: Long = 30_000,
    /** Reassemble inbound `FilePiece`s into whole assets, verify the digest and send `AckAsset`. */
    val assembleAssets: Boolean = true,
    /** Upper bound for one reassembled asset. */
    val maxAssetSize: Int = 64 * 1024 * 1024,
    /** Connection-wide memory cap for incomplete messages and assets. */
    val maxIncompleteAssemblyBytes: Int = 64 * 1024 * 1024,
    /** Connection-wide count cap for incomplete messages and assets. */
    val maxIncompleteAssemblies: Int = 64,
    /** Maximum encoded bytes waiting for the single outbound writer. */
    val maxOutboundBytes: Int = 4 * 1024 * 1024,
    /** Maximum outbound batches waiting for the writer. */
    val maxOutboundBatches: Int = 256,
    /** Chunk size for outbound asset `FilePiece`s (microG WearableImpl.syncAssetToPeer uses 12215). */
    val assetPieceSize: Int = 12215,
    /** `Request.generation` stamped on outbound RPCs that take no id from [rpcSequence]. */
    val rpcGeneration: Int = 1,
    /**
     * The generation and the request ids of outbound RPCs. `null` is microG's behaviour: [rpcGeneration]
     * and a counter from 1 on each connection. A stock peer drops such ids once it has seen them, so a
     * phone that talks to one supplies a sequence ([RpcSequence]).
     */
    val rpcSequence: RpcSequence? = null,
    val logger: TransportLogger = TransportLogger.NONE,
    /** Account names supplied by the owner for a one-time phone transfer. Kept only in memory. */
    val transferAccounts: Set<String>? = null,
) {
    init {
        require(!localConnect.id.isNullOrEmpty()) { "localConnect.id (the local node id) is required" }
        require(maxFrameSize > 0) { "maxFrameSize must be > 0" }
        require(maxSkippableFrameSize >= maxFrameSize) { "maxSkippableFrameSize must be >= maxFrameSize" }
        require(maxOutboundPieceSize == null || maxOutboundPieceSize > 0) { "maxOutboundPieceSize must be > 0" }
        require(channelSendWindow == null || channelSendWindow > 0) { "channelSendWindow must be > 0" }
        require(heartbeatIntervalMillis == null || heartbeatIntervalMillis > 0) { "heartbeatIntervalMillis must be > 0" }
        require(peerTimeoutMillis == null || peerTimeoutMillis > 0) { "peerTimeoutMillis must be > 0" }
        require(transferAccounts == null || (role == ConnectionRole.PHONE && localConnect.isMigrating == true)) {
            "Transfer accounts require a phone-switching connection"
        }
        require(assetPieceSize > 0) { "assetPieceSize must be > 0" }
        require(maxIncompleteAssemblyBytes > 0) { "maxIncompleteAssemblyBytes must be > 0" }
        require(maxIncompleteAssemblies > 0) { "maxIncompleteAssemblies must be > 0" }
        require(maxOutboundBytes > 0) { "maxOutboundBytes must be > 0" }
        require(maxOutboundBatches > 0) { "maxOutboundBatches must be > 0" }
    }

    /** The local node id (`localConnect.id`). */
    public val localNodeId: String get() = localConnect.id!!

    public companion object {
        /**
         * The `Connect` microG's MessageHandler sends: `peerVersion=1`, `unknown4=3`, plus node id, name,
         * Android id and network id. These are 2015-era values (risk-notes §1 rank 4); replace them with
         * captured stock values once H1 exists.
         */
        public fun microgConnect(
            nodeId: String,
            name: String,
            peerAndroidId: Long = 0L,
            networkId: String? = nodeId,
        ): Connect = Connect(
            id = nodeId,
            name = name,
            peerAndroidId = peerAndroidId,
            unknown4 = 3,
            peerVersion = 1,
            networkId = networkId,
        )
    }
}
