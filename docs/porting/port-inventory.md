# S0.4 — Port inventory: microG wearable stack → OpenBridge standalone app

Date: 2026-11-19 · Author: S0.4 agent (Opus 5.5) · Status: planning only, no app code written.

## 0. Sources and how they were read

| Source | Revision | Location |
|---|---|---|
| microG GmsCore | `f686900c68aa84d1605b52304f6615f3593c6f50` (HEAD of default branch, 2026-11-12, shallow clone) | `repos/GmsCore/` |
| microG **Wearable** lib (`org.microg:wearable:0.1.1`, the artifact GmsCore depends on) | `137a09912aaa6d6fbbe6689ecf588059b89ae7a2` (2020-06-25) of https://github.com/microg/Wearable | cloned to my session scratchpad only (the write constraint keeps it out of the workspace). S1.2 must vendor it: `git clone https://github.com/microg/Wearable` |
| Maven artifact `org.microg:wearable:0.1.1` (jar, sources jar, .pom, .module) | Maven Central | scratchpad only. I diffed the sources jar against the git checkout: the `.java` sources and the generated protos are **identical**. |
| PR #3473 | `analysis/pr3473.diff` (3,327 lines, 37 files) | The diff is the authoritative source. See the caveat below. |
| Extracted PR files | `analysis/pr_*.java` | **Caveat:** `pr_BluetoothConnectionThread.java`, `pr_ChannelManager.java`, `pr_MediaBridge.java`, `pr_MessageHandler.java`, `pr_NotificationBridge.java` and `pr_README.md` are **empty (0 bytes)**. The long-named extracts of *modified* files (`…_MessageHandler.java`, `…_NodeDatabaseHelper.java`, `…_WearableImpl.java`, `…_WearableService.java`, `…_WearableServiceImpl.java`, the six `…internal_*Response.java`) are **lossy**: they mix removed and added lines with no +/- markers, so they will not compile. Only the extracts of *new* files are complete, and each starts with a stray `++ b/…` line. Use the diff for anything that was modified. |

**Line-number convention:** `Lnn` for a PR *new* file refers to the line in its `analysis/pr_…<Name>.java` extract. That is the real file line + 1, because of the leading `++ b/…` line. `Lnn` for repo files refers to the file at GmsCore `f686900c` or Wearable `137a0991`.

**PR base vs. GmsCore HEAD.** I compared each file's blob hash in the diff with `git hash-object` at HEAD. Every wearable Java file the PR modifies is **byte-identical at HEAD** (`WearableImpl`, `MessageHandler`, `NodeDatabaseHelper`, `WearableServiceImpl`, the six `*Response.java` files, `core/build.gradle`, `core/AndroidManifest.xml`). The only exception is `WearableService.java`, where HEAD has since added a `FEATURES` array, so the PR hunk at line 25 no longer applies. We do not port that file. Drift in microG-UI and settings files (`SettingsContract.kt`, `SettingsProvider.kt`, `strings.xml`, `nav_settings.xml`, `play-services-core/build.gradle`, its manifest, `vending-app/build.gradle`) does not matter to us. So the "repo + PR" merge is simply "HEAD + diff hunks".

**Reading depth (explicit):**
- **Read in full:** Wearable lib `WearableConnection.java`, `SocketWearableConnection.java`, `SocketConnectionThread.java`, `MessageListener.java`, `ServerMessageListener.java`, `wearable.proto`, `build.gradle`, `.reuse/dep5`. GmsCore `WearableImpl.java`, `MessageHandler.java`, `NodeDatabaseHelper.java`, `DataItemRecord.java`, `DataItemInternal.java`, `ClockworkNodePreferences.java`, `RpcHelper.java`, `CapabilityManager.java`, `ConfigurationDatabaseHelper.java`, `WearableService.java`, both wearable `build.gradle` files and both manifests. PR (new files): `BluetoothConnectionThread.java`, `ChannelManager.java`, `CallBridge.java`, `MediaBridge.java`, `NotificationBridge.java`, `WearableNotificationService.kt`, `WearablePreferences.kt`, the `TermsOfServiceActivity.kt` hunk, `BluetoothConnectionThreadTest.java`, `README.md`. PR (modified files): every hunk for `WearableImpl`, `WearableServiceImpl`, `MessageHandler`, `NodeDatabaseHelper`, `WearableService`, `OpenChannelResponse`, the build files and the manifests.
- **Skimmed** (imports, signatures, grep only): `WearableServiceImpl.java` (507 lines; method list and PR hunks only), `location/WearableLocationService.java` (imports), client-lib `Asset.java`, `ConnectionConfiguration.java`, `NodeParcelable.java`, `MessageEventParcelable.java`, `DataMap.java`, `databundle/DataBundleUtil.java` (imports and public API), `PackageUtils.java` (`firstSignatureDigest` only), `SettingsContract.kt` (`CheckIn` object), `profile/Build.kt` (grep), the generated `MessagePiece.java` (head), `wearable-tools/SocketServer.java` (head), and `CallBridgeTest`/`NotificationBridgeTest` (test names only).
- **Not read:** the AIDL files, the other generated Wire-1 proto classes, `wearable-tools/SocketProxy.java` (line count only), and the PR's `WearableFragment.kt` and resources (diff stats only).
- **Bytecode checks** (`javap`): `wearable-0.1.1.jar` (`AckAsset.<init>` calls `com/squareup/wire/Message."<init>":()V`), the `wire-runtime-1.6.1` `Message` API, and the `wire-runtime-jvm-6.4.6` `Message`/`Wire` API. See §5.

