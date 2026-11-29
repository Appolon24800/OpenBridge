/*
 * SPDX-FileCopyrightText: 2015, microG Project Team
 * SPDX-FileCopyrightText: 2026, OpenBridge contributors
 * SPDX-License-Identifier: Apache-2.0
 *
 * Ported from microg/Wearable WearableConnection.Listener, MessageListener.java and
 * ServerMessageListener.java. Modified by OpenBridge contributors, 2026: one Kotlin interface with no-op
 * defaults replaces the abstract classes; the hello/Connect logic of ServerMessageListener moved into
 * WearableConnection (role-driven); channel, asset and protocol-error callbacks added.
 */

package org.openbridge.transport

import org.openbridge.transport.proto.AckAsset
import org.openbridge.transport.proto.Connect
import org.openbridge.transport.proto.FetchAsset
import org.openbridge.transport.proto.FilePiece
import org.openbridge.transport.proto.Request
import org.openbridge.transport.proto.RootMessage
import org.openbridge.transport.proto.SetAsset
import org.openbridge.transport.proto.SetDataItem
import org.openbridge.transport.proto.SyncStart

/** A recoverable problem with inbound data. The link stays up; the offending input is dropped. */
public class ProtocolError(public val kind: Kind, message: String, cause: Throwable?) : Exception(message, cause) {
    public enum class Kind {
        /** Length prefix above `maxFrameSize`; the frame was skipped. */
        OVERSIZED_FRAME,

        /** Frame body is not a valid `MessagePiece`, has no data, or has bad piece numbering. */
        MALFORMED_PIECE,

        /** A multi-piece message was abandoned by a newer first piece on the same queue. */
        INCOMPLETE_MESSAGE,
        MESSAGE_TOO_LARGE,
        DIGEST_MISMATCH,

        /** Piece data is not a valid `RootMessage`. */
        MALFORMED_MESSAGE,

        /** Channel request for an unknown channel, bad control type, unexpected ack, duplicate open. */
        CHANNEL,

        /** Asset file pieces could not be assembled or verified. */
        ASSET,

        /** A [TransportListener] callback threw; the reader loop continued. */
        LISTENER_FAILURE,
    }
}

/**
 * Callbacks of one [TransportConnection]. All callbacks run on the connection's reader thread, in wire
 * order, except [onDisconnected] (runs on whichever thread closed the link) and channel callbacks caused
 * by local calls (run on the caller's thread). Calling `send*` from a callback is safe (sends are queued).
 * Do not block for long inside callbacks: inbound processing waits for you.
 */
public interface TransportListener {
    /** Every decoded inbound message, before typed dispatch (raw tap for logging / test servers). */
    public fun onMessage(connection: TransportConnection, message: RootMessage) {}

    /** The peer's `Connect` arrived; our `Connect` and `SyncStart` have been queued. */
    public fun onHandshakeComplete(connection: TransportConnection, remote: Connect) {}

    public fun onSyncStart(connection: TransportConnection, syncStart: SyncStart) {}

    /** An RPC addressed to us (empty `targetNodeId` or our node id). */
    public fun onRpcRequest(connection: TransportConnection, request: Request) {}

    /** An RPC addressed to another node (upstream: "TODO: find next hop"); we do not relay. */
    public fun onUnroutableRpc(connection: TransportConnection, request: Request) {}

    public fun onHeartbeat(connection: TransportConnection) {}

    public fun onDataItem(connection: TransportConnection, item: SetDataItem) {}

    /** Asset announcement. [hasAsset] is `RootMessage.hasAsset` of the same message. */
    public fun onSetAsset(connection: TransportConnection, setAsset: SetAsset, hasAsset: Boolean) {}

    public fun onAckAsset(connection: TransportConnection, ackAsset: AckAsset) {}

    public fun onFetchAsset(connection: TransportConnection, fetchAsset: FetchAsset) {}

    /** Every inbound `FilePiece` (also when [TransportConfig.assembleAssets] is on). */
    public fun onFilePiece(connection: TransportConnection, filePiece: FilePiece) {}

    /** A complete asset whose SHA-1 matched the final piece's digest; `AckAsset` was already queued. */
    public fun onAssetReceived(connection: TransportConnection, digest: String, data: ByteArray) {}

    /** The peer opened a channel. */
    public fun onChannelOpened(channel: WearableChannel) {}

    /** Inbound channel data, in order. The ack is queued after this returns. */
    public fun onChannelData(channel: WearableChannel, payload: ByteArray, finalMessage: Boolean) {}

    /** The peer acknowledged our data request [requestId]. */
    public fun onChannelAck(channel: WearableChannel, requestId: Long, finalMessage: Boolean) {}

    /** Channel closed by the peer, by us ([closedByPeer] = false), or because the link went down. */
    public fun onChannelClosed(channel: WearableChannel, errorCode: Int?, closedByPeer: Boolean) {}

    /** A message with no field we dispatch (e.g. only unknown fields). */
    public fun onUnknownMessage(connection: TransportConnection, message: RootMessage) {}

    public fun onProtocolError(connection: TransportConnection, error: ProtocolError) {}

    /** Called exactly once. [cause] is `null` for a local [TransportConnection.close]. */
    public fun onDisconnected(connection: TransportConnection, cause: Throwable?) {}
}
