# Wear OS companion data layer — message catalog (S0.1)

Status: **v1, built only from the sources in the workspace. No captures yet.** Date: 2026-11-19.
Update 2026-11-28: the rows marked "VERIFIED on the wire" were read from the stock S21 capture of
2026-11-27 with `tools/datalayer_trace.py` (sections 5.3, 5.4, 7). The Samsung records carried in `SetDataItem`
are in [`docs/samsung/companion-identity.md`](../samsung/companion-identity.md).
Companion doc: [`handshake-sequence.md`](handshake-sequence.md). Open questions: [`../../status/S0.1.md`](../../status/S0.1.md).

---

## 0. How to read this document

### 0.1 Confidence labels

| Label | Meaning |
|---|---|
| **VERIFIED** | Read directly in a source file in this workspace (cited `alias:line`). It is verified as *what that source does*. It is **not** verified against a real watch: none of these sources has been tested on Watch6 hardware (see feasibility report `galaxy-watch6-grapheneos-feasibility.md:14,88`). |
| **INFERRED** | Reasoned from verified facts, Android API semantics, or how the code is put together. Must be confirmed by capture or by the upstream source (S0.4). |
| **UNKNOWN** | Not in any input. Do not implement against it without a capture. |
| **RECALL** | My recollection of upstream microG code that is **not in this workspace**. It is a hint for S0.4 to check, not evidence. Field numbers are never given. |

### 0.2 Evidence aliases

Paths are relative to the workspace root `/home/appolon/.t3/scratch/2026-11-19-hello-do-you-think-with-7282a2b1/`.

| Alias | File | Note |
|---|---|---|
| `BCT` | `analysis/pr_play-services-wearable_core_src_main_java_org_microg_gms_wearable_BluetoothConnectionThread.java` | New file in PR; extracted line N = upstream source line N−1 (line 1 is a `++ b/…` header) |
| `CB` | `analysis/pr_play-services-wearable_core_src_main_java_org_microg_gms_wearable_CallBridge.java` | same offset |
| `MB` | `analysis/pr_play-services-wearable_core_src_main_java_org_microg_gms_wearable_MediaBridge.java` | same offset |
| `NB` | `analysis/pr_play-services-wearable_core_src_main_java_org_microg_gms_wearable_NotificationBridge.java` | same offset |
| `CM` | `analysis/pr_play-services-wearable_core_src_main_java_org_microg_gms_wearable_ChannelManager.java` | same offset |
| `DIFF` | `analysis/pr3473.diff` | Full unified diff. Used for **modified** files (MessageHandler, WearableImpl, WearableServiceImpl, NodeDatabaseHelper) and for `WearableNotificationService.kt`, because the extracted `pr_*` fragments of modified files have lost their context lines |
| `BTC` | `repos/wearos-research/docs/btcomm.md` | Field research (Pixel Watch 1) |
| `DIS` | `repos/wearos-research/tools/wear_dissector.lua` | Wireshark dissector |
| `LOG` | `repos/wearos-research/docs/logging.md` | Watch log tags |
| `BUU` | `analysis/jadx-watchmanager/sources/com/samsung/android/app/twatchmanager/connectionmanager/util/BluetoothUuidUtil.java` | Samsung Galaxy Wearable (decompiled) |
| `SMM` | `analysis/jadx-watchmanager/sources/com/samsung/android/app/twatchmanager/connectionmanager/manager/SetupModeManager.java` | Samsung Galaxy Wearable (decompiled) |

> Note: the short-named `analysis/pr_BluetoothConnectionThread.java`, `pr_ChannelManager.java`, `pr_MediaBridge.java`, `pr_MessageHandler.java`, `pr_NotificationBridge.java` and `pr_README.md` are **empty (0 bytes)**. All citations use the long-named files above.

### 0.3 Three caveats to read first

1. **Two separate layers. Only the lower one is the real Wear OS protocol.**
   - **L1–L3: transport and data layer.** RFCOMM, length-prefixed protobuf `RootMessage`, Connect/sync, RPC messages, channels. This is the interoperable Wear OS protocol. The PR sends it through microG's existing `SocketWearableConnection` and `org.microg.wearable.proto` classes (`BCT:26-32`; `CM:26-31`; `DIFF:2416-2417`).
   - **L4: application payloads on `/wearable/*` paths.** These were **created by the PR author**. They are plain `java.io.DataOutputStream` encodings (`CB:35-45`, `MB:43-57`, `DIFF:428-493`), sent with GmsCore's own package name as the sender (`CB:274`, `MB:249`, `DIFF:400`). **Nothing in the workspace shows that a stock Wear OS / Samsung watch listens on these paths or parses these bytes** (UNKNOWN; *INFERRED unlikely*: the PR was never tested on hardware, feasibility report `:14,88`). `CallBridgeTest` claims "compatibility with the official GmsCore implementation" (`DIFF:3019-3021`), but its tests only round-trip the PR's own encoder, so they do not support that claim.
   - **Result:** for OpenBridge, the L4 formats are a **starting design and a test fixture for our own fake watch (S1.3)**, not a spec of what the stock watch expects. The real notification, media and call formats must come from captures (H1).
2. **RFCOMM UUID conflict.** The PR uses `a3c87500-8ed3-4bdf-8a39-a01bebede295` (`BCT:57-58`). Samsung's app and the teccheck captures identify `5e8945b0-9525-11e3-a5e2-0800200c9a66` as the data-layer UUID, served by the watch (`BUU:32`, `SMM:30`, `BTC:11-12`). See §2.
3. **The protobuf schema is not in the workspace.** The PR imports generated classes from `org.microg.wearable.proto` (`CM:26-31`, `DIFF:2416-2417`) but the `.proto`/Wire sources are not included. **Every protobuf field number in this document is UNKNOWN** and appears as `= ?`. S0.4 must fetch upstream `org.microg.wearable` protos and fill them in.

---

## 1. Layer model

```
 L4  App payloads        /wearable/notification  /wearable/media  /wearable/phone   (PR-defined, §9)
                         /wearable/media/command  /wearable/phone/command
 L3  Data-layer ops      RPC message (Request) · DataItem (SetDataItem) · Asset (SetAsset/FilePiece)
                         · Channel (ChannelRequest: control / data / data-ack) · Heartbeat
 L2  Session             RootMessage{connect | <sync-start reply> | rpcRequest | channelRequest | ...}
                         Connect handshake, SyncTableEntry{nodeId → seqId}
 L1  Framing             [u32 big-endian length][protobuf RootMessage bytes]   (§3)
 L0  Transport           Bluetooth Classic RFCOMM over a bonded link            (§2)
```

---

## 2. L0 — Transport

