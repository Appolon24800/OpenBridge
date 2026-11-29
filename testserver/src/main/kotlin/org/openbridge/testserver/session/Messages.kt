package org.openbridge.testserver.session

import okio.ByteString
import org.microg.wearable.proto.Connect
import org.microg.wearable.proto.Heartbeat
import org.microg.wearable.proto.Request
import org.microg.wearable.proto.RootMessage
import org.microg.wearable.proto.SetDataItem
import org.microg.wearable.proto.SyncStart
import org.microg.wearable.proto.SyncTableEntry
import org.openbridge.testserver.ProtocolConstants as C

/** Identity of the fake watch. */
data class LocalIdentity(
    val nodeId: String = C.DEFAULT_WATCH_NODE_ID,
    val name: String = C.DEFAULT_WATCH_NAME,
    val networkId: String = C.DEFAULT_WATCH_NETWORK_ID,
    val androidId: Long = C.DEFAULT_WATCH_ANDROID_ID,
)

/** Builders for every RootMessage the fake watch sends. Field values follow ProtocolConstants. */
object Messages {
    /** Our hello. Field set mirrors microG MessageHandler's Connect (GmsCore MessageHandler.java:55-62). */
    fun connect(id: LocalIdentity): RootMessage = RootMessage.Builder().connect(
        Connect.Builder()
            .id(id.nodeId)
            .name(id.name)
            .networkId(id.networkId)
            .peerAndroidId(id.androidId)
            .unknown4(C.CONNECT_UNKNOWN4)
            .peerVersion(C.CONNECT_PEER_VERSION)
            .peerMinimumVersion(C.CONNECT_PEER_MIN_VERSION)
            .build(),
    ).build()

    /** The three-entry sync table: "cloud"=1, own node, peer node (catalog §5.2). */
    fun syncTable(ownNodeId: String, ownSeqId: Long, peerNodeId: String, peerSeqId: Long): List<SyncTableEntry> = listOf(
        SyncTableEntry.Builder().key(C.SYNC_CLOUD_KEY).value(C.SYNC_CLOUD_VALUE).build(),
        SyncTableEntry.Builder().key(ownNodeId).value(ownSeqId).build(),
        SyncTableEntry.Builder().key(peerNodeId).value(peerSeqId).build(),
    )

    fun syncStart(table: List<SyncTableEntry>): RootMessage = RootMessage.Builder().syncStart(
        SyncStart.Builder()
            .receivedSeqId(C.SYNC_RECEIVED_SEQ_ID)
            .version(C.SYNC_PROTOCOL_VERSION)
            .syncTable(table)
            .build(),
    ).build()

    fun heartbeat(): RootMessage = RootMessage.Builder().heartbeat(Heartbeat()).build()

    fun rpc(
        requestId: Int,
        sourceNodeId: String,
        targetNodeId: String,
        path: String,
        data: ByteArray,
        packageName: String = C.FAKE_WATCH_PACKAGE,
        signatureDigest: String = C.FAKE_SIGNATURE_DIGEST,
    ): RootMessage = RootMessage.Builder().rpcRequest(
        Request.Builder()
            .requestId(requestId)
            .packageName(packageName)
            .signatureDigest(signatureDigest)
            .sourceNodeId(sourceNodeId)
            .targetNodeId(targetNodeId)
            .path(path)
            .rawData(ByteString.of(*data))
            .generation(C.RPC_GENERATION)
            .build(),
    ).build()

    fun channel(request: Request): RootMessage = RootMessage.Builder().channelRequest(request).build()

    /** A data item owned by the watch (used by reconnect-drop to move the watch's seqId). */
    fun setDataItem(ownNodeId: String, path: String, data: ByteArray, seqId: Long, nowMs: Long): RootMessage =
        RootMessage.Builder().setDataItem(
            SetDataItem.Builder()
                .packageName(C.FAKE_WATCH_PACKAGE)
                .signatureDigest(C.FAKE_SIGNATURE_DIGEST)
                .uri("wear://$ownNodeId$path")
                .data(ByteString.of(*data))
                .seqId(seqId)
                .deleted(false)
                .source(ownNodeId)
                .lastModified(nowMs)
                .build(),
        ).build()
}
