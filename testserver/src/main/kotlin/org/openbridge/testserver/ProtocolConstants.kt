package org.openbridge.testserver

/**
 * Every protocol constant the fake watch relies on, in one place.
 *
 * Status labels follow docs/protocol/message-catalog.md §0.1:
 *  - VERIFIED = read in a workspace source (cited);
 *  - INFERRED = reasoned from verified facts;
 *  - UNKNOWN  = no evidence; the value is a documented default and is listed in status/S1.3.md.
 *
 * Aliases: MH = repos/GmsCore/.../wearable/MessageHandler.java, WC = vendor/wearable/.../WearableConnection.java,
 * SWC = vendor/.../SocketWearableConnection.java, SS = repos/Wearable/wearable-tools/.../SocketServer.java,
 * CM = analysis/pr_..._ChannelManager.java.
 */
object ProtocolConstants {
    // ---------------------------------------------------------------- transport / framing

    /** TCP port. VERIFIED as microG's test port (SS: `serverListen(5601, …)`); the real link is RFCOMM. */
    const val DEFAULT_PORT = 5601

    /** Default bind address. Loopback only; use `adb reverse` or `--bind 0.0.0.0` to expose. */
    const val DEFAULT_BIND = "127.0.0.1"

    /** Max accepted frame payload. VERIFIED: SWC `MAX_PIECE_SIZE = 20 * 1024 * 1024`. Real-watch limit UNKNOWN. */
    const val MAX_FRAME_BYTES = 20 * 1024 * 1024

    /**
     * Max `MessagePiece.data` bytes per piece when this server writes. 0 = never split, which is what the
     * vendored writer does (WC.writeMessage: "TODO: cut in pieces", always thisPiece=1/totalPieces=1).
     * The watch's real piece size is UNKNOWN.
     */
    const val DEFAULT_MAX_PIECE_DATA_BYTES = 0

    // ---------------------------------------------------------------- hello / Connect

    /** Connect.unknown4. VERIFIED value sent by microG (MH:61, SS). Meaning UNKNOWN. */
    const val CONNECT_UNKNOWN4 = 3

    /** Connect.peerVersion. VERIFIED value sent by microG (MH:62, SS). What a stock watch sends is UNKNOWN. */
    const val CONNECT_PEER_VERSION = 1

    /** Connect.peerMinimumVersion. VERIFIED value in SS; microG phone leaves it unset. */
    const val CONNECT_PEER_MIN_VERSION = 0

    /** Display name of the fake watch in its Connect. Arbitrary. */
    const val DEFAULT_WATCH_NAME = "OpenBridge Fake Watch"

    /**
     * The fake watch's node ID. microG generates node IDs with `UUID.randomUUID().toString()`
     * (GmsCore ClockworkNodePreferences.java:44); the stock watch's format is UNKNOWN. Fixed default so
     * runs are reproducible; override with --node-id.
     */
    const val DEFAULT_WATCH_NODE_ID = "6f70656e-6272-6964-6765-776174636830"

    /** Connect.networkId sent by the fake watch. microG sends the config's node id; stock value UNKNOWN. */
    const val DEFAULT_WATCH_NETWORK_ID = "openbridge-testserver"

    /** Connect.peerAndroidId sent by the fake watch. microG sends the Google check-in id; stock value UNKNOWN. */
    const val DEFAULT_WATCH_ANDROID_ID = 0L

    // ---------------------------------------------------------------- sync start

    /** SyncStart.version. VERIFIED (MH:76, catalog §5.2 DIFF:2235): "protocol version 2". */
    const val SYNC_PROTOCOL_VERSION = 2

    /** SyncStart.receivedSeqId. VERIFIED microG value (MH:75). Meaning UNKNOWN. */
    const val SYNC_RECEIVED_SEQ_ID = -1L

    /** First sync-table entry. VERIFIED key/value (MH:78, DIFF:2237); meaning of "cloud"=1 UNKNOWN. */
    const val SYNC_CLOUD_KEY = "cloud"
    const val SYNC_CLOUD_VALUE = 1L

    /**
     * The fake watch's own seqId at start-up (it has no data items yet). UNKNOWN what a fresh stock watch
     * advertises; 0 means "nothing published". Persisted in memory across reconnects within one server run.
     */
    const val WATCH_INITIAL_SEQ_ID = 0L

    /** The seqId advertised for a peer we have received no data items from. UNKNOWN; 0 = "nothing received". */
    const val PEER_UNKNOWN_SEQ_ID = 0L

    /** How long the peer has to finish the handshake (send Connect and SyncStart). UNKNOWN; test default. */
    const val HANDSHAKE_TIMEOUT_MS = 10_000L

    // ---------------------------------------------------------------- heartbeats

    /**
     * Interval between unsolicited heartbeats once established. UNKNOWN (catalog §6: "Heartbeat interval or
     * timeout … UNKNOWN"). 30 s is a test default; 0 disables periodic heartbeats.
     */
    const val HEARTBEAT_INTERVAL_MS = 30_000L

