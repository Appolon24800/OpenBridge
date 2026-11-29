# OpenBridge fake watch (S1.3)

A JVM test server that acts as the **watch** in the Wear OS companion data-layer protocol. With it, the phone app and
its bridges can be developed and tested end to end without a Galaxy Watch. It speaks TCP. The phone app bridges
RFCOMM to sockets, and the vendored library is socket based, so TCP is the test surface. Point the phone's
`server`/TCP connection config at this port. On a device, run `adb reverse tcp:5601 tcp:5601`, or use `--bind 0.0.0.0`.

Codec: the **vendored microg/Wearable `wearable` module** (`vendor/`, unchanged, Apache-2.0; see
`vendor/PROVENANCE.md`) builds as the Gradle subproject `:wearable`. The server writes through
`WearableConnection.writeMessage` and reads through `WearableConnection.readMessage`, which handles piece
reassembly and digest checks. `core/transport` was empty when this was built, so the server does not depend on it.

## Build

Requirements: a JDK that runs Gradle 9.7 (17+). The build uses Java toolchain 17, which Gradle finds locally or in
`~/.gradle/jdks`. Dependencies come from Maven Central only.

```sh
cd testserver
./gradlew build          # compiles vendor + server, runs the 34 JUnit tests, builds distributions
./gradlew installDist    # -> build/install/testserver/bin/testserver
```

## Run

```sh
build/install/testserver/bin/testserver --scenario hello            # or: ./gradlew run --args="--scenario hello"
build/install/testserver/bin/testserver --scenario channels --port 5601 --connect-timeout-ms 60000
build/install/testserver/bin/testserver --replay ../captures/2026-12-01_media
build/install/testserver/bin/testserver --list | --help
```

Exit codes: `0` scenario passed, `1` failed, `2` nothing to replay, `64` usage error. hello and echo serve until
Ctrl-C/SIGTERM or `--duration-ms`. All other scenarios stop after printing their result, unless you pass
`--keep-running`. On shutdown, the server sends a `ChannelControlRequest{type=CLOSE}` for every open channel and
then closes the link.

## What the watch does on every connection

| Step | Behaviour | Source |
|---|---|---|
| hello | sends `Connect{id, name, networkId, peerAndroidId, unknown4=3, peerVersion=1, peerMinimumVersion=0}` as soon as TCP is up | GmsCore `MessageHandler.java:55-62` |
| sync start | on the phone's `Connect`, sends `SyncStart{receivedSeqId=-1, version=2, syncTable=[cloud=1, <watch>=seq, <phone>=seq]}` | catalog §5.2 |
| established | after the phone's `Connect` **and** `SyncStart` (either order). Use `--no-require-peer-sync` to skip waiting for the SyncStart. Timeout: `--handshake-timeout-ms` | handshake-sequence §2 |
| heartbeats | an empty `Heartbeat` after every inbound RPC (microG behaviour), plus one every `--heartbeat-ms` (default 30 s, 0 = off) | MH:158-160; interval UNKNOWN |
| RPC routing | RPCs addressed to another node are dropped, as microG does | catalog §6 |
| channels | acks every inbound `ChannelDataRequest` immediately and in arrival order, with the same `requestId` and `finalMessage`. Checks that inbound requestIds run 0,1,2… with the final marker `-1`. Checks that acks for our own streams arrive in order | catalog §9 |
| data items | records `SetDataItem.seqId` per source node, so the sync table replayed after a reconnect is correct | — |
| optional knobs (UNKNOWN real values, off by default) | `--peer-silence-ms` closes a link that has sent nothing for N ms. `--max-piece-bytes` splits outbound messages into MessagePieces. `--send-window` caps unacked channel data frames in flight | ProtocolConstants |
| assets / FilePiece | accepted and logged; asset transfer is not simulated | — |
| one link | a second concurrent connection is refused, as on RFCOMM. Reconnects are accepted once the old session ends | handshake-sequence §4.1 |

## Scenarios

| `--scenario` | What it does | Pass criterion |
|---|---|---|
| `hello` | handshake, then idle (heartbeats, acks, reconnects still served) | a phone completes the handshake |
| `echo` | replies to every RPC on the **same path** with the fixed payload `openbridge-echo` (`--echo-payload HEX`), using the caller's package/signature | serves until stopped |
| `media-fixture` | sends RPCs on `/wearable/media` (playing, paused, unicode, session-destroyed) and `/wearable/media/command` (0x01–0x06, unknown 0x7f, empty, trailing bytes) | link still open; each send reports whether the phone answered with a heartbeat |
| `notify-fixture` | sends RPCs on `/wearable/notification`: posted (catalog example), update, empty, unicode with 3 actions, removed, removed for a never-posted uid | as above |
| `channels` | OPENs channel 1000001 on `/openbridge/testserver/channel`, streams 64 KiB as 8 KiB `ChannelDataRequest`s (requestId 0..7), sends the final marker `{requestId=-1, finalMessage=true}`, waits for acks, CLOSEs. Tune with `--channel-bytes` / `--chunk-bytes` | every frame acked, in order (`--no-require-acks` relaxes this) |
| `malformed` | 11 cases; after each one, an RPC liveness probe (expects the Heartbeat reply). Pick cases with `--case a,b` | every case ran; no stream-preserving case left the phone UNRESPONSIVE |
| `reconnect-drop` | publishes a marker `SetDataItem` (watch seqId +1), RSTs the TCP link, then waits for the phone to come back (`--reconnect-timeout-ms`). Repeats `--drops N` times | same phone node id comes back; replayed sync table carries the new watch seqId |
| `--replay DIR` | after a live handshake, re-sends the `TX` frames (`--replay-direction RX` for phone-side recordings) from every `*.frames.csv` under DIR. Recorded Connect/SyncStart frames are skipped | all frames sent, link still open. A missing or empty DIR prints a message and exits 2 |

