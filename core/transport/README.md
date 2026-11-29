# core/transport — Wear OS data-layer transport (JVM)

A pure-JVM Kotlin library that speaks the Wear OS companion data-layer protocol over any byte link (RFCOMM
`BluetoothSocket`, TCP `Socket`, streams). It runs in **phone role or watch role** from the same code. It is a
port of the transport in [microg/Wearable](https://github.com/microg/Wearable) @ `137a0991`, with the behaviour of
microG GmsCore `MessageHandler`/`WearableImpl` @ `f686900c` and the PR #3473 channel code (used as reference only).

Package: `org.openbridge.transport`. Generated protos: `org.openbridge.transport.proto`.

## Building

The build host has little memory. Use exactly this, and run only one Gradle at a time:

```sh
cd core/transport
./gradlew --no-daemon -Dkotlin.compiler.execution.strategy=in-process build
```

- Requires JDK 17+ to run Gradle (tested with JDK 25). The bytecode targets Java 17 (`-Xjdk-release=17`), so
  no JDK toolchain has to be provisioned.
- `gradle.properties` caps the build JVM (`-Xmx768m -XX:MaxMetaspaceSize=384m`) and turns off parallel builds,
  caching and Kotlin incremental compilation. The test JVM is capped at 256 MB.
- Dependencies come from Maven Central only: Wire 6.4.7 (plugin + runtime), Kotlin 2.4.21, JUnit 5.14.
- Result (2026-11-20): `BUILD SUCCESSFUL`, 34 tests passed, no compiler warnings, empty Gradle problems report.

### Proto codegen

`src/main/proto/wearable.proto` is an unmodified copy of upstream's schema (SPDX header kept). At build time,
`prepareProtoSources` copies it to `build/wire-src/` and rewrites `java_package` to
`org.openbridge.transport.proto`. This stops the generated classes from clashing with the Wire-1 classes of
`org.microg:wearable`. Then Wire generates Kotlin classes for all 21 messages. Wire renames three fields
that collide with Kotlin names: `data` → `data_` (`MessagePiece`, `SetAsset`, `SetDataItem`),
`header` → `header_` (`ChannelDataRequest`, `ChannelDataAckRequest`) and `value` → `value_` (`SyncTableEntry`,
`AssetEntry`). The wire names and tags do not change.

## Wire format (L1)

Each frame is `[u32 big-endian length][MessagePiece bytes]`. A `MessagePiece` carries the encoded `RootMessage` in
`data`, plus `digest` (url-safe Base64 SHA-1 without padding), `thisPiece`, `totalPieces` and `queueId`.
A single-piece message is sent exactly as upstream sends it: `thisPiece=1, totalPieces=1`, digest set, no
`queueId`. Note: `docs/protocol/message-catalog.md` describes the frame body as a bare `RootMessage`. The upstream
code, which is authoritative, wraps it in a `MessagePiece`.

## API

```kotlin
val config = TransportConfig(
    role = ConnectionRole.PHONE,                       // or WATCH
    localConnect = TransportConfig.microgConnect(nodeId = "abcd1234", name = "Pixel"),
    seqIds = SeqIdProvider { nodeId -> store.currentSeqId(nodeId) },
)
val registry = ConnectionRegistry()
val conn: TransportConnection = WearableConnection.overSocket(socket, config, registry.tracking(myListener))
// or WearableConnection(StreamFrameLink(input, output, closeable), config, listener) for any stream pair
conn.start()

conn.sendRpc("/path", bytes, packageName = "com.example", signatureDigest = sig)   // -> SentRpc
conn.sendDataItem(SetDataItem(...)); conn.sendAsset(bytes, appKeys); conn.sendAckAsset(d); conn.sendFetchAsset(f)
val ch = conn.openChannel("/tether", "com.example", sig)
ch.send(chunk); ch.finishOutput(); ch.awaitAllAcked(5, SECONDS); ch.close(errorCode = 0)
conn.close()
```

| Type | Role |
|---|---|
| `TransportConnection` | Public session API. All `send*` calls are thread-safe and non-blocking, and return a `CompletableFuture` that completes when the bytes are written. |
| `WearableConnection` | The implementation. It runs one reader thread (decode and dispatch, in wire order) and one writer thread (the only code that writes to the link). |
| `ConnectionRole` | `PHONE` sends `Connect` on start. `WATCH` waits for the peer's `Connect`, then replies with `Connect` + `SyncStart`. Override with `TransportConfig.sendConnectOnStart`. |
| `TransportConfig` | Handshake values, timers, size limits, piece/window sizes and logger. Values the docs mark UNKNOWN default to off. |
| `TransportListener` | Callbacks with no-op defaults: `onMessage` (raw tap), `onHandshakeComplete`, `onSyncStart`, `onRpcRequest`/`onUnroutableRpc`, `onHeartbeat`, `onDataItem`, `onSetAsset`/`onAckAsset`/`onFetchAsset`/`onFilePiece`/`onAssetReceived`, `onChannelOpened`/`Data`/`Ack`/`Closed`, `onUnknownMessage`, `onProtocolError`, `onDisconnected` (called exactly once). |
| `WearableChannel` | One channel, identified by (`channelId`, `isOperator`). It tracks un-acked data requests and has an optional send window. |
| `FrameLink` / `StreamFrameLink` | The framing layer (`StreamFrameLink.forSocket(socket)` replaces `SocketWearableConnection`). |
| `ConnectionRegistry` | A thread-safe map from node id to connection. `tracking(listener)` registers a connection on handshake and unregisters it on disconnect. |
| `TcpConnectionServer` / `TcpConnector` | A TCP shim for tests and `testserver/`. |
| `Digests` | Upstream `base64encode` / `calculateDigest`. |

### Session behaviour

1. **Hello:** each side sends `Connect` once. The template is `microgConnect`: `peerVersion=1`, `unknown4=3`,
   `peerAndroidId`, `networkId`. These are microG's 2015-era values.
2. **Sync:** when the peer's `Connect` arrives, we queue `SyncStart{receivedSeqId=-1, version=2, syncTable=["cloud"=1, <local>=seq, <peer>=seq]}`
   and the state becomes `ESTABLISHED`. The peer's `SyncStart` is passed up and kept in `remoteSyncStart`.
3. **RPC:** an inbound RPC is delivered if `targetNodeId` is empty or ours; otherwise it goes to
   `onUnroutableRpc`. Either way we reply with an empty `Heartbeat`, as microG does. Outbound RPCs carry
   `requestId`, `generation`, `sourceNodeId` and `targetNodeId`, as in microG `sendMessage`.
4. **Assets:** `sendAsset` sends a `SetAsset` announcement (`hasAsset=true`), then `FilePiece`s of 12215 bytes. The
   `fileName` is the digest of the encoded announcement, and the final piece carries the asset digest. Inbound
   pieces are reassembled (with a size cap) and the digest is checked. If it matches we send `AckAsset` and call
   `onAssetReceived`.
5. **Channels:** OPEN (type 1) and CLOSE (type 2) control requests. Data requests carry an incrementing
   per-channel `requestId`, and `finalMessage` ends one direction. **Every inbound data request is acknowledged**
   with `ChannelDataAckRequest{header{channelId, fromChannelOperator=<our flag>, requestId=<echoed>}, finalMessage=<echoed>}`
   after the listener has consumed the data.
6. **Heartbeat / liveness:** `heartbeatIntervalMillis` sends a `Heartbeat` after that much outbound idle time, and
   `peerTimeoutMillis` closes the link if nothing arrives in that time. Both are off by default (the interval
   is UNKNOWN).

### Error policy

Malformed input never stops the reader loop. It is reported through `onProtocolError(ProtocolError(kind, ...))` and
dropped. Kinds: `OVERSIZED_FRAME` (the frame was skipped, so the stream stays in sync), `MALFORMED_PIECE`,
`INCOMPLETE_MESSAGE`, `MESSAGE_TOO_LARGE`, `DIGEST_MISMATCH`, `MALFORMED_MESSAGE`, `CHANNEL`, `ASSET` and
`LISTENER_FAILURE`. Only a broken link closes the connection: EOF or an I/O error, a length prefix above
`maxSkippableFrameSize` (default 256 MiB, which means the stream is desynchronised, so we raise
`FramingException`), or a peer timeout.

## Deviations from upstream (and why)

| # | Deviation | Rationale |
|---|---|---|
| 1 | **Single writer thread with a queue.** Upstream wrote `writeInt` and `write` from any thread with no lock. | Bug fix: concurrent writers interleaved frames and corrupted the stream. A queue (rather than a lock) also means the reader thread never blocks on a full socket. |
| 2 | **`ConnectionRegistry`** on `ConcurrentHashMap` with `remove(key, value)`. It never returns closed connections. | Bug fix: `WearableImpl.activeConnections` was a plain `HashMap` used from many threads, and its `get()` calls had no null checks. |
| 3 | **Channel data is acknowledged.** We send `ChannelDataAckRequest` for every inbound data request, and track acks for outbound ones (with an optional window). | Bug fix: the PR never acked, so a peer that waits for acks would stall. |
| 4 | **Channels are keyed by (`channelId`, opener).** Outbound requests set `fromChannelOperator` truthfully, and inbound requests are routed by it. Lookup falls back to the other direction for peers that always send `true`. New local ids skip ids the peer has in use. | Bug fix: the PR shared one id map for both directions and always sent `true`, so ids collided. |
| 5 | Malformed frames and pieces, digest mismatches and listener exceptions are reported and skipped. | Upstream threw `IOException`, which ended the whole session. One bad frame should not drop the link. |
| 6 | Frames above `maxFrameSize` (20 MiB) are read and discarded instead of failing. | This keeps the stream in sync. Only an implausible prefix (above 256 MiB) is fatal. |
| 7 | Outbound splitting into `MessagePiece`s is implemented (`maxOutboundPieceSize`), but off by default. | Upstream had `// TODO: cut in pieces`. The watch's piece limit is unknown, so the default matches upstream (no splitting). |
| 8 | A single piece with no `totalPieces` is accepted as a whole message. Single-piece digests are not verified (multi-piece digests are). | Upstream would NPE on the missing field. It also never verified single-piece digests, and checking them could drop valid watch traffic if the watch computes digests differently. |
| 9 | `StreamFrameLink` works over any input/output stream plus a `Closeable`, not only `java.net.Socket`. | It wraps RFCOMM streams directly, without the PR's fake-`Socket` hack. |
| 10 | `ServerMessageListener`'s hello logic moved into `WearableConnection`. When to send is decided by `ConnectionRole`. | One place for handshake order, so the same code can run as phone or watch, and tests can drive both. |
| 11 | `MessageListener`'s abstract class became the `TransportListener` interface with no-op defaults. Dispatch keeps upstream's field order. | Idiomatic Kotlin, and callers implement only what they need. `hasAsset` is passed with `onSetAsset`. |
| 12 | The TCP server serves many peers at once, tracks them, and closes them on `close()`. Bind address and port are parameters. | Upstream ran one session at a time on the accept thread and hard-coded 127.0.0.1. |
| 13 | Assets are reassembled in memory (default cap 64 MiB), not in temp files. | Storage belongs to `core/datalayer`. Set `assembleAssets=false` and use `onFilePiece` to stream to disk. |
| 14 | A channel's final data request uses the next `requestId`, not `-1`. | This way the final request can be acked like any other. `-1` was a PR choice with no evidence behind it. |
| 15 | Logging goes through `TransportLogger` (no-op by default) instead of `System.out`. | Library hygiene. |

## Not yet verified against a watch

These are configurable or documented, not guessed: the heartbeat interval and timeout, the meaning of
`Connect.unknown4` and the right `peerVersion`, the channel control type values (1/2), the `ChannelRequest.version`/`origin`
fields (left unset), the `Request` envelope fields for channel requests (we send source/target node and path,
like the PR), the watch's maximum piece size, and whether the watch sends its own `SyncStart`.

## Tests (`src/test/kotlin`, JUnit 5)

- `FramingTest` covers: the u32 BE prefix; multi-frame PDUs; frames and length prefixes split across PDUs
  (byte-by-byte, fixed and random splits); multi-piece reassembly across PDUs; interleaved queues;
  out-of-order, tampered (digest), restarted and oversized messages; oversize skip; fatal hard limit; and
  upstream digest equivalence.
- `HandshakeTest` covers: phone↔watch walk over loopback sockets; phone role against a raw watch (speaks first,
  then waits for the watch's `Connect`); watch role against a raw phone (stays silent until the phone's
  `Connect`); handshake knobs; and close semantics.
- `ChannelTest` covers: open → data → acks → final → close ordering on both sides, with wire-level flags checked;
  the same id used in both directions; send-window blocking; channels closing on link loss; and unknown-channel
  errors that are not fatal.
- `MalformedInputTest` covers: oversized prefix, truncated `MessagePiece`, zero-length frame, truncated
  `RootMessage`, orphan piece and noise. The reader keeps going and the session completes. A hard-limit prefix
  closes the link cleanly. A throwing listener, unknown messages, and EOF mid-frame are also covered.
- `MessagingTest` covers: RPC fields and the heartbeat reply; unroutable RPC; data items; asset transfer with ack;
  a corrupt asset; split messages over a socket; 8 concurrent writer threads (stream intact, per-sender order
  kept); idle heartbeat; peer timeout; TCP server with connector and registry.

## License

Apache-2.0 (`LICENSES/Apache-2.0.txt`). Ported files keep the microG copyright lines and carry
"Modified by OpenBridge contributors, 2026". Origins: microg/Wearable @ `137a09912aaa6d6fbbe6689ecf588059b89ae7a2`
(transport and schema), microG GmsCore @ `f686900c` (`MessageHandler`/`WearableImpl` behaviour), and microG PR
#3473 (channel semantics, reference only; no code copied).