| Fact | Status | Evidence |
|---|---|---|
| Transport is Bluetooth Classic RFCOMM | VERIFIED | `BCT:149-150` (`listenUsingRfcommWithServiceRecord`), `BCT:219` (`createRfcommSocketToServiceRecord`); `BTC:5-14` |
| PR UUID `a3c87500-8ed3-4bdf-8a39-a01bebede295`, SDP name `"WearOS"` | VERIFIED (as PR's choice) | `BCT:57-61`; test asserts it `DIFF:2973-2977`; README `analysis/pr_play-services-wearable_README.md` "standard Wear OS Bluetooth RFCOMM UUID" |
| Data-layer UUID `5e8945b0-9525-11e3-a5e2-0800200c9a66` ("WearableBt"), **wearable is server**, primary channel, protobuf | VERIFIED (field research) | `BTC:9-14` |
| Samsung names `5e8945b0…` `DATA_LAYER` and looks for it in the **watch's** SDP UUID list (`device.getUuids()`) | VERIFIED | `BUU:32`, `BUU:184-193`; `SMM:30`, `SMM:58-60` |
| If the watch advertises `DATA_LAYER`, Samsung treats it as **not in setup mode** (`isSetupModeUUIDStatus` returns false) | VERIFIED | `SMM:58-60` |
| `DATA_LAYER` present and `SAK_SECURE` absent ⇒ Samsung "auto connection mode" | VERIFIED | `BUU:184-193` |
| ⇒ The watch publishes the `5e8945b0…` RFCOMM server record only once it is set up | INFERRED | from `SMM:58-60` + `BTC:12` |
| PR supports phone-as-server (`bluetooth-server`) **and** phone-as-client (`bluetooth-client:<MAC>`) | VERIFIED | `DIFF:2540-2565`; `BCT:127-183`, `BCT:196-236` |
| Phone-as-client to the watch on **`5e8945b0…`** is the likely correct steady-state role for Watch6 | INFERRED | `BTC:12` + `BUU:188`; contradicts PR default UUID |
| Whether the Watch6 also listens on `a3c87500…` | UNKNOWN | — |
| Secure RFCOMM socket (`createRfcommSocketToServiceRecord`) ⇒ needs an existing BR/EDR bond | INFERRED (Android API) | `BCT:219` |
| PR server accepts **one connection at a time**. `conn.run()` blocks the accept loop | VERIFIED | `BCT:152-169`, esp. `BCT:165`; doc `BCT:40-41` |
| Other phone-side RFCOMM servers: Flow `fafbdd20-83f0-4389-addf-917ac9dae5b2`, Flow15 `6a1eafb1-61c0-42a0-8bb0-a336fb1c3f00` (phone is server, purpose unknown) | VERIFIED (research) / purpose UNKNOWN | `BTC:22-34` |
| BLE service `C9C92447-8F77-4C63-9C79-25E71B4CA9B3`, char `ABDD3056-28FA-441D-A470-55A75A52553A` | VERIFIED (research) / purpose UNKNOWN | `BTC:36-39` (S0.3 owns this) |
| A TCP transport also exists (`"server"` config, `WEAR_TCP_PORT`) using the same framing | VERIFIED (existence) / port value UNKNOWN in workspace | `DIFF:2537-2539`; RECALL: upstream port 5601 |

---

## 3. L1 — Framing

### 3.1 Rules

| # | Rule | Status | Evidence |
|---|---|---|---|
| F1 | Each message = **4-byte length** followed by **protobuf** bytes of that length | VERIFIED (research) | `BTC:16-20`; `DIS:20,26-27` |
| F2 | Length is **unsigned 32-bit big-endian**. The dissector reads it with `TvbRange:uint()`, which is big-endian | VERIFIED (dissector behaviour) | `DIS:20` |
| F3 | The length excludes the 4-byte prefix itself (next frame begins at `offset + len + 4`) | VERIFIED (dissector) | `DIS:27`, `DIS:32` |
| F4 | Several frames can share one RFCOMM PDU (dissector loops inside one buffer) | VERIFIED (dissector) | `DIS:16-38` |
| F5 | A message can be split across several pieces/PDUs ("sends messages as potentially multiple pieces") | VERIFIED (research note) | `BTC:18` |
| F6 | The dissector **does not** reassemble across PDUs. It uses a heuristic: if `len < 2048` (or the buffer is only 4 bytes) treat the first 4 bytes as a length, otherwise feed the whole buffer to the protobuf dissector | VERIFIED | `DIS:24-28` |
| F7 | ⇒ Frames ≥ 2048 bytes are common enough that the author needed the heuristic. A real implementation must reassemble by length, not by PDU | INFERRED | `DIS:24-28`, `BTC:18` |
| F8 | PR framing is delegated **unchanged** to microG `SocketWearableConnection` over the BT socket streams | VERIFIED | `BCT:26-32`, `BCT:84-110`, `BCT:162-163`, `BCT:222-223` |
| F9 | The payload of every frame is one `RootMessage` | INFERRED | every write in the PR is `writeMessage(new RootMessage.Builder()…build())`: `DIFF:2254`, `DIFF:2482` |
| F10 | Maximum frame length, and any extra header or version byte | UNKNOWN | — |

### 3.2 Wire sketch

```
offset  bytes                    meaning
0x00    LL LL LL LL              u32 BE length N (excludes these 4 bytes)          [F1-F3]
0x04    .. N bytes ..            protobuf-encoded RootMessage                       [F9]
0x04+N  LL LL LL LL ...          next frame (may be in same or a later RFCOMM PDU)  [F4-F5]
```

Example: an **empty Heartbeat**. The PR builds `new RootMessage.Builder().heartbeat(new Heartbeat()).build()` with no fields set (`DIFF:2254`):

```
00 00 00 02     length = 2
TT 00           RootMessage.heartbeat (field = ?, wire-type 2 / length-delimited), length 0
                TT = (heartbeat_field_number << 3) | 2   -- field number UNKNOWN
                (2-byte body assumes field number < 16; otherwise the tag is 2+ bytes)
```

### 3.3 Reader pseudocode (for S1.2)

```kotlin
// INFERRED from F1–F7; validate against captures.
fun readFrame(input: DataInputStream): ByteArray {
    val len = input.readInt()            // big-endian u32 (treat as unsigned; reject absurd sizes)
    require(len in 0..MAX_FRAME)         // MAX_FRAME: UNKNOWN, pick a defensive cap
    val buf = ByteArray(len); input.readFully(buf)   // reassembles across RFCOMM PDUs
    return buf                           // -> RootMessage.ADAPTER.decode(buf)
}
```

---

## 4. L2 — `RootMessage` envelope

Field **names** are taken from Wire-generated builder or getter calls in the PR. **Field numbers: all UNKNOWN.**

| RootMessage field (name as used) | Inner type | Direction seen in PR | Status | Evidence |
|---|---|---|---|---|
| `connect` | `Connect` | received (`onConnect(Connect)`) | VERIFIED (handler exists) | `DIFF:2234` (hunk header `public void onConnect(Connect connect)`) |
| *(reply to Connect, field name not visible)* | message with `.version(2)` and `.syncTable(List<SyncTableEntry>)` | sent | VERIFIED (contents) / type & field name UNKNOWN | `DIFF:2235-2243`. RECALL: upstream calls it `syncStart` / `SyncStart` |
| `heartbeat` | `Heartbeat` (empty) | sent | VERIFIED | `DIFF:2254` |
| `rpcRequest` | `Request` | received (`onRpcRequest(Request)`) | VERIFIED (handler) / RootMessage field name INFERRED from handler name | `DIFF:2246` |
| `channelRequest` | `Request` (with `.request : ChannelRequest`) | sent + received | VERIFIED | send `DIFF:2482`; receive `DIFF:2257-2261` |
| `filePiece` | `FilePiece` | received (`onFilePiece(FilePiece)`) | VERIFIED (handler) / contents UNKNOWN | `DIFF:2255` |
| `setDataItem` / `setAsset` | `SetDataItem`, `SetAsset` | imported by WearableImpl | VERIFIED (types exist) / RootMessage membership INFERRED | `DIFF:2416-2417` |

```protobuf
// Pseudocode. Names VERIFIED where cited above; ALL field numbers UNKNOWN (= ?).
message RootMessage {
  optional Connect     connect        = ?;
  optional ???         <sync_reply>   = ?;   // carries version + syncTable (DIFF:2235-2243)
  optional Heartbeat   heartbeat      = ?;
  optional Request     rpcRequest     = ?;
  optional Request     channelRequest = ?;
  optional FilePiece   filePiece      = ?;
  optional SetDataItem setDataItem    = ?;   // INFERRED
  optional SetAsset    setAsset       = ?;   // INFERRED
}
message Heartbeat {}                          // no fields set by PR (DIFF:2254)
```

---

## 5. L2 — Handshake, acknowledgment, sync table, node IDs

The full step diagram is in [`handshake-sequence.md`](handshake-sequence.md). Message-level facts:

### 5.1 `Connect` (hello)

| Fact | Status | Evidence |
|---|---|---|
| The phone has a handler `onConnect(Connect connect)` that runs when a peer's `Connect` arrives | VERIFIED | `DIFF:2234` |
| Inside `onConnect` the phone knows `peerNodeId` ⇒ `Connect` carries the sender's node ID | INFERRED | `DIFF:2242` uses `peerNodeId` |
| Connect field names and contents beyond the node ID | UNKNOWN (workspace). RECALL: upstream `Connect` has id, name, peerAndroidId, peerVersion, peerMinimumVersion, networkId, androidSdkVersion. **Verify in S0.4** | — |
| Whether the phone also sends its own `Connect`, and who speaks first | UNKNOWN (workspace). RECALL: upstream microG sends its `Connect` as soon as the socket is up (`onConnected`), so both sides send one | — |

### 5.2 Connection acknowledgment / sync start (the reply to Connect)

```java
// DIFF:2235-2243 (MessageHandler.onConnect, context + PR-added lines)
.version(2)
.syncTable(Arrays.asList(
    new SyncTableEntry.Builder().key("cloud").value(1L).build(),
    new SyncTableEntry.Builder().key(wearable.getLocalNodeId()).value(wearable.getCurrentSeqId(wearable.getLocalNodeId())).build(),
    new SyncTableEntry.Builder().key(peerNodeId).value(wearable.getCurrentSeqId(peerNodeId)).build()
)).build()).build());
```

| Field | Value sent by PR | Status | Evidence |
|---|---|---|---|
| `version` | `2` (int) | VERIFIED | `DIFF:2235` |
| `syncTable[0]` | `{key:"cloud", value:1}` | VERIFIED | `DIFF:2237` |
| `syncTable[1]` | `{key:<localNodeId>, value:getCurrentSeqId(localNodeId)}` | VERIFIED | `DIFF:2241` |
| `syncTable[2]` | `{key:<peerNodeId>, value:getCurrentSeqId(peerNodeId)}` | VERIFIED | `DIFF:2242` |
| Other fields of this message | UNKNOWN. RECALL: upstream also sets `receivedSeqId = -1` | — |
| This reply is the phone's "connection acknowledgment" | INFERRED | it is the only message written in `onConnect` (`DIFF:2234-2245`) |
| Write failure is only logged (`Log.w`). No retry, no teardown | VERIFIED | `DIFF:2244-2245` |

### 5.3 `SyncTableEntry` and seqId semantics

```protobuf
message SyncTableEntry {      // names VERIFIED (DIFF:2237-2242); numbers VERIFIED on the wire (2026-11-27)
  optional string key   = 1;  // node ID, or the literal "cloud"
  optional int64  value = 2;  // seqId (Java long: 1L, getCurrentSeqId() result)
}
```

On the wire `SyncStart` is `{1: receivedSeqId = -1, 2: repeated SyncTableEntry, 3: version = 2}`.

| Fact | Status | Evidence |
|---|---|---|
| `key` is a string node ID or the literal `"cloud"`; `value` is a long | VERIFIED | `DIFF:2237-2242` |
| The phone keeps a per-node `currentSeqId` (`getCurrentSeqId(nodeId)`) | VERIFIED (method exists) / storage UNKNOWN | `DIFF:2241-2242` |
| PR author's comment: "seqId tracks the last message received from each node; init with current seq" | VERIFIED (as a comment, not as behaviour) | `DIFF:2240` |
| seqId numbers **data-item** changes, and the sync table tells the peer "I already have your items up to seqId X", so only newer items are re-sent after reconnect | INFERRED (consistent with the comment and the Data Layer sync model) | — |
| What the `"cloud"` entry with `value 1` means (cloud-sync node placeholder?) | UNKNOWN | `DIFF:2237` |
| Whether the watch rejects or resets on an unexpected seqId (e.g. a new phone install starting from 0) | VERIFIED on the wire: on 2026-11-28 the watch completed the handshake with OpenBridge, whose table gave 0 for both nodes, then pushed its records | watch capture 2026-11-28 |
| The S21's table listed only its own node with its current seq (188). It then sent records with seqId 100 to 190 to the new peer | VERIFIED on the wire | `tools/datalayer_trace.py --snoop captures/2026-11-27_stock-transfer/hci.log --time-offset -1 --kinds sync_start` |
| The watch's table listed its own node (171393) and a `mig::<watch>:<old phone>` entry for the archive it replays during a phone transfer | VERIFIED on the wire | same |

### 5.4 Node IDs

| Fact | Status | Evidence |
|---|---|---|
| Each side has a string node ID; local one via `getLocalNodeId()` | VERIFIED | `DIFF:2453`, `DIFF:2241` |
| Active connections are kept in `Map<String nodeId, WearableConnection>` | VERIFIED | `DIFF:2425`, `DIFF:2461-2463` (`keySet()` returned as "connected node IDs") |
| Node IDs fill `Request.sourceNodeId` / `targetNodeId` on every outbound channel message | VERIFIED | `CM:521-522`, `CM:569-570` |
| Node display name = node ID in capability results (`new NodeParcelable(nodeId, nodeId)`) | VERIFIED | `DIFF:2519` |
| Message-received URIs to local apps: `wear://<localNodeId>/<path>` | VERIFIED | `DIFF:2608` |
| Node ID format (hex? length?), how it is generated, whether it must stay stable across reinstall | 8 lowercase hex characters on every observed node: four stock phones and OpenBridge. Generation UNKNOWN | captures 2026-11-21, 2026-11-27, 2026-11-28 |
| Whether the watch only accepts the node ID of the phone it was set up with | VERIFIED: on 2026-11-28 the watch stored OpenBridge's `23e5c93d` as `PeerNodeId` of its `server` configuration and completed the handshake | `watch-wearable-service-connected.txt` line 90 |

---

## 6. L3 — Message send/receive (RPC `Request`)

```protobuf
message Request {                 // names VERIFIED from builder/getter use; numbers UNKNOWN
  optional string         path         = ?;   // CM:520, CM:568; DIFF:2259 (.sourceNodeId read)
  optional string         sourceNodeId = ?;   // CM:521; DIFF:2259
  optional string         targetNodeId = ?;   // CM:522; DIFF:2247
  optional ChannelRequest request      = ?;   // channel ops only (CM:523-525, CM:320-324)
  // message body bytes, packageName, signatureDigest, requestId ... : UNKNOWN in workspace
  // RECALL: upstream Request also has requestId, packageName, signatureDigest, rawData, generation.
}
```

| Fact | Status | Evidence |
|---|---|---|
| Phone API: `sendMessage(packageName, targetNodeId, path, byte[] data)` returns `int`; `< 0` = failure | VERIFIED (signature / result use) / body UNKNOWN | `DIFF:2618`; `CB:274-277`, `MB:249-252`, `DIFF:400-403` |
| Inbound RPC is handled in `onRpcRequest(Request)`. If `targetNodeId == peerNodeId` it is dropped; if it is for any other non-local node it is dropped too ("no multi-hop routing") | VERIFIED | `DIFF:2246-2252` |
| **After processing an RPC request, the phone writes an empty `Heartbeat`** | VERIFIED | `DIFF:2253-2254` |
| ⇒ The heartbeat works as a link-level ack/keep-alive after RPC | INFERRED | — |
| Heartbeat interval or timeout, and whether the watch sends heartbeats unprompted | UNKNOWN | — |
| Inbound messages reach `sendMessageReceived(packageName, MessageEventParcelable)` with `.path` and `.data` | VERIFIED | `DIFF:2594-2605` |
| Paths `/wearable/phone/command` and `/wearable/media/command` are **intercepted** before app delivery and passed to `CallBridge.handleCommand` / `MediaBridge.handleCommand` | VERIFIED | `DIFF:2596-2605` |
| Other paths: broadcast `com.google.android.gms.wearable.MESSAGE_RECEIVED`, restricted to the target package, data URI `wear://<local>/<path>` | VERIFIED | `DIFF:2606-2608` |
| Interception checks only the path. It does **not** check source package or signature | VERIFIED | `DIFF:2598`, `DIFF:2602` |
| How the watch decides which watch app receives a message (by sender package + signature?) | INFERRED (public Data Layer API: same package + signing key) / UNKNOWN for the PR's GMS-package sender | — |

### 6.1 Request ids and `generation` on a stock peer

Read in the watch's Play services (GMS `26.45.31`, decompiled under `analysis/watch/jadx/GmsCore-full`,
defpackage `deoo`, `dfqz`, `dgsp`) and checked against the watch on 2026-11-29.