Malformed cases, run in this order:

| case | stream stays in sync? | bytes |
|---|---|---|
| `unknown-field` | yes | valid `RootMessage{heartbeat}` + unknown field 30 (must be ignored) |
| `truncated-root` | yes | valid MessagePiece; its RootMessage is cut in half |
| `garbage-root` | yes | valid MessagePiece; data = 16×`ff` |
| `truncated-piece` | yes | correct length prefix around a MessagePiece cut 10 bytes short |
| `zero-length` | yes | length prefix `0` |
| `piece-out-of-order` | yes | piece 2/3 of queue 7, without piece 1 |
| `bad-digest-multipiece` | yes | 2 pieces whose merged digest does not match |
| `understated-length` | no | prefix 3 bytes shorter than the piece |
| `negative-length` | no | prefix `ffffffff` |
| `oversized-length` | no | prefix `7ffffff0` (> 20 MiB cap) |
| `truncated-frame-eof` | no | prefix 64 + 10 bytes, then our side half-closes |

Outcomes: `SURVIVED` (probe answered), `DISCONNECTED` (the phone dropped the link; acceptable for any case),
`UNRESPONSIVE` (link open, no answer; the server then drops it), `SKIPPED` (the phone did not reconnect in time).

### L4 payloads are OUR loopback format

The `/wearable/*` payloads use the `DataOutputStream` encodings invented by microG PR #3473
(`docs/protocol/message-catalog.md` §10). They are a **test fixture for our own loopback, not the stock watch format**,
and `l4/LoopbackFormats.kt` marks them that way. Inbound RPCs on those paths are decoded in the frame log with the
same codec.

## Logging

Each frame gets two console lines: the first holds timestamp, `[s<session> #<seq>]`, direction, length and
hex (capped by `--hex-cap`, 0 = all); the second is the decode, using field names from the vendored proto classes:

```
2026-11-19T20:46:10.700Z [s1 #0004] RX len=118 hex=0a53425108ffff…
    MessagePiece{piece=1/1, digest=9Wyh…, data=83B} > RootMessage{syncStart=SyncStart{receivedSeqId=-1, syncTable=[SyncTableEntry{key="cloud", value=1}, …], version=2}}
```

Each session also writes a dump file, `<dump-dir>/<yyyyMMdd-HHmmss>_<scenario>_sNN.frames.csv` (default `./sessions/`,
gitignored; `--no-dump` disables it). It has a `seq,dir,len,hex` header and one line per frame. For `TX`/`RX`, the hex
is the frame payload after the 4-byte length. `TX_RAW`/`RX_RAW` lines hold unframed bytes (malformed cases, rejected
prefixes), prefix included. `--replay` reads this same format.

The vendored library prints `Waiting for new message...` for every frame. The CLI filters those lines out
(`--vendor-chatter` keeps them).

## Wire format note

The vendored library frames each message as `[u32 BE len][MessagePiece{data=RootMessage, digest=SHA-1 base64url, thisPiece, totalPieces, queueId}]`.
The catalog (§3.1 F9) inferred a bare RootMessage. The server follows the library, because the phone app is ported
from it. What a stock watch sends is open until captures exist.

## Layout

```
src/main/kotlin/org/openbridge/testserver/
  Main.kt, Config.kt, ProtocolConstants.kt   CLI, options, every protocol constant (VERIFIED/INFERRED/UNKNOWN)
  wire/      FrameConnection (vendored WearableConnection subclass), FrameCodec, ProtoDescriber, Hex
  session/   HandshakeStateMachine (pure), ChannelTable (pure), WatchSession, NodeState, Messages
  server/    FakeWatchServer (accept loop, one link at a time)
  scenario/  hello, echo, media/notify fixtures, channels, malformed, reconnect-drop, replay
  l4/        LoopbackFormats + fixtures (OUR test format)
  log/       FrameLog (console + CSV dump), ChatterFilter
src/test/kotlin/   FramingRoundTripTest, HandshakeStateMachineTest, ChannelAckOrderingTest,
                   LoopbackFormatsTest, EndToEndTest (vs. a microG-style phone built from the vendored classes)
vendor/            microg/Wearable `wearable` module, unchanged
```
