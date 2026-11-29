/*
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.openbridge.transport

import org.openbridge.transport.proto.AppKey
import org.openbridge.transport.proto.Connect
import org.openbridge.transport.proto.FetchAsset
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** An outbound RPC: the exact [request] put on the wire and when it was written. */
public class SentRpc(public val request: Request, public val written: CompletableFuture<Unit>) {
    /** The id microG's `sendMessage` returns to apps: `(generation + 527) * 31 + requestId`. */
    public val messageId: Int get() = ((request.generation ?: 0) + 527) * 31 + (request.requestId ?: 0)
}

/**
 * One data-layer session with one peer node over one link, usable in either [ConnectionRole].
 *
 * Every `send*` call is thread-safe and non-blocking: the message is encoded on the calling thread and
 * queued for the connection's single writer thread, so frames are never interleaved. The returned future
 * completes when the bytes were handed to the link, or fails with [ConnectionClosedException] / the I/O
 * error.
 */
public interface TransportConnection : Closeable {
    public val role: ConnectionRole
    public val config: TransportConfig
    public val state: ConnectionState
    public val isOpen: Boolean get() = state != ConnectionState.CLOSED
    public val localNodeId: String get() = config.localNodeId

    /** The peer's `Connect`, once received. */
    public val remoteConnect: Connect?

    /** The peer's node id (`remoteConnect.id`), once received. */
    public val peerNodeId: String? get() = remoteConnect?.id

    /** The peer's last `SyncStart`, if it sent one. */
    public val remoteSyncStart: SyncStart?

    /** Starts the reader and writer threads (and sends our `Connect` if the role speaks first). */
    public fun start()

    /** Queues any root message unchanged. */
    public fun send(message: RootMessage): CompletableFuture<Unit>

    /** Queues an empty `Heartbeat`. */
    public fun sendHeartbeat(): CompletableFuture<Unit>

    /**
     * Sends an RPC (`RootMessage.rpcRequest`) the way microG's `WearableImpl.sendMessage` does.
     * [targetNodeId] defaults to the peer.
     */
    public fun sendRpc(
        path: String,
        data: ByteArray,
        packageName: String,
        signatureDigest: String?,
        targetNodeId: String? = null,
    ): SentRpc

    /** Sends a data item (`RootMessage.setDataItem`). */
    public fun sendDataItem(item: SetDataItem): CompletableFuture<Unit>

    /**
     * Sends an asset like microG's `syncAssetToPeer`: a `SetAsset` announcement (`hasAsset=true`) followed by
     * `FilePiece`s; the final piece carries the asset digest. Completes when the last piece was written.
     * Returns the asset digest via [AssetTransfer.digest].
     */
    public fun sendAsset(data: ByteArray, appKeys: List<AppKey>): AssetTransfer

    public fun sendAckAsset(digest: String): CompletableFuture<Unit>

    public fun sendFetchAsset(fetchAsset: FetchAsset): CompletableFuture<Unit>

    /** Opens a channel to the peer. We are its operator (`fromChannelOperator=true` on our requests). */
    public fun openChannel(path: String, packageName: String, signatureDigest: String?): WearableChannel

    /** Currently open channels (both directions). */
    public val channels: Collection<WearableChannel>

    /** Waits until the connection is closed and its threads finished. */
    public fun awaitClosed(timeout: Long, unit: TimeUnit): Boolean

    /** Closes the link. Pending sends fail; open channels are closed locally. Idempotent. */
    override fun close()
}

/** Result of [TransportConnection.sendAsset]. */
public class AssetTransfer(
    public val digest: String,
    /** The `FilePiece.fileName` used (digest of the encoded announcement, as upstream). */
    public val fileName: String,
    public val written: CompletableFuture<Unit>,
)

/** The connection was closed before the message could be written. */
public class ConnectionClosedException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)