## 1. Where the stack actually lives (corrects the S0.4 brief)

The brief places `SocketWearableConnection`, `WearableConnection` and the protos in GmsCore under `play-services-wearable/`. **They are not in GmsCore.** GmsCore only consumes them through
`implementation "org.microg:wearable:$wearableVersion"` (`repos/GmsCore/play-services-wearable/core/build.gradle:17`, with `wearableVersion = '0.1.1'` at `repos/GmsCore/build.gradle:8`). Their sources are in the separate repo **microg/Wearable**:

```
Wearable/wearable/src/main/java/org/microg/wearable/{WearableConnection,SocketWearableConnection,
          SocketConnectionThread,MessageListener,ServerMessageListener}.java
Wearable/wearable/src/main/protos-repo/wearable.proto            (schema, 159 lines, proto2)
Wearable/wearable/src/main/protos-java/org/microg/wearable/proto/*.java   (Wire 1.6.1 generated, 21 classes)
Wearable/wearable-tools/src/main/java/org/microg/wearable/tools/{SocketServer,SocketProxy}.java
```

The GmsCore side is split into:
- `repos/GmsCore/play-services-wearable/core/src/main/java/org/microg/gms/wearable/`: the **service implementation** (engine, handshake, DBs).
- `repos/GmsCore/play-services-wearable/src/main/…`: the **client library** (public `com.google.android.gms.wearable.*` API, SafeParcelable DTOs, AIDL, and `databundle.proto` with `DataBundleUtil` for `DataMap` serialization).

## 2. File inventory

Legend for the **dependency verdict**:
- **as-is**: copy and keep (header and attribution intact).
- **adapter**: keep the logic and swap the named dependency for a thin interface or POJO of ours.
- **replace**: drop the dependency and write our own equivalent.
- **drop**: not needed in a standalone app.

### 2.1 Transport and wire format (microg/Wearable lib): **port, needed first**

| File (Wearable repo) | LOC | What it does | Depends on | Verdict |
|---|---:|---|---|---|
| `wearable/src/main/protos-repo/wearable.proto` | 159 | proto2 schema: `RootMessage`(4 SetAsset, 5 AckAsset, 6 FetchAsset, 7 Connect, 8 SyncStart, 9 SetDataItem, 10 rpcRequest, 11 Heartbeat, 12 FilePiece, 13 hasAsset, 16 channelRequest), `MessagePiece`, `Request`, `ChannelRequest`/`ChannelControlRequest`/`ChannelData*`, `SyncTableEntry`, `AppKey(s)`, `AssetEntry` | none | **as-is (schema)**. **Regenerate** with modern Wire. Do not copy the Wire-1 generated classes (§5). |
| `wearable/src/main/protos-java/org/microg/wearable/proto/*.java` (21 classes) | 2,331 | Wire **1.6.1** generated code | `com.squareup.wire:wire-runtime:1.6.1` | **replace** (regenerated) |
| `wearable/src/main/java/org/microg/wearable/WearableConnection.java` | 137 | Framing core. `writeMessage(RootMessage)` wraps the bytes in **one** `MessagePiece` (`thisPiece=1,totalPieces=1`, digest = url-safe Base64 SHA-1, no padding; L56-64, `// TODO: cut in pieces`). `readMessage()` reassembles multi-piece messages per `queueId` and verifies the digest (L68-111). `run()` drives the listener (L118-130). | protos, `com.squareup.wire.Wire` (L26 `new Wire()`, L73/106 `wire.parseFrom`), okio | **adapter**: mechanical Wire-API migration (`X.ADAPTER.decode(bytes)`, `msg.encode()`). Swap `System.out` for a logger. |
| `wearable/src/main/java/org/microg/wearable/SocketWearableConnection.java` | 56 | Length-prefixed framing: `writeInt(len)` (big-endian u32) + `MessagePiece` bytes. Rejects len > 20 MiB (L23, L43). | `java.net.Socket`, Wire 1 `new Wire().parseFrom` (L49) | **adapter**: generalise to `StreamWearableConnection(InputStream, OutputStream, Closeable)`. That removes the PR's fake-`Socket` hack (§3.1). |
| `wearable/src/main/java/org/microg/wearable/MessageListener.java` | 82 | Dispatches a `RootMessage` to an `onX()` per populated field (L37-61). `hasAsset` is not dispatched. | protos | **as-is** (field names are unchanged under modern Wire Java codegen) |
| `wearable/src/main/java/org/microg/wearable/ServerMessageListener.java` | 45 | Sends the local `Connect` immediately in `onConnected` (L22-29) and stores the remote `Connect` | protos | **as-is** |
| `wearable/src/main/java/org/microg/wearable/SocketConnectionThread.java` | 100 | TCP server (`ServerSocket(port)`) and client (`127.0.0.1:port`) threads | none beyond above | **as-is → test-only**: the TCP shim for `testserver/` and CI |
| `wearable-tools/src/main/java/org/microg/wearable/tools/SocketServer.java` | 101 | Toy "watch" server built on `ServerMessageListener` | lib | **seed for `testserver/`** |
| `wearable-tools/src/main/java/org/microg/wearable/tools/SocketProxy.java` | 117 | (not read) a logging socket proxy, by name | lib | **seed for `testserver/` MITM logging**. Read it before use. |