    /** Send an empty Heartbeat after each inbound rpcRequest. VERIFIED for the microG phone side (MH:159). */
    const val HEARTBEAT_AFTER_RPC = true

    /** Close the session if the peer sends nothing for this long. UNKNOWN; 0 = disabled (the default). */
    const val PEER_SILENCE_TIMEOUT_MS = 0L

    // ---------------------------------------------------------------- channels

    /** ChannelControlRequest.type values. VERIFIED (CM:53-54). */
    const val CHANNEL_TYPE_OPEN = 1
    const val CHANNEL_TYPE_CLOSE = 2

    /** Chunk size for channel data. VERIFIED as the PR's CHUNK_SIZE (CM:62). Watch value UNKNOWN. */
    const val CHANNEL_CHUNK_BYTES = 8192

    /** requestId of the empty final ChannelDataRequest. VERIFIED PR convention (CM final message: -1L). */
    const val CHANNEL_FINAL_REQUEST_ID = -1L

    /**
     * closeErrorCode used for a normal close and for CLOSE frames sent at shutdown. The public Wear API
     * calls 0 CLOSE_REASON_NORMAL; whether the wire uses the same numbering is UNKNOWN.
     */
    const val CHANNEL_CLOSE_NORMAL = 0
    const val CHANNEL_CLOSE_ON_SHUTDOWN = 0

    /**
     * First channel ID the fake watch allocates for channels it opens. The PR starts both sides at 1 and only
     * avoids collisions by bumping its counter (catalog §9.3); the real rule is UNKNOWN. A distinct range makes
     * collisions visible in logs instead of silent.
     */
    const val WATCH_CHANNEL_ID_BASE = 1_000_001L

    /**
     * Meaning of ChannelDataHeader/ChannelControlRequest.fromChannelOperator. INFERRED (catalog §9.3): "the
     * sender of this frame is the side that opened the channel". The PR always sends true, so inbound lookups
     * fall back to matching by channelId alone when the flag points at a channel that does not exist.
     */
    const val FROM_OPERATOR_MEANS_SENDER_OPENED = true

    /** How long the channels scenario waits for all acks after the final marker. Test default. */
    const val CHANNEL_ACK_TIMEOUT_MS = 10_000L

    /** Max unacknowledged data chunks in flight. UNKNOWN whether the watch does flow control; 0 = unlimited. */
    const val CHANNEL_SEND_WINDOW = 0

    // ---------------------------------------------------------------- RPC identity used by the fake watch

    /**
     * Package name stamped on RPCs the fake watch sends. The PR sends L4 payloads with GmsCore's own package
     * (catalog §10.0, CB:274, MB:249) and the phone intercepts by path only (DIFF:2596-2605).
     */
    const val FAKE_WATCH_PACKAGE = "com.google.android.gms"

    /** Placeholder signature digest for test RPCs/channels. Real digest encoding UNKNOWN (catalog §9.4). */
    const val FAKE_SIGNATURE_DIGEST = "openbridge-testserver-not-a-real-digest"

    /** RPC generation stamped on outbound requests (microG uses an RpcHelper counter; value semantics UNKNOWN). */
    const val RPC_GENERATION = 1

    // ---------------------------------------------------------------- scenario timing (test defaults, not protocol)

    /** Liveness probe: wait this long for the Heartbeat the phone sends after an RPC (VERIFIED microG MH:159). */
    const val PROBE_TIMEOUT_MS = 3_000L

    /** How long reconnect-drop / malformed wait for the phone to come back after a drop. */
    const val RECONNECT_TIMEOUT_MS = 30_000L

    /** reconnect-drop: how long the first session runs before the TCP drop. */
    const val DROP_AFTER_MS = 1_000L

    /** Gap between fixture/replay frames so the phone side's logs stay readable. */
    const val FIXTURE_GAP_MS = 100L

    /** Path the fake watch uses for liveness probes and its own RPCs. Ours, not a Wear OS path. */
    const val PROBE_PATH = "/openbridge/testserver/probe"

    /** Path of channels opened by the channels scenario. Ours, not a Wear OS path. */
    const val CHANNEL_PATH = "/openbridge/testserver/channel"

    /** Default total size streamed by the channels scenario: 8 chunks of 8 KiB. */
    const val DEFAULT_CHANNEL_TOTAL_BYTES = 8 * CHANNEL_CHUNK_BYTES

    /** Fixed payload the echo scenario sends back. */
    const val ECHO_PAYLOAD = "openbridge-echo"

    /** URI path of the marker data item published by reconnect-drop to move the watch's seqId. */
    const val MARKER_DATA_ITEM_PATH = "/openbridge/testserver/reconnect-marker"

    /** Console hex is cut to this many bytes per frame (dump files always hold the full hex). */
    const val DEFAULT_CONSOLE_HEX_CAP = 64
}