`Request` has the fields microG names and two more that matter here: field 5 and `generation` (10). Field 13 is the priority (`1` normal, `2` high). A stock node sets field 5 to `0` and the priority on every RPC. The watch's reader throws on a `Request` without field 5 (`Message was missing required fields`) and closes the link. It did so on every RPC of OpenBridge before the field was sent.

For an RPC with a positive `generation` that targets the watch, `deoo.l` passes it to one reordering queue per priority class and source node (`dfqz.c` builds the key from the priority and the source node; the path is not part of it). `dgsp` keeps the generation it saw last and the id it expects next.

| In `dgsp.c` | What the watch does |
| --- | --- |
| The generation differs from the last one | Empties the queue. The id of this message becomes the expected one. |
| The id is the expected one | Delivers at once and expects the next id. |
| The id is lower | Drops it (`drop: past seqId`). No app sees it. |
| The id is higher | Holds the message until the missing ids arrive or 20 s pass, then skips the missing ids in one pass and delivers (`drop: waited too long`). |

A `generation` of zero or less skips the queue: `deoo.l` delivers such a message directly.

Stock nodes number their RPCs for that rule (`dfqz.h`): the generation is a counter in SharedPreferences plus one, written when the process starts (the first is 2; the watch's was 2 on 2026-11-27 and 6 on 2026-11-29), and the ids count from 1 in memory for the life of that process, over every connection and every path. The Galaxy S21 of the capture shows the one counter: ids 1 to 90, where `/settings/rpc` gets 1, 66, 68 and 70.

OpenBridge numbered its RPCs as microG does, `generation = 1` and a counter from 1 on each connection. Its first session with valid RPCs (2026-11-29 13:30) took ids 1 to 48 and the watch delivered all of them. Every later connection started at 1 again, and the watch logged each of its RPCs as `inbound` with no `receive`: the media updates, and the plugin handshake (§8 of companion-identity.md) once it was wired. The same messages under a new generation are delivered at once.

| Fact | Status | Evidence |
| --- | --- | --- |
| A `Request` without field 5 closes the link on the watch | VERIFIED | WearableService dump of 2026-11-29 13:38: every connection before 13:30 ends with `CLOSE_REASON_UNEXPECTED_EXCEPTION ... Message was missing required fields` |
| A lower id is dropped, a higher id is held 20 s, a new generation resets the queue | VERIFIED | `dgsp.c`, `dgsp.e`; dump log: ids 1 to 48 delivered at 13:30, ids 41, 42 and 49 not delivered at 14:04 to 14:06, ids 100001 and 100002 delivered 24 s late at 14:00:44 |
| The generation is a stored counter per process start and the ids count from 1 | VERIFIED | `dfqz.h`, `dfqx`; the watch's ids run 28 to 127 on 2026-11-29, 13:30 to 14:30, over thirty connections |
| What the phone's Play services does with ids it did not expect | UNKNOWN (the same code by symmetry, not read there) | — |

OpenBridge follows the stock rule since 2026-11-29: `RpcSequence` in core/transport, `PersistedRpcSequence` in core/datalayer (key `rpc_generation` of the `openbridge_seq` file), given to every session by the app. core/transport alone keeps microG's counter.

---

## 7. L3 — Data items and capabilities

| Fact | Status | Evidence |
|---|---|---|
| Proto types `SetDataItem`, `SetAsset` exist and are used by WearableImpl | VERIFIED | `DIFF:2416-2417` |
| Local storage tables: `appkeys`, `dataitems`, `assets` (dropped on schema change) | VERIFIED | `DIFF:2295-2297` |
| Data items are looked up by `(packageName, signatureDigest, host, path)`. `host` = owning node ID | VERIFIED (signature) / host = node INFERRED | `DIFF:2269`, `DIFF:2281-2284` |
| `appKeyDataItems` has columns `host`, `path`, `deleted` (soft delete) | VERIFIED | `DIFF:2281-2284` |
| Capabilities are stored as data items at `/capabilities/<pkg>/<sig>/<capabilityName>` | VERIFIED on the wire: `wear://<node>/capabilities/<package>/<40-hex digest>/<name percent-encoded twice>`, payload `s` (present) or `d` (removed) | 180 records in the S21 capture; `docs/samsung/companion-identity.md` §2 |
| `SetDataItem` field layout | VERIFIED on the wire: `1 packageName`, `2 uri`, `4 data`, `5 seqId`, `6 deleted`, `7 source`, `9 signatureDigest` (40 hex), `10 lastModified` (ms). Fields 3 and 8 were never seen | same |
| `seqId` ties to data items | VERIFIED: one counter per node across all its records (S21: 100 to 190 in one session). Whether a peer drops a record whose seqId is not above the stored one is INFERRED from the Data Layer model. OpenBridge keeps rising ids for that reason (`SeqIdStore`) | same |
| Deletion tombstones | VERIFIED on the wire: `deleted = true` with an empty payload. The S21 deleted `/setup/sync_marker/<watch>` that way; the watch deleted the plugin's `contacts3/node_migration_done` | same |

---

## 8. L3 — Assets and file pieces

| Fact | Status | Evidence |
|---|---|---|
| Assets are addressed by **digest**; the local file is found with `createAssetFile(asset.getDigest())` | VERIFIED | `DIFF:2689` |
| A `FilePiece` message exists with a handler `onFilePiece(FilePiece)` | VERIFIED | `DIFF:2255` |
| `SetAsset` proto exists | VERIFIED | `DIFF:2416` |
| Assets go over the link as `SetAsset` + one or more `FilePiece` chunks | VERIFIED | §8.1, stock capture |
| Digest algorithm, chunk size, final-piece marker, FilePiece fields | UNKNOWN | — |

### 8.1 Assets on the wire, and who may open one

Read in the stock capture of 2026-11-27 (113 asset entries of the watch, 217 fetched assets), in the
watch's Play services (GMS `26.45.31`, defpackage `defm`, `dclq`, `cpus`), and checked against the watch
on 2026-11-29.

| Fact | Status | Evidence |
| --- | --- | --- |
| A `SetDataItem` lists its assets in `assets` (field 8). One entry per asset: `key` (1), `value` (2) with the digest in its own field 4, and a third field (3) that is `4` on every stock entry | VERIFIED | capture seq 2018: key `app_icon`, digest `Eb1vHJdoVrPzf2-DLSR4LtUACyI`, third field 4. 113 entries, all 4 |
| The digest is the SHA-1 of the asset bytes as URL-safe base64 without padding, 27 characters | VERIFIED | `Digests.calculateDigest` gives the same form. GMS compares it with the digest of the file it received (`handleSetAsset`) |
| For an item whose payload is a DataMap, the entry key is the asset's index in the payload, written as a decimal string (`0`, `1`, ...). A `putAsset` of the DataMap is an `ASSET_INDEX` typed value with that index | VERIFIED | `dclq`: `assets.get(Integer.toString(i))`, else "Cannot find DataItemAsset referenced in data at i". `cpus`: `map.get(String.valueOf(index))`. Capture seq 2141 has the key `0` |
| An item that is not a DataMap names its asset keys itself (`app_icon` for the installed apps of the watch, `3-preview` for a favorite) | VERIFIED | capture seq 2018, 2513 |
| An asset goes as `SetAsset` (`digest`, `appkeys`, with `RootMessage` field 13 set), then `FilePiece`s of at most 12215 bytes: `fileName` (1), `finalPiece` (2), `piece` (3), the digest (4) on the last piece. The receiver answers `AckAsset(digest)` once it stored the asset | VERIFIED | capture seq 2224 to 2265. GMS `defm.f` |
| `FetchAsset` carries `packageName` (1), the asset digest as `assetName` (2), `permission` (3) and `signatureDigest` (4). It is a request in the name of one app, which gets the asset again with its own key on it | VERIFIED | GMS `defm.c` and `defm.d` (`onAssetMissing`, `onAssetPermissionMissing`) call `defm.n` with the key of the app that reads. Capture seq 2025 |
| Play services lets an app open an asset only when the key of that app is among the keys the asset was announced with | VERIFIED | watch log of 2026-11-29 16:39:43: `handleSetAsset: ... package(s):<hidden#270a2b0e>`, then `onAssetPermissionMissing: AppKey[com.samsung.android.wcs.extension, 9ca5170f…]`, then `getFdForAsset: unable to provide asset` |
| An asset pushed without a request is stored and acknowledged | VERIFIED | same log: `handleSetAsset`, `Wrote asset file`, `Sending AckAsset message` |
| Which field of `FetchAsset` marks the request as one for a missing permission | UNKNOWN | `permission` reads 0 in the fetches of 2026-11-29, which were for a permission |
| What the third field of an asset entry means | UNKNOWN | — |

---

## 9. L3 — Channels

Section 9.4 holds the channel protocol of the stock watch, read from its Play services and seen on the wire
on 2026-11-29. Sections 9.1 to 9.3 and 9.5 describe the sketch of microG PR #3473 that OpenBridge's channel
code was first written against; where they disagree with 9.4, 9.4 is right: the control types, the answer to
an open, the kind of the channel id, the required fields of the envelope, and flow control.

Channels travel as `RootMessage.channelRequest = Request{ …, request = ChannelRequest{…} }` (`DIFF:2477-2483`, `CM:564-575`). Inbound, `MessageHandler.onChannelRequest` takes `sourceNodeId` from the request (falling back to `peerNodeId`) and calls `ChannelManager.handleIncomingChannelMessage` (`DIFF:2257-2261`).

### 9.1 Schemas (names VERIFIED, numbers UNKNOWN)

```protobuf
message ChannelRequest {                       // CM:324-331, CM:523-525, CM:571-573
  optional ChannelControlRequest channelControlRequest = ?;
  optional ChannelDataRequest    channelDataRequest    = ?;
  optional ChannelDataAckRequest channelDataAckRequest = ?;
}                                              // PR treats these as mutually exclusive (CM:325-333)

message ChannelControlRequest {                // CM:106-113, CM:147-152, CM:385-419
  optional int32  type                = ?;     // 1 = OPEN, 2 = CLOSE  (CM:53-54)
  optional int64  channelId           = ?;     // must be > 0 (CM:389-395)
  optional bool   fromChannelOperator = ?;     // PR always sends true (CM:109, CM:150)
  optional string packageName         = ?;     // OPEN only (CM:110)
  optional string signatureDigest     = ?;     // OPEN only; "SHA-1 of app signing cert" (CM:88, CM:111)
  optional string path                = ?;     // OPEN only (CM:112); falls back to Request.path (CM:387)
  optional int32  closeErrorCode      = ?;     // CLOSE only (CM:151, CM:419)
}

message ChannelDataHeader {                    // CM:509-513, CM:542-546
  optional int64 channelId           = ?;
  optional bool  fromChannelOperator = ?;      // PR always true
  optional int64 requestId           = ?;      // 0,1,2,... per stream; -1 on the final message
}

message ChannelDataRequest {                   // CM:508-516, CM:429-473
  optional ChannelDataHeader header       = ?;
  optional bytes             payload      = ?; // ≤ 8192 bytes per chunk from PR (CM:62, CM:502)
  optional bool              finalMessage = ?; // true ⇒ sender's half of the stream is closed
}

message ChannelDataAckRequest {                // CM:479-490
  optional ChannelDataHeader header       = ?;
  optional bool              finalMessage = ?;
}
```

Java types (`Integer`, `Long`, `Boolean`, `ByteString`) are VERIFIED from null-checks and builder arguments (`CM:385-386`, `CM:434`, `CM:449-451`, `CM:514`). The protobuf scalar *kinds* (int32 vs sint64 etc.) are INFERRED.

### 9.2 Channel operations

| Op | Outbound (phone → watch) by PR | Inbound handling by PR | Evidence |
|---|---|---|---|
| **OPEN** | `ChannelControlRequest{type=1, channelId=next++, fromChannelOperator=true, packageName, signatureDigest, path}`, wrapped with `Request.path=path` | Registers channel `channelId`, bumps the local counter past the peer's ID, emits API event OPENED. **Sends no reply/accept on the wire** | `CM:98-113`, `CM:397-412`, `CM:564-575` |
| **DATA** | Forwarder thread reads app pipe in 8192-byte chunks → `ChannelDataRequest{header{channelId, true, requestId++}, payload, finalMessage=false}`; on EOF sends `{header{requestId=-1}, payload=EMPTY, finalMessage=true}` | Appends `payload` to the app's input pipe; on `finalMessage=true` closes the write end and emits INPUT_CLOSED. Data for an unknown channel is dropped | `CM:498-562`, `CM:429-477` |
| **DATA-ACK** | **Never sent by the PR** (no `ChannelDataAckRequest.Builder` anywhere in CM) | Logged; on `finalMessage=true` emits OUTPUT_CLOSED | `CM:479-490` |
| **CLOSE** | `ChannelControlRequest{type=2, channelId, fromChannelOperator=true, closeErrorCode}` with `Request.path=""` | Removes channel, emits CLOSED with `closeErrorCode` | `CM:134-161`, `CM:147-152`, `CM:568`, `CM:414-423` |

### 9.3 Channel semantics and gaps

| Fact | Status | Evidence |
|---|---|---|
| Channel IDs are positive int64. Local IDs start at 1 and are shared with peer-assigned IDs in one map | VERIFIED | `CM:65`, `CM:70`, `CM:389-395`, `CM:398-405` |
| Both sides allocate from the same ID space. The PR avoids collisions only by moving its counter past IDs the peer uses | VERIFIED (mechanism) / real protocol rule UNKNOWN | `CM:398-405` |
| `fromChannelOperator` probably marks which side opened the channel (so both sides can use the same numeric ID). The PR's constant `true`, even on channels the peer opened, is probably wrong | INFERRED | `CM:109`, `CM:150`, `CM:511`, `CM:544` |
| Flow control: whether the watch waits for `ChannelDataAckRequest` before sending more | UNKNOWN. **The PR never acks, which could stall watch→phone transfers. Relevant to tethering (S4)** | `CM:479-490` |
| Whether OPEN needs an explicit accept from the receiver | UNKNOWN | `CM:397-412` |
| `closeAll()` on service stop closes local pipes only. **No CLOSE frames go to the peer** | VERIFIED | `CM:365-372`; called from `DIFF:2624` |
| No cleanup of channel state on link loss (no disconnect hook in ChannelManager) | VERIFIED (absence) | whole `CM` |
| API-level event types (not on the wire): OPENED=1, CLOSED=2, INPUT_CLOSED=3, OUTPUT_CLOSED=4 | VERIFIED | `CM:57-60` |
| API status codes (AIDL, not on the wire): `0` success, `8` failure in Open/Close/GetStream/SendFile/ReceiveFile responses | VERIFIED | `DIFF:2838-2840`, `DIFF:2852`, `DIFF:2873-2875`, `DIFF:2902`, `DIFF:2913` |

### 9.4 The channel protocol of the stock watch (2026-11-29)

Read from the watch's Play services (`analysis/watch/jadx/GmsCore-full/sources`, alias `G/`) with
`tools/nano_schema.py`, and seen on the wire in `captures/2026-11-29_health-sync/` (frames of the phone's
session `20261129-165636_rfcomm_s01.frames.csv`, the watch's logcat `watch-logcat-1736.log`). OpenBridge's
transport was wrong on four points and no channel had ever run against a real watch: Samsung Health's first
data chunk could not be delivered until they were fixed (`core/transport/.../Channels.kt`).

Schemas, recovered from `G/defpackage/dgbk.java` (control), `dgbm.java` (header), `dgbn.java` (data),
`dgbl.java` (ack), `dgbp.java` (channel request) and `dgfa.java` (envelope):

```protobuf
message ChannelControlRequest {            // dgbk
  optional int32   type                = 1;  // a closed enum: 1 open, 2 the answer to an open, 3 close
  optional fixed64 channelId           = 2;  // fixed64 on the wire, not a varint
  optional bool    fromChannelOperator = 3;
  optional string  packageName         = 4;
  optional string  signatureDigest     = 5;
  optional string  path                = 6;
  optional int32   closeErrorCode      = 7;
  optional bool    j                   = 8;  // the channel's flag of the state machine, 1 on the watch
  optional bytes   k                   = 9;  // not read
}
message ChannelDataHeader {                // dgbm
  optional fixed64 channelId           = 1;
  optional bool    fromChannelOperator = 2;
  optional int64   requestId           = 3;  // a varint; counts the packets of one direction, from 0
}
message ChannelDataRequest  { optional ChannelDataHeader header = 1; optional bytes payload = 2; optional bool finalMessage = 3; }  // dgbn
message ChannelDataAckRequest { optional ChannelDataHeader header = 1; optional bool finalMessage = 2; }                               // dgbl
message ChannelRequest {                                                                                                             // dgbp
  optional ChannelControlRequest channelControlRequest = 2;
  optional ChannelDataRequest    channelDataRequest    = 3;
  optional ChannelDataAckRequest channelDataAckRequest = 4;
  optional int32 version = 6;   // 0 or 1; anything above is dropped
  optional int32 origin  = 7;   // 0 the Channel API, 1 the large asset API; anything else is dropped
}
message Request {                         // dgfa: the envelope of an RPC and of a channel request
  required int32  requestId       = 1;    // required with a presence check, as the next five
  required string packageName     = 2;
  required string signatureDigest = 3;
  required string targetNodeId    = 4;
  required int32  unknown5        = 5;
  required string path            = 6;    // an empty string on a channel request
  optional bytes  rawData         = 7;
  optional string sourceNodeId    = 8;
  optional ChannelRequest request = 9;
  optional int32  generation      = 10;
  optional bool   m               = 11;   // not read
  optional int32  n               = 12;   // not read
  optional int32  priority        = 13;   // a closed enum: 1 normal, 2 high
}
```

| Fact | Evidence |
| --- | --- |
| The opener sends an open, waits 5 s for the answer and sends the open again; without the answer `openChannel` fails with `TimeoutException`. | watch log 17:42:29 to 17:42:34 and 17:52:10 to 17:52:15; the timeout is set in `G/defpackage/degg.java` |
| The answer is a control request with type 2, the same channel id and `fromChannelOperator` false. | sent by `G/defpackage/dehg.java:484-510` (`l()`); the router maps type 2 to the handler of the answer at `G/defpackage/dfqz.java:1019-1041`, `G/defpackage/dgbj.java` |
| A node that receives an open marks the channel established, tells the app and sends the answer. A repeated open for a known channel with the same path sends the answer again. | `G/defpackage/dego.java` |
| 0 and 1 both open; every value from 3 closes. | `G/defpackage/dgbj.java`, `dfqz.java:1021-1031` |
| The channel id is a fixed64: frame 626 carries the eight bytes under tag `0x11`. | `20261129-165157_rfcomm_s01.frames.csv`, frame 626 |
| The six first fields of the envelope are required. A channel request carries an empty `path`, `generation` 0 (the peer delivers it at once, out of its reordering queue) and `priority` 1. | schema of `dgfa`; frame 626: `5: 0`, `6: ''`, `10: 0`, `13: 1` |
| Data is stop and wait. A packet is at most 65536 bytes. The receiver answers it once it wrote it to the app's stream: same `requestId`, `fromChannelOperator` of its own side, `finalMessage` as received; then it expects the next id. A second packet before the answer is an error. | `G/defpackage/dege.java` (states 9 and 10), `G/defpackage/degv.java:146-186` (the answer) |
| A message is matched to its channel by node, channel id and operator, and the operator flag is the opposite of the message's `fromChannelOperator`. | `degc.java`, `dege.java` (`deha.d.b(node, id, !fromChannelOperator)`) |
| The first chunk of Samsung Health: 699 KB compressed, sent as 12 packets of about 65 KB in 6 s, each followed by the phone's answer. | frames 626 to 708 of `20261129-165636`; `health-20261129-175634.jsonl` |

What OpenBridge does since (`core/transport/src/main/kotlin/org/openbridge/transport/Channels.kt` and
`WearableConnection.kt`): it answers an open at once and again on a repeat, then tells the listener; type 3
closes and every other value above 2 is taken for a close; every channel request carries the six required
fields (the package and the digest of the channel's app, else empty strings), `priority` 1 and `generation` 0,
with its id from the RPC sequence of the connection; it answers each data packet after the listener returned.
`WatchOpenReplayTest` replays frame 626 and checks the answer.

### 9.5 Wire sketch — phone opens a channel

```
00 00 00 NN                                   u32 BE frame length
RootMessage {
  channelRequest (= ?) : Request {
    path         (= ?) : "/some/app/path"
    sourceNodeId (= ?) : "<phoneNodeId>"
    targetNodeId (= ?) : "<watchNodeId>"
    request      (= ?) : ChannelRequest {
      channelControlRequest (= ?) : {
        type=1, channelId=1, fromChannelOperator=true,
        packageName="<pkg>", signatureDigest="<sha1 cert digest; encoding UNKNOWN>",
        path="/some/app/path" } } } }
```

---

## 10. L4 — Application paths (PR-defined, see caveat §0.3-1)

### 10.0 Shared encoding primitives (VERIFIED: `java.io.DataOutputStream`)

| Primitive | Encoding |
|---|---|
| `byte` | 1 byte |
| `int` | 4 bytes, big-endian, signed |
| `long` | 8 bytes, big-endian, signed |
| `UTF` | `u16` big-endian byte length + **modified UTF-8** (U+0000 → `C0 80`; supplementary chars as 2×3-byte surrogates). **Max 65 535 encoded bytes**, otherwise `UTFDataFormatException` |

All five paths are carried as RPC messages (§6): sent with `WearableImpl.sendMessage(getPackageName(), nodeId, PATH, payload)` **to every node in `activeConnections`**, or received through `sendMessageReceived`. Fire-and-forget: there is no app-level ack or sequence number in any of the payloads.

| Path | Direction | Constant / evidence |
|---|---|---|
| `/wearable/notification` | phone → watch | `DIFF:337` |
| `/wearable/media` | phone → watch | `MB:67` |
| `/wearable/media/command` | watch → phone | `MB:70`; intercepted `DIFF:2602-2605` |
| `/wearable/phone` | phone → watch | `CB:52` |
| `/wearable/phone/command` | watch → phone | `CB:55`; intercepted `DIFF:2598-2601` |

### 10.1 `/wearable/notification` (phone → watch)

Source: `WearableNotificationService.kt` (only in `DIFF:310-493`).

**Type 1, posted** (`DIFF:428-472`, writes at `DIFF:455-465`):

| # | Field | Type | Value / rule | Evidence |
|---|---|---|---|---|
| 1 | type | byte | `1` = posted | `DIFF:455` |
| 2 | uid | int | per-process counter starting at 1; the same `sbnKey` reuses its UID (updates) | `DIFF:340`, `DIFF:363`, `DIFF:456` |
| 3 | packageName | UTF | posting app | `DIFF:457` |
| 4 | key | UTF | `sbn.key` (API 20+) else `pkg\|id\|tag` | `DIFF:420-426`, `DIFF:458` |
| 5 | title | UTF | `EXTRA_TITLE` or `""` | `DIFF:444`, `DIFF:459` |
| 6 | text | UTF | `EXTRA_BIG_TEXT`, else `EXTRA_TEXT`, else `""` | `DIFF:445-446`, `DIFF:460` |
| 7 | timestamp | long | `sbn.postTime` (epoch ms) | `DIFF:461` |
| 8 | actionCount | int | `n.actions.size` | `DIFF:462` |
| 9.. | actionTitle[i] | UTF × actionCount | `action.title` or `""` | `DIFF:463-465` |

**Type 2, removed** (`DIFF:474-493`):

| # | Field | Type | Value | Evidence |
|---|---|---|---|---|
| 1 | type | byte | `2` = removed | `DIFF:484` |
| 2 | uid | int | the UID given when posted | `DIFF:371`, `DIFF:485` |
| 3 | key | UTF | `sbnKey(sbn)` | `DIFF:375`, `DIFF:486` |

Filtering and behaviour (VERIFIED): skips GmsCore's own notifications, `FLAG_ONGOING_EVENT`, `FLAG_NO_CLEAR` (`DIFF:381-387`). Not sent when the service isn't running or no node is connected; **no queue and no replay on reconnect** (`DIFF:389-398`). A removal is only sent if the notification was posted while this listener instance was alive (`DIFF:371`). An encoding error, such as text over 65 535 bytes, silently drops the notification (`DIFF:468-471`, `DIFF:366`).

INFERRED quirks: the UID counter resets when the process restarts, so the watch may see old UIDs reused. Icons, images, channel/category, and reply inputs are **not** carried.

**Notification actions or dismissal from the watch:** the PR has **no wire path** for them. `NotificationBridge.doPositiveAction` / `doNegativeAction` (`NB:43-70`, `NB:76-90`) are only reachable through the **local AIDL** `doAncsPositiveAction` / `doAncsNegativeAction` (`DIFF:2806-2822`), and `sendMessageReceived` intercepts no notification path (`DIFF:2596-2605`). VERIFIED absence; the real mechanism is UNKNOWN.

Hex example: posted, uid 7, pkg `com.ex`, key `0|com.ex|3|null|10123`, title `Hi`, text `Yo`, time 1763568000000, one action `Reply` (63 bytes, computed with DataOutputStream semantics):

```
01                                   type = posted
00 00 00 07                          uid = 7
00 06 63 6f 6d 2e 65 78              "com.ex"
00 15 30 7c 63 6f 6d 2e 65 78 7c 33  "0|com.ex|3|null|10123" (21 bytes)
      7c 6e 75 6c 6c 7c 31 30 31 32 33
00 02 48 69                          "Hi"
00 02 59 6f                          "Yo"
00 00 01 9a 9c d8 1c 00              postTime = 1763568000000
00 00 00 01                          actionCount = 1
00 05 52 65 70 6c 79                 "Reply"
```

Removal of the same notification (28 bytes):

```
02  00 00 00 07  00 15 30 7c 63 6f 6d 2e 65 78 7c 33 7c 6e 75 6c 6c 7c 31 30 31 32 33
```

### 10.2 `/wearable/media` (phone → watch)

Source: `MB:43-51` (doc), `MB:266-313` (encoder).

| # | Field | Type | Value / rule | Evidence |
|---|---|---|---|---|
| 1 | state | byte | `1` playing if PlaybackState is PLAYING, BUFFERING, FAST_FORWARDING or REWINDING; otherwise `0` paused/stopped | `MB:75-76`, `MB:272-281`, `MB:301` |
| 2 | title | UTF | `METADATA_KEY_TITLE` or `""` | `MB:290`, `MB:302` |
| 3 | artist | UTF | `METADATA_KEY_ARTIST` or `""` | `MB:291`, `MB:303` |
| 4 | album | UTF | `METADATA_KEY_ALBUM` or `""` | `MB:292`, `MB:304` |
| 5 | position | long | `PlaybackState.getPosition()` ms; `-1` if no PlaybackState | `MB:273`, `MB:282`, `MB:305` |
| 6 | duration | long | `METADATA_KEY_DURATION` ms; `-1` if no metadata | `MB:288`, `MB:296`, `MB:306` |

When it is sent (VERIFIED): when the first active session attaches (`MB:240`, `MB:336-340`), on `onPlaybackStateChanged` / `onMetadataChanged` (`MB:355-364`), and on `onSessionDestroyed` as an all-empty paused state (`MB:367-391`). Only the **first** active session is tracked (`MB:336-337`). **Nothing is sent when a new watch connects.** `MediaBridge.start` runs once in the `WearableImpl` constructor (`DIFF:2449-2450`), so a freshly connected watch gets no state until the next change.

INFERRED: `getPosition()` is the position at the last state update. Without update time or speed, the watch cannot extrapolate progress. `MediaMetadata.getLong` returns `0`, not `-1`, when the duration key is missing. Album art and volume level are not carried.

Hex example: playing, `Song` / `Band` / `LP`, pos 61 000 ms, dur 200 000 ms (33 bytes; count corrected 2026-11-19 after byte-for-byte test in S1.3 — hex below is authoritative):

```
01  00 04 53 6f 6e 67  00 04 42 61 6e 64  00 02 4c 50
00 00 00 00 00 00 ee 48      position = 61000
00 00 00 00 00 03 0d 40      duration = 200000
```

Session destroyed (23 bytes; count corrected 2026-11-19, S1.3 — hex is authoritative): `00 00 00 00 00 00 00 ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff`

### 10.3 `/wearable/media/command` (watch → phone)

Payload = **1 byte** command. The PR reads only the first byte and ignores the rest (`MB:176-177`).

| Value | Command | Phone action | Evidence |
|---|---|---|---|
| `0x01` | play | `TransportControls.play()` | `MB:79`, `MB:184-186` |
| `0x02` | pause | `.pause()` | `MB:80`, `MB:187-189` |
| `0x03` | next | `.skipToNext()` | `MB:81`, `MB:190-192` |
| `0x04` | previous | `.skipToPrevious()` | `MB:82`, `MB:193-195` |
| `0x05` | volume up | `AudioManager.adjustStreamVolume(STREAM_MUSIC, ADJUST_RAISE, 0)` | `MB:83`, `MB:196-198`, `MB:214-219` |
| `0x06` | volume down | `…ADJUST_LOWER…` | `MB:84`, `MB:199-201` |
| other | — | logged, ignored | `MB:202-203` |
| empty | — | logged, ignored | `MB:167-170` |

Transport commands silently do nothing if no session is attached (`MB:180-181`). Volume works without a session. Flags `0` mean no system volume UI on the phone (VERIFIED `MB:217`). There is no play/pause toggle command and no absolute volume (VERIFIED absence).

### 10.4 `/wearable/phone` (phone → watch)

Source: `CB:35-40` (doc), `CB:222-235` (encoder), `CB:252-279` (trigger).

| # | Field | Type | Value | Evidence |
|---|---|---|---|---|
| 1 | state | byte | `0` idle, `1` ringing, `2` off-hook (any unknown Telephony state → idle) | `CB:58-60`, `CB:256-267` |
| 2 | phoneNumber | UTF | from `onCallStateChanged`; `""` if null | `CB:227`, `CB:252` |
| 3 | contactName | UTF | **always `""`**; the PR never resolves contacts | `CB:228`, `CB:270` |

Sent on every `CALL_STATE` change to all connected nodes (`CB:87`, `CB:273-278`). INFERRED: on Android 10+ the number is empty unless the app has `READ_CALL_LOG`. There is no call ID, so concurrent or waiting calls cannot be told apart.

Examples: ringing `+15551234` → `01 00 09 2b 31 35 35 35 31 32 33 34 00 00`; idle → `00 00 00 00 00`.

### 10.5 `/wearable/phone/command` (watch → phone)

Payload = **1 byte**. Only the first byte is read (`CB:188-189`).

| Value | Command | Phone action | Min API | Evidence |
|---|---|---|---|---|
| `0x01` | answer | `TelecomManager.acceptRingingCall()` | 26 | `CB:63`, `CB:192-194`, `CB:113-127` |
| `0x02` | end / reject | `TelecomManager.endCall()` | 28 | `CB:64`, `CB:195-197`, `CB:135-149` |
| `0x03` | silence ringer | `TelecomManager.silenceRinger()` | 23 | `CB:65`, `CB:198-200`, `CB:156-170` |
| other / empty / garbage | — | logged, ignored (tests confirm no throw) | — | `CB:183-186`, `CB:201-206`; `DIFF:3090-3106` |

Needs `ANSWER_PHONE_CALLS` (`CB:110`, `CB:131`). A missing permission is only logged (`CB:120-122`, `CB:142-144`). The same three actions are also exposed through the local AIDL (`endCall`, `acceptRingingCall`, `silenceRinger`: `DIFF:2776-2794`). That is not a wire path.

---

## 11. Phone-local surfaces that are *not* wire protocol (for porters)

| Item | Why it matters | Evidence |
|---|---|---|
| Connection config names `"server"`, `"bluetooth-server"`, `"bluetooth-client:<MAC>"` | How the PR selects transport and role; only one BT thread (`bct`) at a time | `DIFF:2537-2565` |
| `putConnection(ConnectionConfiguration)` AIDL creates a connection | the hook the Wear companion uses to start a link | `DIFF:2927-2933` |
| Terms-of-service consent activity on first pairing (auto-accept option) | local UI gate only, nothing on the wire | `DIFF:165-196` |
| Channel AIDL response parcelables (`statusCode`, `pfd`, `channel`) | SafeParcel fields 1–3, not protobuf | `DIFF:3164-3313` |
| Watch log tags useful for correlating captures: `Wear_Transport`, `WearableBluetooth`, `Wear_TransportWriter`, `Wear_ConnectionMgr`, `WearDataBatching`, `WearNotification`, `WearIoStream` | for S0.5/H1 | `LOG:13,15,26,27,28,29,39` |

---

## 12. PR behaviours that affect wire compatibility (summary)

1. Wrong UUID for Samsung/Pixel-style watches is likely (§2): `BCT:57-58` vs `BUU:32`, `BTC:11-12`.
2. `fromChannelOperator` is always `true`; data is never acked (§9.3).
3. No CLOSE frames on shutdown; no channel cleanup on link loss (§9.3).
4. No state replay (media, calls, notifications) when a node connects (§10.1, §10.2).
5. The client thread does not reconnect, and `bct` is not cleared when it exits, so a second `enableConnection("bluetooth-client:…")` is a no-op until `disableConnection` (`BCT:226-233`; `DIFF:2550`, `DIFF:2581-2589`).
6. The sync table is sent with `getCurrentSeqId` values; the PR's own comment shows earlier uncertainty (`// TODO` removed, `DIFF:2238-2242`).
7. L4 payloads are PR-invented and unverified against a stock watch (§0.3-1).