### 2.2 Data-layer engine (GmsCore `play-services-wearable/core`): **port with adapters**

All paths below are relative to `repos/GmsCore/play-services-wearable/core/src/main/java/org/microg/gms/wearable/`.

| File | LOC (HEAD) | PR Δ | What it does | Internal deps | microG / GMS plumbing deps → verdict | File verdict |
|---|---:|---|---|---|---|---|
| `WearableImpl.java` | 642 | +123/−2 | God object. Data-item store and sync (`putDataItem` L114-141, `syncToPeer` L238-248, `syncRecordToPeer` L257-277). Asset storage and transfer (`prepareAsset` L143-175, `syncAssetToPeer` L279-298 in 12,215-byte `FilePiece`s, `handleFilePiece` L311-338). Connection registry (`activeConnections` L87, `onConnectReceived` L340-374 also sends `FetchAsset` for missing assets). Listener fan-out (L395-431). RPC send (`sendMessage` L598-622: returns `(generation+527)*31+requestId`). TCP server start on **port 5601** (L80, L508-515). | NodeDatabaseHelper, ConfigurationDatabaseHelper, ClockworkNodePreferences, RpcHelper, MessageHandler, Wearable lib | `PackageUtils.firstSignatureDigest` (L460, 466, 480, 541, 557, 608) → **adapter** (`IdentityProvider`, §4). `RemoteListenerProxy` (L426, 574) → **replace** (in-process listener bus). `IWearableListener`, `DataHolder`, `MessageEventParcelable`, `NodeParcelable`, `PutDataRequest`, `Asset`, `ConnectionConfiguration` → **replace** with Kotlin data classes. `Utils.readStreamToEnd` (L146, L323) → **replace** (`readBytes()`). `androidx.annotation.Nullable` → **as-is**. | **adapter + split**: `ConnectionRegistry`, `DataItemStore`, `AssetStore`, `RpcSender`. Drop the binder-only methods (`getDataItemsAsHolder`, `getDataItemsByUriAsHolder`, `getListener`, `addListener(IWearableListener…)`). |
| `MessageHandler.java` | 180 | +7/−3 | Per-connection protocol state machine. Outbound `Connect{name, id=localNodeId, networkId=config.nodeId, peerAndroidId, unknown4=3, peerVersion=1}` (L55-63). On the peer's `Connect` it sends `SyncStart{receivedSeqId=-1, version=2, syncTable=[cloud→1, local→seq, peer→seq]}` (L69-85). Inbound `SetDataItem` → store (L137-140). `rpcRequest` → message event (L143-163), **answered with a `Heartbeat`** (L159). `FilePiece` → assets. PR: `channelRequest` → `ChannelManager`. | WearableImpl, DataItemRecord | `org.microg.gms.profile.Build.MODEL` (L52) → **replace** (`android.os.Build.MODEL` or a user-set name). **`SettingsContract.CheckIn.ANDROID_ID` (L52)** → **replace**: this is Google **check-in** state, which we don't have (risk-notes §2). `ConnectionConfiguration` → **replace**. | **adapter** (keep the logic close to verbatim) |
| `NodeDatabaseHelper.java` | 297 | +18/−1 | SQLite `node.db` v9: `appkeys`, `dataitems`, `assets`, `assetrefs`, `assetsacls`, `nodeinfo` plus 4 views (L48-66). Upsert by (appkey, host, path) (`putRecord` L134-158). `getModifiedDataItems(node, seqId)` drives sync (L212-215). `getCurrentSeqId` (L237-252). Asset presence and ACLs. `onUpgrade` (L100) drops everything. PR adds `getAllCapabilityItems()`. | ClockworkNodePreferences, DataItemRecord, DataItemInternal | `com.google.android.gms.wearable.Asset` → **replace** (`AssetRef(digest)`) | **as-is** after the Asset swap. Add real migrations later. |
| `DataItemRecord.java` | 188 | 0 | Record ↔ `ContentValues` ↔ cursor ↔ `SetDataItem` proto (`toSetDataItem` L107-129, `fromSetDataItem` L154-171). Sets `AssetEntry.unknown3 = 4` (L122). | DataItemInternal | `DataHolder` (`toEventDataHolder` L70-95) → **drop**. `DataItemParcelable`/`DataItemAssetParcelable` (`toParcelable` L97-105) → **drop**. `Asset` → **replace**. | **adapter** |
| `DataItemInternal.java` | 63 | 0 | `wear://host/path` URI, data bytes, asset map | none | `Asset` → **replace**. `android.net.Uri` → as-is (or `java.net.URI` to make it JVM-testable) | **as-is** after the swap |
| `ClockworkNodePreferences.java` | 62 | 0 | Local **node ID** (random UUID persisted in prefs `cw_node`). Block-allocated `seqId`s. | none | none (SharedPreferences) | **as-is** |
| `RpcHelper.java` | 70 | 0 | Per-target RPC `generation` (persisted, bumped on each process start) and a `requestId` counter. "hi" lane for `com.google.android.wearable.app` + `/s3*`. | none | none | **as-is** |
| `ConfigurationDatabaseHelper.java` | 124 | 0 | `connectionconfig.db`: named connection configs (BT address, type, role, enabled, nodeId). Has an unused `androidId` column. | none | `ConnectionConfiguration` (SafeParcelable) → **replace** with a data class | **adapter**, or **replace** with a 1-row prefs store (we have exactly one watch) |
| `CapabilityManager.java` | 85 | 0 | Capabilities stored as data items `wear:/capabilities/<pkg>/<sigDigest>/<cap>` | WearableImpl, DataItemInternal | `PackageUtils` → **adapter**. `DataHolder`, `CommonStatusCodes`, `WearableStatusCodes` → **replace** (own constants) | **adapter**, phase 2 (the watch may look up phone capabilities) |
| `WearableService.java` | 96 | +12 (hunk no longer applies) | GMS `BaseService` binder host plus `FEATURES` list | — | `BaseService`, `GmsService`, `IGmsCallbacks`, `Feature` → **drop** | **drop**: replaced by our foreground `BridgeService`. The PR's static `getInstance()` singleton pattern is reusable as an idea only. |
| `WearableServiceImpl.java` | 507 | +94/−36 | `IWearableService` binder API for third-party phone apps (56 methods, 25 still "unimplemented" at HEAD) | WearableImpl, CapabilityManager | AIDL, SafeParcelables, `Status` → **drop** | **drop** (reference only, for the semantics of `sendMessage`/`putData`/channel calls) |
| `location/WearableLocationService.java` | 150 | manifest only | Serves phone location to the watch on `/com/google/android/location/fused/wearable` | — | `GoogleApiClient`, play-services-location, `WearableListenerService` → **replace** | **drop for MVP**. Possible later feature (phone GPS for the watch), to be rewritten on `LocationManager`. |

