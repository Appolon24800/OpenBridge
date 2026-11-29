# S0.4 — Porting risk notes

Companion to `docs/porting/port-inventory.md` (read its §0 for sources, revisions and reading depth). Paths are relative to the workspace. `Lnn` follows the inventory's line-number convention.

## 1. Where the code is most coupled to microG internals (ranked)

| Rank | Area | Coupling | Severity for us | Mitigation |
|---|---|---|---|---|
| 1 | **Wire runtime** (`org.microg:wearable:0.1.1` protos and `WearableConnection`) | Built for Wire **1.6.1**; GmsCore resolves Wire **6.4.6** (inventory §5). By bytecode inspection, the lib calls `Message.<init>()V` and `new Wire()`/`Wire.parseFrom`, none of which exist in 6.4.6. | **Blocking** if we reused the artifact. Low once we regenerate. | Vendor `wearable.proto`, regenerate with the Wire plugin (`java {}`), and port the 5 lib classes (~420 LOC). Not runtime-tested. |
| 2 | **`WearableImpl` god object** (`repos/GmsCore/play-services-wearable/core/src/main/java/org/microg/gms/wearable/WearableImpl.java`, 642 LOC) | 8 plumbing deps: `PackageUtils`, `RemoteListenerProxy`, `Utils`, `DataHolder`, `IWearableListener`, the `MessageEventParcelable`/`NodeParcelable`/`PutDataRequest`/`Asset`/`ConnectionConfiguration` SafeParcelables, and the binder listener model with `IntentFilter` matching (L399-431). | High effort, low technical risk | Split into registry, data-item store, asset store and RPC sender. Replace the listener model with an in-process `DataLayerListener`. |
| 3 | **App identity on the wire** (`PackageUtils.firstSignatureDigest`: WearableImpl L460/466/480/541/557/608, CapabilityManager L51/71) | In microG, every `Request.packageName/signatureDigest`, `SetDataItem.packageName/signatureDigest` and `AppKey` describes the **phone-side client app** that called the GMS API (for example the Samsung plugin), and microG relays on its behalf. A standalone app has no such caller, so the PR bridges send with **our own** package (`CallBridge` L274, `MediaBridge` L249, `WearableNotificationService` `sendToWearable`). Watch-side Wear OS routes RPCs and data items to apps by package (and signature for data items). Traffic stamped with an identity no watch app owns is very likely dropped. | **High, semantic.** This is the deepest coupling: it is an assumption about the calling model, not a library. | `IdentityProvider` that lets each bridge choose (package, digest) per path. S0.1/S0.2/S3.x must establish which identities the stock watch components expect (from HCI captures in H1 and the Samsung plugin code). Inbound: accept RPCs addressed to any package and route them internally. |
| 4 | **Handshake constants** (`MessageHandler.java` L55-63, L74-81) | `Connect{peerVersion=1, unknown4=3}` with `peerMinimumVersion` and `peerAndroidId` taken from microG check-in (§2). `SyncStart{version=2, receivedSeqId=-1, table=[cloud,local,peer]}`. Every inbound RPC is answered with a `Heartbeat` (L159). These are 2015-era values from microG reverse engineering. | Medium–High: a modern watch may reject `peerVersion` below its minimum | Make them configurable. Set them from H1 captures of a stock phone's `Connect`/`SyncStart` (S0.1 handshake doc). |
| 5 | **ChannelManager** (PR, `analysis/pr_…_ChannelManager.java`) | Tied to `ParcelFileDescriptor` pipes and `ChannelParcelable`/`ChannelEventParcelable`, and through `WearableImpl.invokeChannelEvent` to the binder listeners. Logic gaps: **(a)** it never sends a `ChannelDataAckRequest` for inbound data (`handleIncomingData` L429-477), so a peer that waits for acks will stall. **(b)** Locally opened and peer-opened channels share one `channelId` map, and `fromChannelOperator` is ignored on receipt (L383-427), so ids can collide. **(c)** The control-type values 1=open and 2=close are unverified (L53-54). **(d)** Channel `Request`s carry no `requestId`, `generation`, `packageName`, `version` or `origin` (L564-575). **(e)** Channel `Request.path` is `""` for close. | Medium now, **High for tethering** (S4.x depends on channels) | Treat it as a reference and rewrite it in S2.4 against captures. Port its tests to the testserver. |
| 6 | **Bridges** (PR `CallBridge`, `MediaBridge`, `NotificationBridge`, `WearableNotificationService.kt`) | Static singletons started from the `WearableImpl` ctor. `MediaBridge` hardcodes the NLS class name `org.microg.gms.wearable.notification.WearableNotificationService` (L73-74). The NLS reaches the engine through the static `WearableService.getInstance()`. The wire formats are custom `DataOutputStream` layouts with no evidence a stock watch consumes them (inventory §3.1). | High (formats), low (Android side) | Keep the capture and dispatch code. Codecs come from S0.1. Inject the engine instead of using statics. |
| 7 | **`MessageHandler` → microG settings** (L52) | `SettingsContract.getSettings(…CheckIn…ANDROID_ID…)` (a content-provider query into microG's `SettingsProvider`) and `org.microg.gms.profile.Build.MODEL` (the spoofed device profile) | Low effort, see §2 for semantics | Replace with `IdentityProvider` |
| 8 | `DataItemRecord` / `CapabilityManager` → `DataHolder`, status codes | Only used for binder responses | Low | Drop those methods |
| — | Least coupled | `ClockworkNodePreferences`, `RpcHelper`, `NodeDatabaseHelper`, `ConfigurationDatabaseHelper`, `DataItemInternal` (only the `Asset` DTO) | Low | Near-verbatim port |

### 1.1 Latent defects to fix during the port (they are not microG coupling, but they will bite)

- **Concurrent writes can corrupt framing.** `WearableConnection.writeMessage` → `SocketWearableConnection.writeMessagePiece` issues `writeInt` and then `write` with no lock. Writers include the connection thread (heartbeat replies, sync), bridge callbacks (telephony and media threads), and one forwarder thread per channel (`ChannelManager.startOutputForwarder`). Interleaved frames would desync the stream. Fix: one writer queue or a `synchronized` write per frame.
- **`activeConnections` is a plain `HashMap`** (WearableImpl L87), mutated and read from several threads. Use `ConcurrentHashMap`.
- **NPE paths:** `syncRecordToPeer`/`syncAssetToPeer` call `activeConnections.get(nodeId).writeMessage(...)` (L270, 284, 293, 297) with no null check. `closeConnection` then calls `connection.close()` on a possibly-null value (L577-581).
- **No outbound piece splitting** (`WearableConnection` L58 `// TODO: cut in pieces`): every message goes out as one piece. The watch's maximum piece size is unknown. Our own inbound cap is 20 MiB (`SocketWearableConnection` L23).
- **BT server handles one connection at a time** synchronously, and `WearableImpl` holds a single `bct` slot. There is no reconnect or backoff (that is S1.4 work).
- **`NotificationBridge.doNegativeAction`** (L76-90) calls `NotificationManager.cancel(tag, id)`, which only cancels the caller's *own* notifications. Dismissing another app's notification needs `NotificationListenerService.cancelNotification(key)`.
- **`sendMessageReceived` command interception** (PR WearableImpl hunk) matches on path only. Any node or package can trigger call and media commands. Acceptable with a single bonded watch, but log the source.
- **Platform API churn:** `PhoneStateListener` is deprecated on API 31+ (use `TelephonyCallback`). `onCallStateChanged`'s number is empty without `READ_CALL_LOG`. `MEDIA_CONTENT_CONTROL` (in the PR manifest) is signature/privileged and unnecessary when `getActiveSessions` is given our NLS component.
- **`NodeDatabaseHelper.onUpgrade`** (L100) drops all tables, which loses the sync state (seqIds) and forces a full resync after any schema bump.

## 2. Google account / auth-state references (we run accountless)

Searched with grep (`account|auth|checkin|androidId|cloud|consent|tos|com.google.android.wearable.app`) over `repos/GmsCore/play-services-wearable/core/src`, the client-lib `org/microg` sources, and the `+` lines of `analysis/pr3473.diff`. Results:

| Where | What | On the wire? | Accountless handling |
|---|---|---|---|
| `MessageHandler.java:52` | `Connect.peerAndroidId` = microG **check-in Android ID** (`SettingsContract.CheckIn.ANDROID_ID`, defined in `repos/GmsCore/play-services-base/core/src/main/kotlin/org/microg/gms/settings/SettingsContract.kt`, `object CheckIn`). The Android ID that Google check-in assigned to the device. | **Yes**: field 3 of the `Connect` sent at session start | **The only auth-state dependency on the transport path.** We have no check-in, so the options are (a) a random persisted 64-bit value, (b) `0`, or (c) the value the stock phone sent, read from an H1 capture. It is unknown whether the watch checks it against the original phone or account (`repos/wearos-research/docs/logging.md` lists a `Wear_AccountMatching` log tag, which suggests account matching exists somewhere in setup). Treat it as an open question for S0.1/S3.1. |
| `MessageHandler.java:78` | `SyncStart` table entry `"cloud" → 1` | Yes | A cloud-sync pseudo-node (Google account-backed data-item cloud sync). Keep microG's value at first and verify against captures. Do not implement cloud sync. |
| `RpcHelper.java:37` | Special lane for `com.google.android.wearable.app` (the Google Wear OS companion app) paths `/s3*` | Affects `generation` bookkeeping only | Harmless. Keep it, and possibly extend it to whatever identity we adopt (§1 rank 3). |
| `WearableService.java:33-67` | GMS feature flags such as `wear_fast_pair_account_key_sync`, `wear_consent*`, `carrier_auth`, `wear_consents_per_watch` | No (binder `ConnectionInfo` only) | Dropped with the file |
| `WearableServiceImpl.java:230-260` (+PR hunks) | Cloud-sync opt-in and setting stubs | No | Dropped |
| PR `TermsOfServiceActivity.kt`, `WearablePreferences.kt`, `SettingsContract.Wearable.AUTO_ACCEPT_TOS` | GMS Wearable **TOS consent** dialog for client apps | No | Dropped. It is not account-related. |
| `ConfigurationDatabaseHelper.java:43` | Unused `androidId` column | No | Drop the column |

**Not found** in any file we port: `AccountManager`, OAuth or auth tokens, Google sign-in, DroidGuard/SafetyNet, or cryptographic peer authentication. The data-layer session as microG implements it has **no crypto handshake**. Account-related behaviour lives **on the watch side**: account transfer during first setup, and any account matching. microG never implemented those, so S0.2 (Samsung setup flow) and S3.1 (host adoption) own that risk.

## 3. Estimated LOC to port

| Group | Source LOC (input) | Expected LOC after port | Basis |
|---|---:|---:|---|
| Transport lib (`WearableConnection`, `SocketWearableConnection`→`Stream…`, `MessageListener`, `ServerMessageListener`, `SocketConnectionThread`) | 420 | ~380 | mechanical Wire-API migration |
| `wearable.proto` (vendored; generated code not counted) | 159 | 159 | as-is |
| Engine at HEAD (9 files: WearableImpl 642, NodeDatabaseHelper 297, DataItemRecord 188, MessageHandler 180, ConfigurationDatabaseHelper 124, CapabilityManager 85, RpcHelper 70, DataItemInternal 63, ClockworkNodePreferences 62) | 1,711 | ~1,350 | minus ~250 binder/DataHolder/Parcelable code and ~100 replaced plumbing |
| PR deltas to the engine (WearableImpl +123, MessageHandler +7, NodeDatabaseHelper +18) | ~150 | ~120 | |
| DTO replacements (Asset 154, ConnectionConfiguration 85, NodeParcelable 99, MessageEventParcelable 68) | 406 | ~120 | Kotlin data classes |
| PR `BluetoothConnectionThread` | 212 | ~150 | Socket proxy removed |
| PR `ChannelManager` | 580 | ~450–600 | partial rewrite (§1 rank 5) |
| PR bridges + NLS (Call 252, Media 358, Notification 82, NLS 158) | 850 | ~600 + 100–300 codecs | codecs depend on S0.1 |
| *Optional:* `DataMap` 463 + `DataBundleUtil` 657 + `databundle.proto` 33 | 1,153 | ~1,100 | Asset swap only |
| PR tests (3 files) | 171 | ~150 | |
| **Total ported** | **≈ 5,800 read in** | **≈ 3,600 without DataMap / ≈ 4,700 with** | |
| New code (not a port): `IdentityProvider`, listener bus, config store, foreground service, permissions/onboarding, debug UI, testserver | — | ≈ 1,300–1,800 | excludes tests |

Effort signal: the code is small. The schedule risk lies in rank 3 (identity) and rank 4 (handshake constants), which only hardware captures (H1/H2) can resolve, not in the volume of the port.

## 4. Open questions handed to other steps

1. Which (packageName, signatureDigest) does each watch-side feature expect? → S0.1, S0.2, S3.3
2. Real `Connect` and `SyncStart` field values from a stock phone, including `peerAndroidId`, `peerVersion`, `peerMinimumVersion` and `networkId` → S0.1 (from H1)
3. RFCOMM UUID and role: does the phone connect, or does the watch? Which UUID (`5e8945b0…` or `a3c87500…`)? → S0.3
4. Does the watch require `ChannelDataAckRequest` flow control? What are the real control-type values? → S0.1, S2.4
5. Bridge payload formats and paths actually used by Samsung's plugin and the watch → S0.1/S0.2 (the PR's `/wearable/*` formats are placeholders)