### 2.3 Client-library pieces the engine needs (GmsCore `play-services-wearable/src/main`)

Paths are relative to `repos/GmsCore/play-services-wearable/src/main/`.

| File | LOC | Why it matters | Deps | Verdict |
|---|---:|---|---|---|
| `java/com/google/android/gms/wearable/Asset.java` | 154 | digest/data/fd asset handle used throughout the engine | `org.microg.safeparcel.AutoSafeParcelable`, `PublicApi` | **replace** with `data class AssetRef(digest, data?)` (~30 LOC) |
| `java/com/google/android/gms/wearable/ConnectionConfiguration.java` | 85 | config DTO | SafeParcelable | **replace** (data class) |
| `java/com/google/android/gms/wearable/internal/NodeParcelable.java` | 99 | node DTO | SafeParcelable | **replace** (`data class Node(id, displayName)`) |
| `java/com/google/android/gms/wearable/internal/MessageEventParcelable.java` | 68 | inbound RPC DTO | SafeParcelable | **replace** (`data class MessageEvent(...)`) |
| `java/com/google/android/gms/wearable/DataMap.java` | 463 | `DataMap` model (many Wear OS data items carry DataMap payloads) | `DataBundleUtil`, `android.os.Bundle`, `Asset` | **adapter** (Asset swap). Port when the first feature needs DataMap payloads; S0.1 decides when. |
| `java/org/microg/gms/wearable/databundle/DataBundleUtil.java` | 657 | DataMap ⇄ `DataBundle` proto codec. Already on the **modern Wire API** (`DataBundle.ADAPTER.decode`, L35; `.encode()`, L556). | `databundle.proto`, `android.util.SparseArray`, `Asset`, okio | **adapter** (Asset swap) |
| `proto/databundle.proto` | 33 | DataBundle schema | — | **as-is** (no header; covered by the repo LICENSE, §6) |
| `aidl/**`, other `internal/*Response.java`, `WearableListenerService`, `*ApiImpl` | — | binder client API | — | **drop** |

### 2.4 microG plumbing referenced (GmsCore `play-services-base`)

| Class | Path | Used by | Verdict |
|---|---|---|---|
| `PackageUtils.firstSignatureDigest()` | `repos/GmsCore/play-services-base/core/src/main/java/org/microg/gms/common/PackageUtils.java:97-125` | WearableImpl, CapabilityManager, PR WearableServiceImpl | **adapter** → `IdentityProvider.signatureDigest(pkg)`. Which (package, digest) we claim on the wire is a protocol decision (risk-notes §1.3). |
| `RemoteListenerProxy` | `…/play-services-base/core/src/main/java/org/microg/gms/common/RemoteListenerProxy.java` (138) | WearableImpl | **replace** (no cross-app binder delivery) |
| `Utils.readStreamToEnd` | `…/play-services-base/core/src/main/java/org/microg/gms/common/Utils.java:56` | WearableImpl | **replace** (Kotlin `readBytes()`) |
| `SettingsContract.CheckIn.ANDROID_ID` and `SettingsContract.getSettings` | `…/play-services-base/core/src/main/kotlin/org/microg/gms/settings/SettingsContract.kt` (357) | MessageHandler L52; PR `WearablePreferences` | **replace** (own prefs; see risk-notes §2 for the ID value) |
| `org.microg.gms.profile.Build` / `ProfileManager` | `…/play-services-base/core/src/main/kotlin/org/microg/gms/profile/Build.kt` (104) | MessageHandler L52 (`MODEL`) | **replace** (`android.os.Build.MODEL`) |
| `BaseService`, `GmsService` | `…/play-services-base/core/src/main/java/org/microg/gms/BaseService.java` | WearableService | **drop** |
| `DataHolder` | `…/play-services-base/src/main/java/com/google/android/gms/common/data/DataHolder.java` (577) | WearableImpl, DataItemRecord, CapabilityManager | **replace**: plain `List<DataItemRecord>` |
| `org.microg.safeparcel.*` | external `org.microg:safe-parcel` | all DTOs | **drop** |

No `ktx` helpers are referenced by the wearable core. `play-services-base-core` is on its classpath, but the Java files import none of them.

## 3. Repo HEAD vs. PR #3473: the delta

### 3.1 New files in the PR

| PR file (`analysis/pr3473.diff`, plus the full extract in `analysis/pr_play-services-wearable_core_src_main_java_org_microg_gms_wearable_<Name>.java`) | +LOC | Content | Port verdict |
|---|---:|---|---|
| `core/…/BluetoothConnectionThread.java` | 212 | RFCOMM **server** (`listenUsingRfcommWithServiceRecord("WearOS", a3c87500-8ed3-4bdf-8a39-a01bebede295)`, accept loop handling one connection at a time) and **client** (`createRfcommSocketToServiceRecord` + `connect`). Wraps `BluetoothSocket` in an **unconnected `java.net.Socket` subclass** that overrides only `getInputStream`/`getOutputStream`/`close` (L93-110) so it can reuse `SocketWearableConnection`. The class Javadoc (L31-32) explicitly says this avoids "the Wire 1.x API that is otherwise unavailable at compile time", which corroborates §5. | **adapter**: keep the server/client logic. Drop the Socket proxy in favour of `StreamWearableConnection`. Make the UUID configurable: `5e8945b0-9525-11e3-a5e2-0800200c9a66` is the Samsung "DATA_LAYER" UUID per the feasibility report §3.2 and `repos/wearos-research/docs/btcomm.md:11`. S0.3 decides. |
| `core/…/ChannelManager.java` | 580 | Channel API. OPEN/CLOSE via `ChannelControlRequest{type 1=open, 2=close}`, data via `ChannelDataRequest` in 8 KiB chunks, `ParcelFileDescriptor` pipes for app I/O, `ChannelEventParcelable` events | **adapter → partial rewrite** in S2.4: replace PFD/Parcelables with in-process streams (okio `Pipe`). Logic gaps are listed in risk-notes §1.5. |
| `core/…/CallBridge.java` | 252 | `PhoneStateListener` → `/wearable/phone` payload; `/wearable/phone/command` → `TelecomManager.acceptRingingCall/endCall/silenceRinger` | **platform half: adapter. Wire half: likely replace.** See below. |
| `core/…/MediaBridge.java` | 358 | `MediaSessionManager` (via the NLS component) → `/wearable/media`; `/wearable/media/command` → transport controls and `AudioManager.adjustStreamVolume` | same as CallBridge |
| `core/…/NotificationBridge.java` | 82 | uid → `StatusBarNotification` map; ANCS positive/negative actions | same. `doNegativeAction` has a bug (risk-notes §1.6). |
| `play-services-core/…/wearable/notification/WearableNotificationService.kt` | 158 | `NotificationListenerService` → `/wearable/notification` (posted = type 1, removed = type 2) | same |
| `play-services-core/…/wearable/WearablePreferences.kt`, `WearableFragment.kt`, `consent/TermsOfServiceActivity.kt` (+26/−2), settings, strings, nav XML | ~130 | microG settings UI and the GMS Wearable "TOS" consent dialog shown to third-party client apps | **drop** |
| `core/src/test/…/{BluetoothConnectionThreadTest,CallBridgeTest,NotificationBridgeTest}.java` | 171 | Robolectric tests: UUID constants, `encodeState` round-trips, null/garbage command handling | **adapter** (port alongside their classes) |
| `README.md`, `core/build.gradle` (+junit/robolectric), `core/AndroidManifest.xml` (+BLUETOOTH, BLUETOOTH_ADMIN, INTERNET, ACCESS_NETWORK_STATE) | — | — | reference for the S1.1 manifest |

**Bridge payloads are PR-specific.** All four bridges encode payloads with `java.io.DataOutputStream` in ad-hoc layouts (for example `byte state, UTF number, UTF name` in CallBridge L222-235) and send them as RPCs from **our own package name** (`context.getPackageName()`, CallBridge L274). I found nothing in the PR, in the Wearable lib, or in the HEAD code that shows a stock watch component consuming these paths or formats. Treat them as **placeholders**: keep the Android-side event capture and command dispatch, and take the wire format from S0.1/S0.2 (Samsung plugin evidence).

### 3.2 Modified files (hunks against HEAD)

| File | Change | Port impact |
|---|---|---|
| `WearableImpl.java` | Adds a `bct` field. `enableConnection` accepts `"bluetooth-server"` and `"bluetooth-client:<MAC>"`. `disableConnection` fixes the old `activeConnections.remove(conn)` bug (removing by value instead of key) for the BT names. Adds `getAllConnectedNodes()`, `hasActiveConnection()`, `sendChannelMessage()`, `invokeChannelEvent()`, `getChannelManager()`, `getAllCapabilityInfos()`. Bridges start and stop in the ctor and `stop()`. `sendMessageReceived` **swallows** `/wearable/phone/command` and `/wearable/media/command` before listener fan-out, with no source-package check. `closeConnection` gets a null-check for `sct`. | Take all of it. Move bridge start/stop out of the engine ctor and into the app service. |
| `MessageHandler.java` | `onChannelRequest` → `ChannelManager.handleIncomingChannelMessage(sourceNodeId ?: peerNodeId, req)`. Comment-only edits elsewhere. | take |
| `NodeDatabaseHelper.java` | `getAllCapabilityItems()` (SQL `rtrim/replace` trick to extract the last path segment) | take |
| `WearableService.java` | static `AtomicReference<WearableImpl>` singleton for the in-process NLS | idea only |
| `WearableServiceImpl.java` | implements the channel, call and ANCS binder methods; stubs cloud-sync and storage | drop |
| `internal/{OpenChannel,CloseChannel,GetChannelInputStream,GetChannelOutputStream,ChannelSendFile,ChannelReceiveFile}Response.java` | added SafeParcel fields | drop |

## 4. Proposed Gradle module layout

The pure-JVM modules let the protocol core and `testserver/` run in plain unit tests and CI without Robolectric.

```
settings.gradle.kts
app/                      Android application (com.android.application, Kotlin)
                          - BridgeService (foreground, connectedDevice type), lifecycle, permissions
                          - debug UI (log, connect, node status), DI wiring
                          - NotificationListenerService impl class (registered in the manifest)
                          - deps: :core:datalayer, :core:transport-bt, :core:bridges
core/transport/           **JVM library** (kotlin("jvm") + com.squareup.wire)
                          - src/main/proto/wearable.proto            ← vendored from microg/Wearable
                          - org.openbridge.transport: WearableConnection, StreamWearableConnection,
                            MessageListener, ServerMessageListener, TcpConnectionThread
                          - unit tests: framing, multi-piece reassembly, digest (recorded byte streams)
core/transport-bt/        Android library: BluetoothConnectionThread (RFCOMM client/server, UUID param)
                          - deps: :core:transport
core/datalayer/           Android library: the engine
                          - DataLayerEngine (split WearableImpl), MessageHandler, NodeDatabaseHelper,
                            DataItemRecord, DataItemInternal, ClockworkNodePreferences, RpcHelper,
                            ConfigStore, CapabilityManager, AssetStore, ChannelManager (S2.4)
                          - IdentityProvider (local name, peerAndroidId, package/signature identity)
                          - DataLayerListener (in-process replacement for IWearableListener)
                          - optional later: DataMap + DataBundleUtil + databundle.proto
                          - deps: :core:transport
core/bridges/             Android library: notification / media+volume / call bridges
                          - each bridge = PlatformSource (Android API capture) + Codec (wire format from S0.1)
                          - deps: :core:datalayer (via a narrow `MessageSender` interface)
testserver/               **JVM application**: fake watch node over TCP (and later an RFCOMM shim)
                          - seeded from wearable-tools SocketServer/SocketProxy; scripted scenarios
                          - deps: :core:transport
```

Notes:
- PLAN.md S1.2 says `app/transport`. I recommend `core/transport` (+ `core/transport-bt`) instead so that the JVM-only split is possible. S1.1 should create the modules above.
- Wire: use the **Wire Gradle plugin with `java {}` output** for the first port, so the ported Java call sites (`new RootMessage.Builder()…`, public final fields such as `message.connect`, positional ctors such as `new AckAsset(digest)`) compile with minimal edits. GmsCore itself uses Wire **6.4.6** with this plugin (`repos/GmsCore/build.gradle:34,69`), which makes it a known-good choice. Switch to Kotlin codegen later if wanted. The on-wire bytes do not change between Wire versions (both are proto2).
- Package rename: move `org.microg.wearable` and `org.microg.gms.wearable` to `org.openbridge.*`. Keep the original copyright lines (§6).

## 5. Wire 1.x vs. modern Wire (blocking finding for S1.2)

- `org.microg:wearable:0.1.1` is compiled against **Wire 1.6.1** (`.pom`/`.module` require `wire-runtime:1.6.1`). By `javap`, its proto classes call `com.squareup.wire.Message.<init>()V`, and `WearableConnection` uses `new com.squareup.wire.Wire()` and `Wire.parseFrom(byte[], Class)`.
- GmsCore resolves **`wire-runtime` 6.4.6** (`repos/GmsCore/build.gradle:34`; for example `play-services-core/build.gradle:18`). In 6.4.6, `Message` has only the ctor `Message(ProtoAdapter, ByteString)`, and `com.squareup.wire.Wire` has only `get(T,T)` (no ctor, no `parseFrom`). GmsCore's own code calls `announceMessage.encode()` (`WearableImpl.java:286`), which exists only in Wire ≥ 2.
- **Inference (not runtime-tested):** in a GmsCore build, the first construction of any `org.microg.wearable.proto` message, or class init of `WearableConnection`, should fail with `NoSuchMethodError`. That would mean the HEAD TCP path does not work in current microG. The PR author's comment (BluetoothConnectionThread L31-32) shows awareness of the mismatch.
- **Consequence for us:** do not depend on `org.microg:wearable:0.1.1`. Vendor `wearable.proto`, regenerate it, and port the 5 lib classes (~420 LOC) to the new API. Call-site changes: `new Wire().parseFrom(b, X.class)` → `X.ADAPTER.decode(b)`, `toByteArray()` → `encode()`. Field names, Builders and positional ctors stay the same under Wire Java codegen. Repeated fields become never-null (`syncStart.syncTable != null` checks become no-ops).

## 6. License verification

- **GmsCore**: the root `LICENSE` is the Apache License 2.0. `LICENSES/` contains `Apache-2.0.txt`, `CC-BY-4.0.txt` and `CC0-1.0.txt`. The README says "Copyright 2013-2025 microG Project Team, Licensed under the Apache License, Version 2.0". There is **no `NOTICE` file**, so no NOTICE text has to be propagated.
- **Header scan** of `repos/GmsCore/play-services-wearable/**` (`*.java, *.kt, *.proto, *.aidl, *.gradle, *.xml`): **81** files carry the long-form Apache-2.0 header and **3** carry `SPDX-License-Identifier: Apache-2.0`. **39** have no header: 38 `.aidl` files (dropped) and `src/main/proto/databundle.proto` (ported; covered by the repo-level LICENSE). Every Java file we plan to port carries an Apache-2.0 header. Their copyright lines are "microG Project Team", 2013-2019.
- **microg/Wearable**: `LICENSES/Apache-2.0.txt`. Every hand-written source (`wearable/src/main/java/**`, `wearable.proto`, the tools) has `SPDX-License-Identifier: Apache-2.0` and "SPDX-FileCopyrightText: 2015, microG Project Team". `.reuse/dep5` declares the generated `protos-java/*` as Apache-2.0. The POM declares Apache-2.0.
- **PR #3473 new files**: `BluetoothConnectionThread`, `CallBridge`, `MediaBridge`, `NotificationBridge`, the 3 tests, `WearableNotificationService.kt` and `WearablePreferences.kt` carry `SPDX-License-Identifier: Apache-2.0` ("2026 microG Project Team"; `WearablePreferences` says 2025). `ChannelManager` carries the long-form Apache-2.0 header ("Copyright (C) 2026 microG Project Team"). The PR was **closed unmerged**, and the copyright line names the microG team rather than the actual contributor. The per-file Apache-2.0 grant is explicit, but provenance should be recorded: keep the PR URL and note that `analysis/pr3473.diff` lacks the head commit SHA. S1.2 should record the head SHA from GitHub when it vendors the code.
- **Obligations when porting** (Apache-2.0 §4): ship `LICENSES/Apache-2.0.txt`, keep every existing copyright and license header, add a "Modified by OpenBridge contributors, <year>" line to every file we change (renames count), and add a top-level `NOTICE`/`THIRD_PARTY.md` listing microG GmsCore @ `f686900c`, microg/Wearable @ `137a0991`, and PR #3473 as origins. No GPL/LGPL code is involved. Our app can itself be Apache-2.0 or any compatible license.

## 7. Porting order

| # | Step | Files | Gate / test |
|---|---|---|---|
| 1 | `core/transport`: vendor `wearable.proto`, regenerate with Wire; port `WearableConnection`, `StreamWearableConnection` (ex-Socket), `MessageListener`, `ServerMessageListener`, `TcpConnectionThread` | §2.1 | unit tests: length prefix, 20 MiB cap, single and multi-piece reassembly, digest mismatch, out-of-order piece |
| 2 | `testserver/` (can run in parallel with 3) | `SocketServer`/`SocketProxy` seeds | phone engine ↔ testserver over TCP on the JVM |
| 3 | `core/datalayer` minimum: `ClockworkNodePreferences`, `RpcHelper`, `IdentityProvider`, `MessageHandler`, `NodeDatabaseHelper` + `DataItemRecord` + `DataItemInternal` (needed immediately: the peer starts sync right after `Connect`), slim `DataLayerEngine` (registry, `sendMessage`, `syncToPeer`, inbound RPC → listener) | §2.2 | integration test against the testserver: Connect ↔ Connect, SyncStart exchange, RPC both ways |
| 4 | `core/transport-bt`: RFCOMM client+server, UUID configurable (S0.3) | PR BluetoothConnectionThread | **H2 / gate G1** on hardware |
| 5 | Assets: `prepareAsset`, `syncAssetToPeer`, `handleFilePiece`, `FetchAsset` on connect; `CapabilityManager` | WearableImpl L143-338, L355-373 | testserver asset round-trip |
| 6 | `core/bridges`: port the Android capture side of Notification/Media/Call; plug in codecs from S0.1/S0.2 | PR bridges + NLS | H3 |
| 7 | `DataMap` + `DataBundleUtil` + `databundle.proto`, if S0.1 shows DataMap payloads. They may be needed as early as step 6. | §2.3 | codec golden tests |
| 8 | `ChannelManager` rewrite (S2.4), needed for tethering (S4.x) | PR ChannelManager | testserver channel tests |

## 8. LOC summary (details in risk-notes §3)

Source lines to bring over before stripping: ≈ **5,200** (≈ 5,800 when the replaced DTOs and the PR tests are counted, as in risk-notes §3). That is transport lib 579 (incl. proto), engine ≈ 1,860 (HEAD 1,711 + PR deltas), PR BT + channels ≈ 792, PR bridges ≈ 850, and optional DataMap/DataBundle ≈ 1,153. After stripping binder, Parcelable and DataHolder code, expect ≈ **3,600 ported LOC without DataMap, or ≈ 4,700 with it**. On top of that comes ≈ **1,300–1,800 new LOC**, excluding tests (adapters, app service and UI, testserver). Generated Wire code is not counted.
