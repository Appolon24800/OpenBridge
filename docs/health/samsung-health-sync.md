# Samsung Health sync from the watch to its phone

Recorded 2026-11-29 by a research pass over the watch's Samsung Health app
(`analysis/watch/apk/SamsungHealthWear.apk`, `com.samsung.android.wear.shealth` 7.1.4.001). No message of
this protocol was ever captured. Every statement about message contents comes from decompiled code, and three
coroutines of the sync did not decompile (listed in `N` under "What could not be read"). Raw extracts with line numbers:
`analysis/health/samsung-health-sync-notes.md`, alias `N` below. OpenBridge implements the phone side
since 2026-11-29 (section 9) and ran it on the watch the same day (section 6a): the first data chunk
arrived at 17:56, 859 rows from 93 tables, after the channel protocol of the transport was corrected. The
rows are kept in a capture file; nothing writes them into Health Connect yet. The list of what the sync
carries, metric by metric, is [watch-metrics.md](watch-metrics.md).

Aliases used in the evidence column:

| Alias | Meaning |
| --- | --- |
| `S` | `analysis/watch/jadx/SamsungHealthWear/sources` (watch's Samsung Health, jadx output, `--no-res`) |
| `M` | `aapt2 dump xmltree` of the same APK, `analysis/watch/jadx/SamsungHealthWear-manifest.txt`, line numbers of the dump |
| `W` | `captures/2026-11-29_health-sync/watch-wearable-service-1640.txt`, the watch's WearableService dump taken 2026-11-29 16:40 |
| `G` | `analysis/watch/jadx/GmsCore-full/sources` (watch's Play services 26.45.31, jadx output) |
| `N` | `analysis/health/samsung-health-sync-notes.md` |

Class names are obfuscated (`defpackage`). The names are exact as decompiled. `S/defpackage/` files are R8
output that merges many classes into one file, so a line range is given for every citation.

## Summary

1. The watch's Samsung Health syncs with the phone's Samsung Health app, package `com.sec.android.app.shealth`,
   certificate digest `9741a0f330dc2e8619b76a2597f308c37dbe30a2`. It finds the phone by the Wearable capability
   `samsung_health_wearable_interaction_protocol` and by nothing else.
2. The watch app declares that phone app as its trusted peer in its manifest. Its own code never reads the
   package or the digest of the other side. Play services does the scoping: a capability record, a message or
   a data item reaches Samsung Health only under the watch app's own app key or under the key of a peer that
   both sides declared trusted.
3. The sync code needs no Samsung account and no paired-phone state. It needs the watch's own setup wizard
   finished, kids mode off, and a node that Play services reports as nearby.
4. Everything is text. A data message is one JSON object (`gmf`) whose `body` is gzip then base64 of a JSON
   array. There is no encryption in the app layer and no key. The only negotiated option is
   `protocol_feature.blob_compression` in the phone's capability.
5. Two paths carry the protocol: `/samsung_health/capability` for the capability JSON in both directions, and
   `/samsung_health/wearable_message/<sequence>` for everything else. Transports are MessageClient when the
   compressed body is under 92160 characters, otherwise a ChannelClient channel that carries one line.
6. The handshake is the capability exchange. The phone's capability must be a JSON object and must contain
   `sync_address.common_sync`: the watch addresses all its sync messages to that string. Once the watch has
   it, the node is connected, and the watch starts a sync run by itself when its data sync manager exists.
7. A run is REQUEST_DATA, then SYNC_DATA chunks until `is_last_chunk` is true, then LOG_DATA. Every watch
   message is a `REQUEST` and waits for a `RESPONSE` with the same `sequence_num` whose `message_info[0]`
   starts with the key `action` and carries the same action. The phone can start a run itself with a
   `REQUEST_DATA` or `CHECK_STATUS` request.
8. The data is whole table rows of Samsung Health's own store, one JSON object per row with the column names
   as keys. 91 data types go through, each with a history window of 1 to 35 days or no limit. Times are
   epoch milliseconds.
9. The raw continuous tables stay on the watch: `com.samsung.wear.heart_rate.continuous_raw`,
   `com.samsung.wear.stress.continuous_raw`, `com.samsung.wear.spo2.continuous_raw`,
   `com.samsung.wear.sleep.raw`, `com.samsung.wear.hrv.raw` and 23 more `com.samsung.wear.*` tables. The
   daily summaries, `com.samsung.health.sleep_stage`, snoring, the vitality and vitals scores, insight
   messages and the social tables stay too.
10. For OpenBridge: publish one capability record, send one capability JSON, answer three request kinds and
    send two. Six message types carry the data. The first capture has to settle which app key the watch
    accepts (section 7).

## 1. What the watch needs from the phone

### 1.1 How the watch finds its phone

| Fact | Evidence |
| --- | --- |
| It asks the Capability API for all capabilities and keeps only the one named `samsung_health_wearable_interaction_protocol`. Other names are logged as "Not support capability". | `S/defpackage/h9c.java:877-892` (`h9c.z`); the lookup itself at `h9c.java:614-628` (`h9c.r`), result handler `S/defpackage/mq2.java:191-210` |
| The lookup runs when the listener service starts, on every capability change, and from a WorkManager worker. | `S/defpackage/lz6.java:64-75` and `S/defpackage/vlf.java:53-61` (start), `S/com/samsung/android/wear/shealth/message/listenerservice/WearOsListenerService.java:112-137` (change), `S/com/samsung/android/wear/shealth/message/restrictedconnection/RestrictedWorker.java:40` |
| With the feature `nearby_node_only` on, the capability query uses filter 1 and nodes that are not nearby are skipped. The default of the feature is on. | `S/defpackage/h9c.java:617-623`, `919-920`; default `S/defpackage/mn0.java:96`; filter 1 is `FILTER_REACHABLE` in `repos/GmsCore-wearos/play-services-wearable/src/main/java/com/google/android/gms/wearable/CapabilityApi.java:75`; `isNearby` is field `m` of the node class `S/defpackage/kfg.java:13`, `36` |
| OpenBridge's node is nearby on this watch. | `W:365-366`: `OpenBridge : 23e5c93d : 1 : true : false` |
| Today the watch sees the capability on its own node only. OpenBridge advertises nothing under Samsung Health. | `W:1563-1565`, `W:1560-1562` |
| The listener service is bound for `CAPABILITY_CHANGED` with no path, for `MESSAGE_RECEIVED` and `CHANNEL_EVENT` under the prefix `/samsung_health/`, and for `DATA_CHANGED` on two fixed paths (section 2.1). | `M:2409-2542` |

### 1.2 The trusted peer

| Fact | Evidence |
| --- | --- |
| The watch app is a standalone Wear OS app: `com.google.android.wearable.standalone = true`. | `M:211-212` |
| Its manifest declares `wear-trusted-peer-packages = com.sec.android.app.shealth:9741a0f330dc2e8619b76a2597f308c37dbe30a2`. | `M:272-274` |
| The watch's Play services hold the same pair: `AppKey[com.samsung.android.wear.shealth,9ca5170f...]` trusts `AppKey[<hidden#3c472239>,9741a0f3...]`. | `W:448` |
| The digest `9741a0f3...` is also the trusted peer of `com.samsung.android.shealthmonitor`, so it is the certificate of Samsung Health and Samsung Health Monitor on the phone. | `W:451` |
| Play services read the metadata as a comma separated list of `package:digest` pairs, publish the local map in the `/trusted_packages` data item, read the peer's map, and keep a pair only when each side lists the other. Then it renames the peer's data to the local app key. | `G/defpackage/dgin.java:28` (path), `108-150` (parse), `408-437` (peer map), `449-489` (mutual check and rename); renames in `G/defpackage/deld.java:1250-1262` |
| Samsung Health's own code never reads the package name or the certificate digest of the peer. The node is used for its id, its display name and `isNearby`. A grep for the digest over `S`, `G` and the WearServices sources finds nothing. | `S/defpackage/h9c.java:916-918`, `S/defpackage/tlf.java:27`, `51-55`; no hit for `9741a0f330dc2e8619b76a2597f308c37dbe30a2` |
| On 2026-11-29 16:40 OpenBridge's node was a processed trusted peer for the WCS extension pair only. | `W:443-444`, `W:454-458` |

Inferred, not verified, for OpenBridge. Two ways exist to pass the scoping:

- Option A, the watch app's own key. Publish the capability record under
  `wear://<OpenBridge node>/capabilities/com.samsung.android.wear.shealth/9ca5170f381919dfe0446fcdab18b19a143b3163/samsung_health_wearable_interaction_protocol`
  and send every message with `packageName` `com.samsung.android.wear.shealth` and `signatureDigest`
  `9ca5170f381919dfe0446fcdab18b19a143b3163`. That is how Google's fitness sync is addressed in
  `docs/health/google-fitness-sync.md` section 5 (steps 1 and 4), and how a stock phone addresses its own
  app on the watch.
- Option B, the stock emulation. Publish the record under
  `.../capabilities/com.sec.android.app.shealth/9741a0f330dc2e8619b76a2597f308c37dbe30a2/samsung_health_wearable_interaction_protocol`,
  publish a `/trusted_packages` item with one entry (`com.sec.android.app.shealth` with digest `9741a0f3...`
  trusts `com.samsung.android.wear.shealth` with digest `9ca5170f...`), and send the messages as
  `com.sec.android.app.shealth` with digest `9741a0f3...`. The format of the item is in
  `docs/samsung/companion-identity.md` section 2, and `CompanionAdvertiser.kt` already builds one for the
  plugin.

Option A needs one record and no trust. Option B is what the stock phone does. The evidence that A works is
indirect: `companion-identity.md` section 6 notes that the watch reads a capability record under its own app
"without any trust rule", and the WCS extension accepted OpenBridge's record under the plugin's key once the
trust item was published (section 4a of the same document).

OpenBridge implements option B, because that is the pattern this watch already accepted for the WCS pair:
the record under `com.sec.android.app.shealth` and the trust item are `CompanionProfile.SAMSUNG_HEALTH`
(`core/datalayer/.../companion/CompanionProfile.kt`), and the messages go out as
`SamsungHealth.PHONE`. Option A is the fallback: change the capability of the profile to
`Capability(SAMSUNG_HEALTH_WATCH, SAMSUNG_HEALTH_SYNC)` and pass `identity = SamsungHealth.WATCH` to
`SamsungHealthSync`. The first capture tells which one the watch takes (section 7, first row).

### 1.3 Account and phone state

| Fact | Evidence |
| --- | --- |
| The sync path never checks an account. A grep for `account` over the 24 classes of the sync finds imports of `IdentityApiContract` constants, a `ChildAccountModeStrategy` string and a `GET_ACCOUNTS` permission helper, both in unrelated parts of merged files. | grep over `S/defpackage/{ie2,koa,ge2,fd2,j49,y38,nf4,a50,ha8,dr,ce2,h9c,lz6,jmf,gmf,rlf,ry6,tlf,kz6,v7c,ws,qs,ed2,dg9}.java`; the hits at `S/defpackage/a50.java:218` and `S/defpackage/v7c.java:1005-1006` |
| The watch's own setup wizard must have run (`setup_wizard_has_run == 1`), else the capability change is dropped with "OOBE is not Completed". | `S/defpackage/h9c.java:952-955`, `S/defpackage/rlf.java:211-214` |
| Kids mode (`setting_kids_mode_state == 1` or the test feature) switches to the restricted protocol on `/samsung_health/restricted_message` and `/samsung_health/restricted_capability`. That path was not read. | `S/defpackage/h9c.java:896`, `921-949`; `S/defpackage/rlf.java:123-189`; `S/defpackage/tlf.java:42-91` |
| The node must be nearby (section 1.1). No other property of the node or of the phone is read. | `S/defpackage/h9c.java:914-920` |
| No check that the phone is the paired one. The node id of the phone is only used as a key for the preferences and as the target of messages. | `S/defpackage/lz6.java:32-62`, `S/defpackage/jmf.java:196-203` |

### 1.4 What starts a sync run

| Trigger | Evidence |
| --- | --- |
| Connect. When the node becomes connected, the data sync manager requests a run with the trigger `CAPABILITY_CHANGE`. | `S/defpackage/ce2.java:27-86` (`ie2.b(e2b.F)` at line 85), `S/defpackage/ie2.java:42-53` |
| A local write, per module. The repositories call `ie2.b(module)` after they insert, when a node is connected. Modules found with a caller: `EXERCISE`, `FOOD`, `BREATH`, `SLEEP`, `STRESS`, `CYCLE`, `WATER`, `SPO2`, `HEARTRATE`, `STEPS`, `SETTINGS`, `MINDFULNESS`, `MEDICATION`, `DAILY_ACTIVITY`, `HEARING`, `VASCULAR_LOAD`. The module name is a label: every run sends every synced data type. | all 43 callers listed in `N` (section "Callers of the sync request"), for example `S/defpackage/vc7.java:27-35` (heart rate), `S/defpackage/hac.java:279-287` (SpO2 insert), `S/defpackage/llc.java:56-66` (sleep), `S/defpackage/r3d.java:74-82` (steps target); the run reads the whole marking table at `S/defpackage/nf4.java:267-281` |
| A request of the phone. `REQUEST_DATA` from the phone starts a run with the trigger `MOBILE`. | `S/defpackage/y38.java:1602-1607`, `S/defpackage/ge2.java:127-142`, `S/defpackage/koa.java:206-208` |
| The capability of a connected node changes. The data sync manager is rebuilt, but no run is started. | `S/defpackage/h9c.java:834-873` |
| No periodic timer and no charging check. The only timers are a 120 s watchdog per run and the 5 s waits on the Play services calls. | grep for `charg`, `battery`, `plugged` over the sync classes: no hit. `S/defpackage/fe2.java:54`, `78` (120000 ms); `S/defpackage/xq6.java:417`, `50`, `295` |
| No user action starts a run. `TestSyncActivity` is a test screen. | `S/com/samsung/android/wear/shealth/app/test/sync/TestSyncActivity.java` |

One condition is easy to miss. The data sync manager (`ie2`) does not exist after a fresh start of the app
until one of three things happens: the user opens any screen of Samsung Health (`BaseActivity.onPostResume`),
a local write finds a connected node (the repositories create it), or a message for the sync manager arrives
while no listener is registered (the message manager broadcasts an intent that the manifest receiver
`HealthDataSyncBroadcastReceiver` turns into `new ie2()`). When the manager is created and a node is already
connected, it starts the `CAPABILITY_CHANGE` run at once. Evidence: `S/com/samsung/android/wear/shealth/app/common/BaseActivity.java:166-170`,
`S/com/samsung/android/wear/shealth/sync/devicesync/HealthDataSyncBroadcastReceiver.java:30-42`,
`S/defpackage/jmf.java:321-333`, `S/defpackage/lz6.java:77-86`, `M:2552-2557`.

Phone messages on a `/samsung_health/wearable_message` path are dropped by the listener service while no node
is connected. So the phone cannot create the manager before the capability exchange has made its node
connected. Evidence: `WearOsListenerService.java:84-96` (`o()`), `353-381`, `150-168`.

### 1.5 The capability exchange

| Fact | Evidence |
| --- | --- |
| The watch's capability is a JSON object built by `ry6.n(node, isRequest)`. It is sent as plain text on `/samsung_health/capability` with MessageClient. | `S/defpackage/ry6.java:468-565`; `S/defpackage/tlf.java:29-41`; `S/defpackage/rlf.java:265-271` |
| The watch sends it as a request (`capability_type = com.samsung.shealth.REQUEST_CAPABILITY`) when it has no stored capability for the node, or when the stored one was written by another app or software version. Otherwise it connects at once with the stored one. | `S/defpackage/h9c.java:118-133` (`g`), `958-966`; stored by `S/defpackage/rlf.java:199` |
| A capability JSON that arrives from the phone is stored under `CONNECTIVITY_HEALTH_CAPABILITY_<node>`, and the node is marked connected when the capability change has already listed it. An invalid JSON aborts with a logged `JSONException`. | `S/defpackage/rlf.java:190-262`; connect at `222` and `S/defpackage/h9c.java:785-833` |
| When the phone's JSON has `capability_type = com.samsung.shealth.REQUEST_CAPABILITY`, the watch answers with its own capability as a response. | `S/defpackage/h9c.java:233-241` (`u`), `S/defpackage/rlf.java:226-233` |
| Connected means: the phone's JSON is parsed into a `HealthNode` (`kz6`: node id, model name, connection id, the JSON) and every connection listener is called with `CONNECTED`. | `S/defpackage/v7c.java:878-917`, `S/defpackage/kz6.java:15-22`, `S/defpackage/h9c.java:826-829` |
| Either order works. If the phone's JSON arrives before the capability change was processed, it is stored and the change connects the node. If the change comes first, the watch asks and the phone's answer connects the node. | `S/defpackage/rlf.java:215-225` (connect only for a listed node), `S/defpackage/h9c.java:958-961` (connect at once when a capability is stored) |

Keys of the phone's capability that the sync reads:

| Key | Used for | Evidence |
| --- | --- | --- |
| `capability_type` | request or response | `S/defpackage/h9c.java:235` |
| `temp_device_id`, else `device_id`, `model_name`, `connection_id` | the `HealthNode`. Missing keys are replaced by empty strings. With `temp_device_id` present, the node id is used as the device id and as the connection id. | `S/defpackage/v7c.java:884-916` |
| `sync_address.common_sync` | the `receiver` of every sync message the watch sends. Without it the send fails with "Invalid input parameter" and returns -1. | `S/defpackage/y38.java:1646-1660`, `S/defpackage/nf4.java:396-411`, `S/defpackage/jmf.java:119-123` and `54-61` (`b()` throws "Invalid input parameter" on a null argument) |
| `protocol_feature.blob_compression` | how blob columns travel (section 4.5) and the chunk size | `S/defpackage/j49.java:371-384`, `704`; `S/defpackage/jj6.java:357-364` |
| `protocol_version` | read and capped at 4.51, result unused | `S/defpackage/fd2.java:64-78` |
| `tracker_feature.gender_extended.support` | skips one key of `com.samsung.health.user_profile` rows when false | `S/defpackage/j49.java:1666-1690` |
| `shealth_version` | exposed by `kz6.a()` | `S/defpackage/kz6.java:24-38` |

For reference, the capability the watch sends (`S/defpackage/ry6.java:480-557`): `capability_type`, `sender`
`wearable`, `receiver` `shealth`, `wearable_message` (`message_support` true, `message_version` 5.03,
`message_compression` true, `message_compression_format` `gzip`, `message_size` 6144), `data_sync_support`
true, `protocol_version` 4.51, `bluetooth_name`, `bluetooth_address`, `model_name`, `model_number`,
`device_id`, `temp_device_id`, `connection_id`, `device_type` (model dependent, for example 10059 for
SM-R95x and SM-R96x), `device_category` (107 for SM-R95x and SM-R96x), `device_manufacturer`,
`device_feature`, `wearable_health_version` `7.1.4.001`, `config` (`os` `wear`, `os_version`,
`software_version`, `country_iso`, `one_ui_version`), `binning` (`pedometer` 4, `sleep` 10),
`protocol_feature` (`sync_duration` 30, `wm_body_key` false, `blob_compression` true),
`sync_address` (`common_sync` `com.samsung.android.wear.shealth.wearable.syncmanager`), `tracker_feature`,
`request_data_manifest`, `ble_profiles`, `wearing_status_support` true, `category` 40001,
`data_sync_properties` (`version` 1000), `wearable_export_data_support` true. The device type and category
codes are at `S/defpackage/ry6.java:86-126` and `152-192`.

## 2. Transport and format

### 2.1 Paths

| Path | Direction and carrier | Purpose | Evidence |
| --- | --- | --- | --- |
| `/samsung_health/capability` | both ways, MessageClient message | the capability JSON | `S/defpackage/tlf.java:40`, `S/defpackage/rlf.java:123` |
| `/samsung_health/wearable_message/<sequence>` | watch to phone, MessageClient message or channel; phone to watch, message or channel | every other message, in the `gmf` envelope | `S/defpackage/jmf.java:203`, `281`; accepted under the prefix by `WearOsListenerService.java:84-87`, `372-380` |
| `/samsung_health/wearable_message` | phone to watch, data item with a DataMap | alternative carrier for a message body (key `data_payload_key`) | `WearOsListenerService.java:296-333`; filter `M:2515-2520` |
| `/samsung_health/wearable_message/wearable_to_mobile` | watch to phone, data item | the zipped database as an Asset | `S/defpackage/p8b.java:133`; `S/defpackage/lhf.java:279-288` |
| `/samsung_health/capability/mobile_to_wearable` | phone to watch, data item with a DataMap | alternative carrier for the capability JSON | `WearOsListenerService.java:304-333`; filter `M:2521-2524` |
| `/samsung_health/restricted_message` | both ways | kids mode, not read | `S/defpackage/rlf.java:124-189` |
| `/samsung_health/restricted_capability` | watch to phone | kids mode, not read | `S/defpackage/tlf.java:90` |
| prefix `/samsung_health/` | phone to watch | the manifest filter for `MESSAGE_RECEIVED` and `CHANNEL_EVENT` | `M:2526-2533` |

Data items carry `is_support_data_asset_key` (boolean), `data_payload_key` (string) or `data_asset_key`
(Asset), and `data_time_key` (long). Evidence: `WearOsListenerService.java:234-295`, `S/defpackage/p8b.java:113-122`,
`133-142`.

### 2.2 Transports

| Fact | Evidence |
| --- | --- |
| Four transports exist in the watch: `MESSAGE_CLIENT`, `DATA_CLIENT`, `DATA_CLIENT_WITH_ASSET`, `CHANNEL_CLIENT`. | `S/defpackage/plf.java:13-24` |
| A message goes by MessageClient when the feature `sync_user_message_client` is on (default on) and the compressed body is under 92160 characters. Otherwise it goes through a channel with the same path. | `S/defpackage/rlf.java:265-271`; default `S/defpackage/mn0.java:101` |
| MessageClient: `sendMessage(nodeId, path, utf8 bytes)`, 5 s wait for the result. | `S/defpackage/p8b.java:73-111`, `S/defpackage/xq6.java:405-421` |
| Channel: `openChannel(nodeId, path)`, `getOutputStream`, write the bytes, flush and close. | `S/defpackage/p8b.java:150-181` |
| The watch reads a channel as one line: `BufferedReader.readLine()` on a UTF-8 reader, then it closes the channel. A channel message must be a single line. gzip plus base64 without line breaks is one line. | `S/defpackage/zze.java:662-676` |
| A message the watch sends is dropped when its body is over 7340032 bytes. | `S/defpackage/jmf.java:177-190` |
| The watch does not use the DataClient for the sync. Only the database export uses it, with an Asset. | sole caller of `rlf.d`: `S/defpackage/lhf.java:282-288`, `322-328` |

### 2.3 The envelope

Every message on `/samsung_health/wearable_message...` is one JSON object, built by `gmf`
(`S/defpackage/gmf.java:15-31`):

| Key | Value | Evidence |
| --- | --- | --- |
| `message` | `REQUEST`, `RESPONSE`, or `ERROR` (the watch sends `ERROR` to itself when Play services rejects a send) | `S/defpackage/jmf.java:146`, `239`; `S/defpackage/hmf.java:27-32` |
| `sender` | tracker address of the sender. Watch sync messages: `com.samsung.android.wear.shealth.wearable.syncmanager` | `S/defpackage/y38.java:1638`, `1660`; `S/defpackage/nf4.java:411` |
| `receiver` | tracker address of the receiver. The watch dispatches an incoming message by this key. | `S/defpackage/jmf.java:321-332` |
| `version` | `5.03` | `S/defpackage/gmf.java:21` |
| `sequence_num` | integer. The watch counts from 10001, one counter for all its messages. | `S/defpackage/jmf.java:26`, `124` |
| `type` | free string, `DATA` for the sync | `S/defpackage/y38.java:1638`, `1660`; `S/defpackage/nf4.java:411` |
| `source_node` | the watch writes its own node id and overwrites it on receipt with the sender's node id | `S/defpackage/jmf.java:146`, `299` |
| `destination_node` | the watch writes `com.sec.android.app.shealth` (its default provider) and overwrites it on receipt with its own node id | `S/defpackage/gmf.java:25`, `S/com/samsung/android/app/shealth/app/service/HServiceId.java:14`, `S/defpackage/jmf.java:316` |
| `body` | base64 of gzip of the body text | `S/defpackage/nwf.java:1100-1133` |

Tracker addresses (the `receiver` values) registered on the watch, from the grep `npe.d().c(`:

| Address | Handler | Evidence |
| --- | --- | --- |
| `com.samsung.android.wear.shealth.wearable.syncmanager` | the data sync (this document) | `S/com/samsung/android/wear/shealth/sync/devicesync/HealthDataSyncBroadcastReceiver.java:42`, `M:2552-2557` |
| `com.samsung.wear.app.shealth.wearableframework` | `export_watch_db`, `export_event_logs`, `wearing_status` | `S/defpackage/nmf.java:27-33`, `S/defpackage/vc9.java:71-117` |
| `com.samsung.tizengear.app.shealth.pedometer`, `.sport`, `.sound_relay`, `.serviceframework.programsync` | other modules with a listener on the watch, not read | `S/defpackage/sc.java:208`, `S/defpackage/b44.java:32-33`, `S/defpackage/u44.java:363` |
| `com.samsung.tizengear.app.shealth.medication`, `.mood`, `.meditation`, `.mindfulness`, `com.samsung.wear.app.shealth.home`, `com.samsung.wear.app.shealth.IntentChecker` | addresses the watch sends to. No listener on the watch. Not read. | `S/defpackage/d3a.java:604`, `S/defpackage/ai.java:285`, `S/defpackage/gge.java:113`, `S/defpackage/oi9.java:154`, `S/defpackage/tgf.java:48`, `S/defpackage/qwf.java:718` |
| `com.samsung.android.wear.shealth.monitor.remote_notification`, `com.samsung.android.wear.shealth.insights` | other modules, not read | `S/defpackage/e18.java:32`, `yl5.java:444` |

### 2.4 Compression and encryption

| Fact | Evidence |
| --- | --- |
| The body is gzip, then base64 with the no-wrap flag. | `S/defpackage/nwf.java:1100-1133` (`nwf.k`) |
| Decoding is base64 decode, then gzip inflate. When the base64 decode throws `IllegalArgumentException`, the body is used as it is. When the inflate fails, the body becomes an empty string. | `S/defpackage/nwf.java:1135-1151` (`nwf.l`), `1210-1255` (`nwf.p`) |
| Inferred, from Android's `Base64.decode`: a body that starts with `{` fails the base64 decode and is used as plain text. The watch always compresses its own bodies. | not read here (Android framework) |
| No cipher, no key and no key exchange in the sync classes. A grep for `Cipher`, `SecretKey`, `AES` over the classes of section 1.3 finds only the database key manager that is unrelated to the transport. | the AES code is the database key manager, tag `SHW - Data.KeyManager`, at `S/defpackage/ha8.java:700-757` |
| The watch advertises `message_compression` true, format `gzip`, `message_size` 6144 in its capability. It compresses regardless of what the phone advertises. | `S/defpackage/ry6.java:567-581`, `S/defpackage/jmf.java:146` |

### 2.5 Correlation, chunks, acknowledgement, timeouts

| Fact | Evidence |
| --- | --- |
| Correlation is the `sequence_num`. The watch stores the header of a `REQUEST` it receives under `<source_node><sequence_num>` and sends its `RESPONSE` with the same number on `/samsung_health/wearable_message/<sequence_num>`. | `S/defpackage/jmf.java:285-294`, `226-281` |
| For its own requests the watch stores the header under `<node><sequence_num>` and waits for a `RESPONSE` with that number. | `S/defpackage/jmf.java:191-195`, `S/defpackage/dr.java:116-121` |
| A run is cut into chunks. A chunk ends when its JSON passes `maxDataSize`: 6291456 characters with `blob_compression` true, else 41943040. The next chunk repeats the query and skips the rows already sent. | `S/defpackage/j49.java:704`, `1928-1936`, `1867-1876` |
| `is_last_chunk` is true when every data type of the marking table has reached the end time of the chunk. | `S/defpackage/j49.java:1337-1362` |
| Acknowledgement: each chunk needs a `RESPONSE` with `action` `SYNC_DATA` and `result` `SUCCESS`. The watch then stores the sync time and, on the last chunk, sends the analytics logs as `LOG_DATA`. | `S/defpackage/dr.java:149-163`, `S/defpackage/koa.java:89-105` |
| The parser of a `RESPONSE` reads one key only: the first key of `message_info[0]`. If the first key is `action`, the action is read and the result is treated as empty. The watch's own builder writes `action` before `result`, so the phone must too. | `S/defpackage/dr.java:138-147` (the `break` at line 146), builder `S/defpackage/y38.java:625-627` |
| A run has a 120 s watchdog. On time-out the pending requests are finished with `TIME_OUT` and the flow manager starts the next pending request. Inferred: a continuation chunk has no watchdog. The timer is armed when a request is dequeued, not when the run enqueues the next chunk. | `S/defpackage/fe2.java:46-62`, `S/defpackage/ge2.java:194-212`, `250-275`; `S/defpackage/koa.java:101-104` |
| The phone can send `ERROR` as the `message` of a response. The watch then clears its flow with the result `UNKNOWN`. | `S/defpackage/dr.java:101-113` |
| The phone's `last_sync_time` of 0 in a `REQUEST_DATA`, `SYNC_DATA` or `CHECK_STATUS` request resets the marking table, so the watch sends its whole window again. | `S/defpackage/y38.java:876-912`, `S/defpackage/fd2.java:100-121` |

### 2.6 Order of messages in one run

From `S/defpackage/koa.java:200-225` (`d`), `69-164` (`a`), `S/defpackage/nf4.java:259-322`, `369-448`,
`S/defpackage/dr.java:84-266` and the job queue `S/defpackage/d06.java:472-476`, `518-524`. `W` is the
watch, `P` the phone.

1. `W` sends `REQUEST_DATA` (internal command 10002): body with `device_info` and `message_info` `action`
   `REQUEST_DATA`. The body carries the watch's `last_sync_time` for the node.
2. `W` sends the first `SYNC_DATA` chunk (command 10001) right after it. The two jobs run one after the
   other on the queue of the run, the second does not wait for the first answer.
3. `P` answers `RESPONSE` `REQUEST_DATA` `SUCCESS`, then `RESPONSE` `SYNC_DATA` `SUCCESS`.
4. On the `SYNC_DATA` answer the watch runs the commit of the marking table (inferred, section 4.4). If
   `is_last_chunk` was false it sends the next
   chunk (trigger `CHUNK_CONTINUE`) and waits for its answer, and so on.
5. On the answer of the last chunk the watch sends `LOG_DATA` (command 10004) when the analytics table has
   rows, waits for its answer, then deletes those rows (command 10005, no message).
6. A run started by the phone (`REQUEST_DATA` from `P`) has no step 1 and sends one chunk per request:
   with the trigger `MOBILE` the code that queues the next chunk is skipped (`S/defpackage/koa.java:87-112`).

## 3. Wire format

The wire is JSON text in UTF-8. The block below is not the encoding: it lists the fields, their JSON types
and their names in the order the watch writes them. Encoders on the watch: `gmf` for the envelope,
`y38.S` and `j49` for the bodies. Decoders: `gmf`, `y38.P` (phone requests), `y38.Y` (phone `device_info`),
`dr` (phone responses), `jj6` (rows from the phone).

```protobuf
// Envelope: one JSON object, the whole message. gmf.java:15-31.
message Envelope {
  string message          = 1;  // "REQUEST" | "RESPONSE" | "ERROR"
  string sender           = 2;  // tracker address of the sender
  string receiver         = 3;  // tracker address of the receiver (dispatch key, jmf.java:321-322)
  double version          = 4;  // 5.03
  int32  sequence_num     = 5;  // watch: 10001 and up (jmf.java:26, 124)
  string type             = 6;  // "DATA" for the sync
  string source_node      = 7;  // overwritten on receipt (jmf.java:299)
  string destination_node = 8;  // "com.sec.android.app.shealth" from the watch, overwritten on receipt (jmf.java:316)
  string body             = 9;  // base64(gzip(utf8(Body))), nwf.java:1100-1133
}

// Body: a JSON array. Order written by the watch: message_info, device_info, data (j49.java:1375-1385).
message Body {
  MessageInfo    message_info = 1;
  DeviceInfo     device_info  = 2;
  repeated Table tables       = 3;  // one per data type, in the order of the marking table
}
message MessageInfo { repeated Entry entries = 1; }  // an array with one object
message Entry {
  string action               = 1;  // REQUEST_DATA | SYNC_DATA | CHECK_STATUS | LOG_DATA
  string result               = 2;  // SUCCESS | VALIDATION_ERROR | UNKNOWN_ERROR | IO_ERROR, in responses only
  string request_module_list  = 3;  // read from phone requests (y38.java:509-511), use unknown
  Detailed detailed_result    = 4;  // with VALIDATION_ERROR
}
message Detailed { string uuid = 1; }   // row ids joined with "#" (y38.java:813-831)
message DeviceInfo { repeated Device entries = 1; }  // an array with one object (j49.java:1809-1828)
message Device {
  string device        = 1;  // Build.MODEL of the sender
  int32  device_type   = 2;  // watch: ry6.e(); in the watch's simple bodies: 0 (y38.java:608)
  double version       = 3;  // 4.51
  int64  last_sync_time = 4; // ms; 0 in a phone request resets the marking table
  int64  start_time    = 5;  // ms, chunk only, logged only
  int64  end_time      = 6;  // ms, chunk only
  bool   is_last_chunk = 7;  // chunk only
}
message Table { string manifest = 1; repeated Row rows = 2; }  // a JSON object with one key: the data type name
message Row { map<string, Value> columns = 1; }  // every column that does not start with "_" and is not null

// Capability: one JSON object, plain text, not compressed. ry6.java:468-565.
// Marked * are the keys the sync reads from the phone's capability.
message Capability {
  string capability_type = 1;* // "com.samsung.shealth.REQUEST_CAPABILITY" | "com.samsung.shealth.RESPONSE_CAPABILITY"
  string sender          = 2;  // watch: "wearable"
  string receiver        = 3;  // watch: "shealth"
  WearableMessage wearable_message = 4;  // message_support, message_version, message_compression, message_compression_format, message_size
  bool   data_sync_support = 5;
  double protocol_version = 6;*
  string bluetooth_name = 7;  string bluetooth_address = 8;
  string model_name = 9;*     string model_number = 10;
  string device_id = 11;*     string temp_device_id = 12;  string connection_id = 13;*
  int32  device_type = 14;    int32 device_category = 15;  string device_manufacturer = 16;
  JsonObject device_feature = 17;  string wearable_health_version = 18;  JsonObject config = 19;
  JsonObject binning = 20;
  JsonObject protocol_feature = 21;*  // blob_compression, sync_duration, wm_body_key
  SyncAddress sync_address = 22;*     // common_sync: the receiver of the watch's sync messages
  JsonObject tracker_feature = 23;*  // gender_extended.support
  JsonObject request_data_manifest = 24;  JsonObject ble_profiles = 25;
  bool wearing_status_support = 26;  int32 category = 27;
  JsonObject data_sync_properties = 28;  bool wearable_export_data_support = 29;
}
```

The result strings come from `koa.b` at `S/defpackage/koa.java:39-60`. Rows are described in section 4.3.

Example of the smallest exchange, produced with the gzip and base64 of the research machine (Python, mtime
0). The watch accepts any gzip stream. Body of a `CHECK_STATUS` request:

```
[{"device_info":[{"device":"Pixel 10a","device_type":0,"version":4.51,"last_sync_time":0}]},{"message_info":[{"action":"CHECK_STATUS"}]}]
```

Compressed (129 bytes of gzip, 172 characters of base64):

```
H4sIAAAAAAAC/4uuVkpJLctMTo3PzEvLV7KKhvGVrJQCMitScxQMDRKVdGCKSioLgDIGOkplqUXFmfl5SlYmeqaGOko5icUl8cWVecnxJZm5IBW1sbU61Uq5qcXFielIZicml4B1KTl7uDp7xweHOIaEBisBFccCADSklliJAAAA
```

The whole message, 404 bytes:

```
{"message":"REQUEST","sender":"org.openbridge.shealth.sync","receiver":"com.samsung.android.wear.shealth.wearable.syncmanager","version":5.03,"sequence_num":1,"type":"DATA","source_node":"PHONE","destination_node":"WATCH","body":"H4sIAAAAAAAC/4uuVkpJLctMTo3PzEvLV7KKhvGVrJQCMitScxQMDRKVdGCKSioLgDIGOkplqUXFmfl5SlYmeqaGOko5icUl8cWVecnxJZm5IBW1sbU61Uq5qcXFielIZicml4B1KTl7uDp7xweHOIaEBisBFccCADSklliJAAAA"}
```

`PHONE` and `WATCH` stand for the node ids. The acknowledgment of a `SYNC_DATA` chunk, body then message:

```
[{"device_info":[{"device":"Pixel 10a","device_type":0,"version":4.51,"last_sync_time":1796000000000}]},{"message_info":[{"action":"SYNC_DATA","result":"SUCCESS"}]}]
```

```
{"message":"RESPONSE","sender":"org.openbridge.shealth.sync","receiver":"com.samsung.android.wear.shealth.wearable.syncmanager","version":5.03,"sequence_num":10002,"type":"DATA","source_node":"PHONE","destination_node":"WATCH","body":"H4sIAAAAAAAC/01N3QrCIBR+lTjXEgr9kHfDuo3AuogxROwUgnOxY6Mx9u5ZIPTdff/1BDccvEPj470DWRcOEk7+jWEhuAVWQml8ZoczGLAn30WQq+VaMAiWkqExOpN8mxNiu9vwgrmZ2QQtEtnH34916bcA+npUZl+dq/zTI71C+ooXpQ5aQy43H1r06F2lAAAA"}
```

## 4. The data

### 4.1 What goes through

The watch sends whole rows of its own store. The registry (`S/defpackage/id2.java:43-848` with the six maps
it merges) holds 142 data types. 91 have `g()` true and are sent, 51 stay. The full list with the model
class and the window is in `N` (registry section). The model classes decide with `g()` (sent or not) and
`d()` (days of history): `S/defpackage/gd2.java:55-64` (defaults 7 days and sent), `S/defpackage/op8.java:7-14`
(all `com.samsung.wear.*` tables: not sent), and the `d()` and `g()` switches of `v5`, `lt3`, `lbb`, `wbf`,
`bb`, `m6` and `dz0` (`N` extract AB).

The window is applied in the query: rows whose `_last_modified_time` is at or after local midnight minus
`d()` days, and at or before now. Rows older than the window are never sent, whatever the phone asks.
Evidence: `S/defpackage/j49.java:722-741`, `316-327`.

The health data among the 91:

| Area | Data type on the wire | Window | Evidence in `N` |
| --- | --- | --- | --- |
| Steps | `com.samsung.shealth.tracker.pedometer_step_count` | 7 days | registry, `lt3(28)` |
| Heart rate | `com.samsung.shealth.tracker.heart_rate` (`heart_rate`, `heart_beat_count`, `min`, `max`, `binning_data`, `tag_id`, `source`), `com.samsung.shealth.alerted_heart_rate` | 28 days | columns R1, `bb(7)`, `bb(1)` |
| HRV | `com.samsung.health.hrv` (one `binning_data` blob per row) | 28 days | R1, `bb(8)` |
| Oxygen saturation | `com.samsung.shealth.tracker.oxygen_saturation` (`spo2`, `heart_rate`, `min`, `max`, `binning`), `com.samsung.health.oxygen_saturation.raw` | 28 and 7 days | R1, `bb(20)`, `bb(21)` |
| Stress | `com.samsung.shealth.stress` (`score`, `min`, `max`, `algorithm`, `binning_data`), `com.samsung.shealth.alerted_stress`, `com.samsung.shealth.stress.histogram` | 28 days, 28 days, no limit | R1, `bb(25)`, `bb(2)`, `lbb(20)` |
| Respiration | `com.samsung.health.respiratory_rate` (`average`, limits, `binning_data`), `com.samsung.shealth.breathing` | 28 days | R1, `bb(22)`, `dz0` |
| Sleep | `com.samsung.shealth.sleep`, `sleep_combined`, `sleep_data`, `sleep_raw_data`, `sleep_goal`, `com.samsung.shealth.program.sleep_coaching.session`, `.mission`, `.daily_record` | 7, 7, 7, 7, 14, 35, 35, 35 days | registry, `lbb(9)`, `(6)`, `(7)`, `(10)`, `(8)`, `(5)`, `(4)`, `(3)`; sleep columns `S/defpackage/lh1.java:527-582` |
| Exercise | `com.samsung.shealth.exercise` (59 columns among which `calorie`, `duration`, `distance`, `exercise_type`, heart rate min, mean and max, `vo2_max`, `location_data`, `live_data`), `.exercise.extension`, `.recovery_heart_rate`, `.weather`, `.route`, `.max_heart_rate`, `.custom_exercise`, `.routine`, `.pacesetter`, `.hr_zone`, `.exercise.challenge` | exercise, extension, recovery, weather and routine 14 days, the others no limit | R1, `lt3()` and `S/defpackage/lt3.java:598-660` |
| Floors | `com.samsung.health.floors_climbed` (has a `raw_data` blob), `com.samsung.shealth.floor_goal` | 7 days, no limit | registry, `lt3(12)`, `S/defpackage/lt3.java:298-300` |
| Energy | goals only: `com.samsung.shealth.active_calories.goal`, `.exercise_calorie.goal`, `.exercise_time.goal`, `.move_hourly.goal`, `.dynamic_active_time.goal`, `.goal_type`, `.activity.daily_goal` | no limit | registry |
| Body | `com.samsung.health.user_profile`, `height`, `weight`, `com.samsung.shealth.body_composition_goal` | no limit | registry, `yr0.java:68-80` |
| Temperature | `com.samsung.health.skin_temperature`, `com.samsung.shealth.cycle.daily_temperature` and `.raw` | 29, 7, 28 days | registry |
| Intake | `com.samsung.health.water_intake`, `food_intake`, `food_info`, `food_goal`, `nutrition` | 7 days, goals no limit | registry |
| Other scores | `com.samsung.health.antioxidant`, `com.samsung.health.advanced_glycation_endproduct.raw`, `com.samsung.shealth.training_load` and `.daily`, `com.samsung.shealth.heart_health_score`, `com.samsung.shealth.mean_arterial_pressure`, `com.samsung.shealth.blood_pressure_trends`, `com.samsung.shealth.vascular_load_raw_data` | 28, 28, 7, 29, 1, no limit, no limit, 7 days | registry |

The rest of the 91 are goals, settings, preferences, medication and its log, mood, mindfulness history,
sound level and its summary, the cycle logs, insights, device profile, badges, best records and challenge
tables. `com.samsung.shealth.health_analytics` is not in the chunks: it travels as `LOG_DATA`
(`S/defpackage/j49.java:959-1034`).

Granularity: the tracker tables hold the rows the watch's own algorithms produce, with a blob column
(`binning_data`) for finer values. Neither the raw sensor samples nor the daily summary tables are sent.
The daily tables `com.samsung.shealth.activity.day_summary`, `com.samsung.shealth.tracker.pedometer_day_summary`,
`com.samsung.shealth.calories_burned.details` and `com.samsung.wear.activity.day_summary` are not sent
(`m6`, `lt3` case 26, `v5` case 6, `bb` case 10). What a `binning_data` blob contains was not read.

### 4.2 What stays on the watch

| Stays | Evidence |
| --- | --- |
| All 28 `com.samsung.wear.*` tables: `heart_rate.continuous_raw`, `heart_rate.resting_candidate`, `heart_rate.while_sleep_raw`, `stress.continuous_raw`, `spo2.continuous_raw`, `hrv.raw`, `respiration.continuous_raw`, `sleep.raw`, `sleep.sensor_data`, `body_temperature.while_sleep_raw`, `skin_temperature.session_stats`, `exercise.live_data`, `exercise.route_data`, `exercise.additional_swimming`, `exercise.best_record`, `exercise.pace_element_info`, `exercise.pace_info`, `exercise.program_info`, `exercise.program_schedule`, `advanced_glycation_endproduct.sensor_data`, `activity.day_summary`, `local_map_raw_data`, `mean_arterial_pressure.map_samples`, `mean_arterial_pressure.map_session_info`, `message`, `pedometer_settings`, `provider_permission`, `resource_info` | model `op8`: `S/defpackage/op8.java:7-14` returns false from `g()`; registry `S/defpackage/ub0.java:159-380` |
| The daily summaries named in 4.1, `com.samsung.health.sleep_stage`, `com.samsung.shealth.sleep_snoring`, `com.samsung.shealth.cycle.prediction`, `com.samsung.health.advanced_glycation_endproduct` (the non raw table), `com.samsung.shealth.vitality_score`, `com.samsung.shealth.vitality.nap_data`, `com.samsung.shealth.vitals.daily`, `com.samsung.shealth.insight_message`, `com.samsung.shealth.training_load.goal`, the periodization program and schedule, the six `com.samsung.shealth.social.*` tables, `com.samsung.shealth.hsp.references` | `g()` switches in `N` extract AB; for sleep stage `S/defpackage/lbb.java:555-574` and `S/defpackage/lh1.java:715-721` |
| The logcat of 2026-11-29 shows Samsung Health writing `com.samsung.wear.heart_rate.continuous_raw` and `com.samsung.wear.stress.continuous_raw` once a minute. Those two never leave the watch on this path. | `captures/2026-11-29_health-sync/watch-logcat-1639.txt:31941-31958`, 52 lines in all; table above |

### 4.3 Row format and time unit

| Fact | Evidence |
| --- | --- |
| Every synced table has the columns `_id`, `_sync_status`, `_last_modified_time`, `datauuid`, `create_time`, `update_time`, `pkg_name`, `deviceuuid`, then `start_time`, `time_offset`, `end_time` when the model has them, then its own columns. | `S/defpackage/z01.java:67-91`, `140-164` |
| A row on the wire is a JSON object with every column that does not start with `_` and is not null. Integer columns become JSON longs, float columns JSON floats (through `getFloat`), text columns strings, blob columns see 4.5. | `S/defpackage/j49.java:1878-1927` |
| A column typed as file (model type 6) becomes an object `file_name`, `file_string` (base64 of the file), `file_length`. | `S/defpackage/j49.java:1633-1655` |
| Times are epoch milliseconds. `_last_modified_time` defaults to `julianday('now')` times 86400000; the insert code writes `System.currentTimeMillis()` into `start_time` and `end_time`. `time_offset` is the zone offset in milliseconds. | `S/defpackage/z01.java:140-152`; `S/defpackage/nf4.java:484-493` |
| Deleted rows travel as rows of `delete.info` under the key `deleted_data`: `data_type`, `datauuid`, `deviceuuid`, `delete_time`, `start_time`, `flag`. A trigger on every table fills it. | `S/defpackage/cf2.java:118-130`, `S/defpackage/z01.java:173-181`, `S/defpackage/j49.java:745-768`, `1692-1807` |
| The user profile skips its gender key when the phone's capability does not support `gender_extended`. | `S/defpackage/j49.java:1666-1690` |
| The query is `_last_modified_time >= max(last sync, window start) AND _last_modified_time <= now`, and `_sync_status = 0` when the data type already has a last sync time. Order `update_time ASC`. | `S/defpackage/j49.java:316-327`; operators `S/defpackage/c36.java:29-40` |

The column lists of every model are in `N` (R1 and R2), for example the exercise row at `S/defpackage/lt3.java:598-660`
and the heart rate row at `S/defpackage/bb.java:96-108`.

### 4.4 How the watch marks data as sent

| Fact | Evidence |
| --- | --- |
| The marking table (`fd2`) holds one entry per sent data type plus `deleted_data`: last sync time in ms and the number of rows sent in the last chunk. | `S/defpackage/fd2.java:123-132`, `S/defpackage/fmf.java:5-12` |
| It is saved in the preferences under `CONNECTIVITY_HEALTH_DATA_MANIFEST_<node>_<data type>`. | `S/defpackage/fd2.java:163-186` |
| Each run reads a copy of the table, queries from the stored times, sends, then keeps a temporary copy of the table under the chunk's sequence number. | `S/defpackage/nf4.java:267-303` |
| On the `SYNC_DATA` answer the marking table gets command 10004 when the result is `SUCCESS` (inferred: commit) and 10003 otherwise (inferred: drop). On the same answer the watch stores `CONNECTIVITY_HEALTH_LAST_SYNC_TIME_<node>` and purges the `delete.info` rows up to their last sync time. | `S/defpackage/dr.java:149-178`, `S/defpackage/fd2.java:188-207` |
| `_sync_status` is 0 by default. Rows the phone sends are inserted with 1. A trigger sets it back to 0 on every local update. | `S/defpackage/z01.java:140-152`, `S/defpackage/jj6.java:113`, trigger `S/defpackage/m6.java:27-31` |
| Inferred: the commit sets `_sync_status` to 1 on the rows of a fully sent data type, which is why the next query filters on `_sync_status = 0`. The commit job is not decompiled. | `S/defpackage/qs.java:109-115` |
| A `last_sync_time` of 0 in a phone request resets every entry to 0 (command 10002). | `S/defpackage/fd2.java:100-121`, `S/defpackage/y38.java:876-912` |
| Open question: how a data type that did not fit in one chunk is resumed, since the skip count and the `_sync_status` filter could both apply. | `S/defpackage/j49.java:1867-1876`, `325` |

### 4.5 Blob columns

| Phone capability `protocol_feature.blob_compression` | What the watch sends | Evidence |
| --- | --- | --- |
| absent or false | the blob is inflated (gzip) and sent as a string. A blob that is not gzip is left out of the row, with an error log. Chunk limit 41943040 characters. | `S/defpackage/j49.java:1618-1630`, `S/defpackage/lvb.java:601-631`, `j49.java:704` |
| true | the stored bytes as base64, as they are (gzip). Chunk limit 6291456 characters. | `S/defpackage/j49.java:1605-1616`, `j49.java:704` |

The watch's own capability says `blob_compression` true. The stock phone's value is unknown. The phone's
value also decides how the watch reads blobs the phone sends (`S/defpackage/jj6.java:357-372`).

### 4.6 Health Connect record types

As OpenBridge writes them since 2026-11-29 18:48 (`HealthConnectWriter` in the app). The client is
`androidx.health.connect:connect-client:1.1.0`. Every record has the watch as its device and OpenBridge
as its data origin, which Health Connect decides. One row of the watch gives these records:

| Wire | Health Connect records | Read from the row |
| --- | --- | --- |
| `com.samsung.shealth.tracker.pedometer_step_count` | `StepsRecord` (rows with steps), `DistanceRecord` (`distance`, meters), `ActiveCaloriesBurnedRecord` (`calorie`, kcal) | `calorie` is the active energy of the bin: a bin without steps has 0 |
| `com.samsung.shealth.tracker.heart_rate` | `HeartRateRecord`, one sample a minute from `binning_data` (`heart_rate`), or the `heart_rate` of the row | bpm |
| `com.samsung.health.hrv` | one `HeartRateVariabilityRmssdRecord` a sample, from `rmssd` in `binning_data` | milliseconds, those in 1 to 200 (the range Health Connect accepts) |
| `com.samsung.shealth.tracker.oxygen_saturation` | one `OxygenSaturationRecord` a sample, from `spo2` in `binning` | percent |
| `com.samsung.health.respiratory_rate` | one `RespiratoryRateRecord` a sample, from `binning_data` | a minute, zeros left out |
| `com.samsung.health.skin_temperature` | `SkinTemperatureRecord` where the phone's Health Connect has it (Android 16 QPR2 and later, `FEATURE_SKIN_TEMPERATURE`), else nothing | `temperature` of the row as the baseline, each `mean` of `binning_data` as a delta from it at the wrist. The watch sends no baseline: the mean of the night stands in for it. The record ends a millisecond after its last sample, which starts when the night ends: Health Connect refuses a sample at the end of the record |
| `com.samsung.shealth.sleep` | `SleepSessionRecord` from `start_time` to `end_time`, one stage `STAGE_TYPE_UNKNOWN` | the chunk carries no stages |
| `com.samsung.shealth.exercise` | `ExerciseSessionRecord` (`exercise_type`, table in watch-metrics.md section 5), `ActiveCaloriesBurnedRecord` (`calorie`), `HeartRateRecord` (`heart_rate` in `live_data`, a sample a second) | |
| `com.samsung.health.floors_climbed` | `FloorsClimbedRecord` (`floor`) | |
| `com.samsung.health.weight` | `WeightRecord` (`weight`, kg), `BodyFatRecord` (`body_fat`, percent), `BasalMetabolicRateRecord` (`basal_metabolic_rate`, kcal a day) | a body composition row carries the three |
| `com.samsung.health.height` | `HeightRecord` (`height`, cm) | |
| `deleted_data` rows | the records of the row, by the ids Health Connect returned | by `datauuid` through the store |

The constructors of the client check the times of a record, and Health Connect checks the values at
the write. A record refused there is left out and counted; it does not stop the row.

Not written: stress (no record type in Health Connect), the daily summaries, `com.samsung.health.movement`
(`activity_level` by ten minutes), water (the table was empty in the capture, so its columns were not
read), the sleep stages (not sent). Every record shows the watch as its device: the model is the
`model_number` of the watch's capability.

## 5. Minimal recipe for the phone side

Steps in order. Values that depend on the session are in capitals.

1. Advertise. After the watch's `SyncStart`, publish one `SetDataItem` as OpenBridge does for the plugin
   (`docs/samsung/companion-identity.md` section 4), with a rising `seqId`: uri
   `wear://<OPENBRIDGE NODE>/capabilities/com.samsung.android.wear.shealth/9ca5170f381919dfe0446fcdab18b19a143b3163/samsung_health_wearable_interaction_protocol`,
   data `s` (0x73), `packageName` `com.google.android.gms`, `signatureDigest`
   `38918a453d07199354f8b19af05ec6562ced5788`, `source` the OpenBridge node, `lastModified` now.
   OpenBridge sends option B (section 1.2). The record above is option A, the fallback: if the watch
   never reacts (section 8), switch to it: same record under
   `com.sec.android.app.shealth/9741a0f330dc2e8619b76a2597f308c37dbe30a2`, plus the `/trusted_packages`
   item with the entry "`com.sec.android.app.shealth` (`9741a0f3...`) trusts
   `com.samsung.android.wear.shealth` (`9ca5170f...`)", and the identity of step 3 changed to that pair.
2. Listen for the watch's capability request. When it has no capability stored for OpenBridge's node, the
   watch sends its capability JSON as a MessageClient message on `/samsung_health/capability` right after
   the capability change. Keep it: `model_number` is the watch
   model, `device_id` its id, `request_data_manifest` the windows it expects.
3. Send the capability JSON. One MessageClient message to the watch node on `/samsung_health/capability`
   with `packageName` `com.samsung.android.wear.shealth` and `signatureDigest`
   `9ca5170f381919dfe0446fcdab18b19a143b3163` (option A). The data is UTF-8 of one JSON object. Send it
   when the request of step 2 arrives, with `capability_type` `com.samsung.shealth.RESPONSE_CAPABILITY`.
   If no request arrived 5 s after the record, send it anyway with
   `com.samsung.shealth.REQUEST_CAPABILITY`. The watch then answers with its capability, which proves the
   message path. The keys the sync needs:

   ```
   {"capability_type":"com.samsung.shealth.RESPONSE_CAPABILITY","sender":"shealth","receiver":"wearable",
    "model_name":"MODEL","model_number":"MODEL","device_id":"DEVICE_ID","connection_id":"OPENBRIDGE NODE",
    "protocol_version":4.51,"data_sync_support":true,
    "protocol_feature":{"sync_duration":30,"wm_body_key":false,"blob_compression":true},
    "sync_address":{"common_sync":"org.openbridge.shealth.sync"}}
   ```

   `MODEL` is `Build.MODEL` of the phone. `DEVICE_ID` is any stable string: the watch keeps the whole
   JSON under the node id and reuses it on later connects (`S/defpackage/lz6.java:32-62`), so keep the
   text stable between connects. OpenBridge uses its node id for it and sends no `temp_device_id`: with
   one present the watch takes the connection id for the node id (`v7c.java:901-905`).
   `blob_compression` is true in OpenBridge, as in the watch's own capability: the blobs stay gzip over
   Base64, which OpenBridge inflates when it reads them, and a chunk is cut at 6 MB instead of 40 MB, so
   no chunk comes near the 7340032 bytes above which the watch drops a message (`jmf.java:177-190`).
   The other keys of the watch's capability (section 1.5) can be copied with phone values. They were
   not read as required. `HealthCapability.phone` builds the JSON
   (`core/datalayer/.../health/HealthCapability.kt`).
4. Wait for the first sync message. The watch marks the node connected when the JSON of step 3 arrives.
   A run starts only if its data sync manager exists (section 1.4). Send a `CHECK_STATUS` request to
   create it and to confirm the path: a MessageClient message on `/samsung_health/wearable_message/<PSEQ>`
   with the envelope of section 3, `message` `REQUEST`, `sender`
   `org.openbridge.shealth.sync`, `receiver`
   `com.samsung.android.wear.shealth.wearable.syncmanager`, `sequence_num` `PSEQ` (a counter of the
   phone, starting at 1), `type` `DATA`, `source_node` the OpenBridge node, `destination_node` the watch
   node, `body` the base64 of gzip of the `CHECK_STATUS` body of section 3. Set `last_sync_time` to the
   time of the last chunk OpenBridge stored, 0 at the first contact: a 0 makes the watch send its whole
   window again at the next run. Send it every 5 s until the watch answers, 24 times at most. Repeat it
   after every reconnect. OpenBridge starts the poll once it sent its capability and stops it at the
   first `RESPONSE` with the action `CHECK_STATUS`; its `lastSyncTime` is what the app's store answers,
   and 0 until there is a store. The status check resets the marking table of the watch and starts no
   run (`y38.java:1595-1599`, `876-912`). The run the watch starts by itself at the connect comes before
   that reset and finds the table empty, so it sends nothing. OpenBridge therefore sends the
   `REQUEST_DATA` of step 10 right after the status answer.
5. Answer the `CHECK_STATUS`. The watch answers by itself with a `RESPONSE` that has the same `PSEQ` and
   `message_info[0]` `action` `CHECK_STATUS`, `result` `SUCCESS`. Nothing to send.
6. Answer `REQUEST_DATA`. The watch sends a `REQUEST` with `action` `REQUEST_DATA` and its
   `last_sync_time`. Send a `RESPONSE` with the same `sequence_num`, `sender` and `receiver` swapped, the
   body of section 3 with `action` `REQUEST_DATA`, `result` `SUCCESS`, `device` `MODEL`, `device_type` 0,
   `version` 4.51, `last_sync_time` the time of the last chunk OpenBridge stored (0 at the first run).
7. Receive the chunks. Each `SYNC_DATA` chunk is a `REQUEST` from `com.samsung.android.wear.shealth.wearable.syncmanager`
   to `org.openbridge.shealth.sync`, `type` `DATA`, on `/samsung_health/wearable_message/<SEQ>`. Decode
   the body, store the rows, note `device_info[0].last_sync_time` and `is_last_chunk`. Send at once a
   `RESPONSE` with the same `SEQ`: body with `action` `SYNC_DATA`, `result` `SUCCESS` (the example of
   section 3). Answer within 120 s. Keep a map from `datauuid` to the stored record, because a row can
   come again after a reset.
8. Answer `LOG_DATA` the same way, with `action` `LOG_DATA`. Store nothing.
9. A chunk can arrive on a channel instead of a message: the watch opens a channel on
   `/samsung_health/wearable_message/<SEQ>` when the compressed body is 92160 characters or more. Read
   the stream to its end, then treat the bytes as the message. Expect this for the first run: a first
   chunk can hold up to 41943040 characters of JSON.
10. To ask for a run later, send a `REQUEST` with `action` `REQUEST_DATA` and `last_sync_time` set to the
    time of the last stored chunk. The watch answers `REQUEST_DATA` `SUCCESS` and sends one chunk. Ask
    again while `is_last_chunk` is false. `last_sync_time` 0 makes the watch send its whole window again.
11. Optional, for a full copy: a `REQUEST` to receiver `com.samsung.wear.app.shealth.wearableframework`
    with body `{"action":"export_watch_db"}` makes the watch zip its database directory and send the zip
    as an Asset in a data item on `/samsung_health/wearable_message/wearable_to_mobile`. Its answer
    carries the size of the zip as the body. `{"action":"export_event_logs"}` does the same for the event
    logs. The database is probably encrypted (the app holds an AES key for it), which was not verified.
    Evidence: `S/defpackage/vc9.java:82-93`, `S/defpackage/lhf.java:258-296`, `S/defpackage/dmf.java:21-58`,
    `S/defpackage/ha8.java:700-757`.

The request of step 2 is not the only way in. When the watch kept this phone's capability from an earlier
connection it sends none and connects at once (`h9c.g`, `rlf.java:215-225`); OpenBridge then sends its
capability as a response 5 s after the sync, and the watch takes the node from there.

## 6. What this path does not carry

| Item | State | Evidence |
| --- | --- | --- |
| Raw continuous samples: heart rate, stress, SpO2, respiration, HRV, sleep, skin temperature | Stay on the watch (28 tables) | section 4.2 |
| Daily summaries of steps, calories and activity | Stay on the watch. Energy arrives through goals and exercise rows only. | `m6`, `lt3` case 26, `v5` case 6, `bb` case 10 |
| Sleep stages as their own table, snoring | Stay. Stages may be inside `sleep_combined` or `sleep_data`: not read. | `lbb` cases 11 and 12 |
| Vitality score, vitals, insight messages | Stay | `wbf` cases 0 and 1, `bb` case 9 |
| Data older than the window of its type | Never sent. 7 days for steps, floors, sleep and intake; 14 for exercise; 28 for heart rate, SpO2, stress, HRV, respiration | `d()` switches in `N` extract AB |
| Rows the watch did not put into a tracker table | Not sent: the query reads the tracker tables only | `S/defpackage/j49.java:316-327` |
| Google fitness data | Other path, `docs/health/google-fitness-sync.md` | that document |
| Kids mode | Other protocol on `/samsung_health/restricted_message`, not read | `S/defpackage/rlf.java:123-189` |
| The other 6 module addresses with a listener on `/samsung_health/wearable_message` | Not read. The watch may send requests to them once connected. | section 2.3 |

## 6a. First capture, 2026-11-29 at 17:25 and 17:29

Record with the timelines: [status/2026-11-29-health-sync-first-capture.md](../../status/2026-11-29-health-sync-first-capture.md).
Captures under `captures/2026-11-29_health-sync/`. The watch was not on ADB, so everything is from the
phone.

| Settled | How |
| --- | --- |
| The watch takes option B: the record under `com.sec.android.app.shealth` with the trust item, and the messages sent as that app. | The watch's Samsung Health sent its capability request 2.8 s after the handshake of the first connection, and answered every message of the phone. |
| The data sync manager exists and answers. | `CHECK_STATUS` answered `SUCCESS` in 2.7 s, then in 0.2 s. |
| A run the phone asks for is accepted. | `REQUEST_DATA` answered `SUCCESS` in 0.14 s. |
| The watch keeps the phone's capability across connections and sends no request then. OpenBridge's probe (a capability request 5 s after the sync) gets its capability. | Second connection. |
| The watch's real capability: 38 keys in `tracker_feature`, a `request_data_manifest` with a duration and a query per data type, `device_type` 10059, `device_category` 107. | First line of the first capture |

Runs 3 and 4, with the watch on ADB, showed what went wrong in the runs without chunks: the run started
at once, the marking table was filled by the reset, and the chunk was built (949 KB of JSON, 699 KB
compressed). It goes through a channel, because a message is limited to 92160 characters, and the watch's
`openChannel` timed out: OpenBridge never answered the open. The cause was in `core/transport`, described
with the stock protocol in `docs/protocol/message-catalog.md` section 9.4, and fixed.

Run 5 (17:56) delivered the chunk: 712023 bytes in 12 packets over the channel, answered `SUCCESS`, the
run closed with `SEND_SUCCESS`, then `LOG_DATA` (empty). What arrived, table by table, is in the status
record: 859 rows, among them 321 step bins, 141 heart rate hours, 111 stress hours, 19 workouts, 18
floors, 10 HRV, sleep, SpO2, respiration, skin temperature, weight and height. The columns confirm the
units the document inferred: meters, kcal, bpm, percent, per minute, degrees.

Three other modules of the watch speak on the same path once the node is connected, each to its own
counterpart address: `wearing_status` requests from `com.samsung.wear.app.shealth.wearableframework`,
an `Exercising_Status` notice from `com.samsung.tizengear.app.shealth.sport`, and `common_data_request`
from `com.samsung.wear.app.shealth.home`. None was read. OpenBridge leaves them alone.

## 7. Open questions

| Question | What is known | How to settle it |
| --- | --- | --- |
| Which app key does the watch accept from OpenBridge: its own (option A) or only the trusted peer (option B)? | Settled 2026-11-29: option B (section 6a). Play services scopes records by app key and mutual trust (`G/defpackage/dgin.java:449-489`). | done |
| Does the watch's listener get messages sent as `com.samsung.android.wear.shealth`? | The manifest filter is the path prefix only (`M:2526-2533`). | Send the capability of step 3 as `REQUEST_CAPABILITY` and look for the watch's response |
| Does the data sync manager exist when OpenBridge connects? | Settled 2026-11-29: yes, it answers the poll (section 6a). Created by a screen, a local write with a connected node, or a message for the sync manager (section 1.4). | done |
| Why does a run the phone asks for send no chunk? | Settled 2026-11-29 17:56: the channel protocol of OpenBridge's transport (section 6a, message-catalog 9.4). | done |
| Is the first chunk a channel or a message? | Settled: a channel, 12 packets of at most 64000 bytes, each acked. | done |
| What do `binning_data`, `live_data` and the other blobs contain? | Seen on real rows: gzip over Base64, inflated to JSON by name (`heart_rate`, `score`, `rmssd`, `floor`). `live_data` of a workout was not inflated yet. | `tools/health_trace.py --blobs` |
| Does the phone's `REQUEST_DATA` with `last_sync_time` 0 resend everything after every reconnect? | Yes in practice: every run of 2026-11-29 started from 0 and the watch built the same 949 KB. The marking table is reset by the status check too. Since 18:48 the app stores the `last_sync_time` of the last chunk it wrote and sends it in the poll and the run request. | A capture after a run that was written: the chunk of the next run must hold only what changed |
| Is the first chunk a channel or a message? | Message under 92160 characters after compression, else channel (`S/defpackage/rlf.java:266`). | Log line `Message sent: <id>, node : ...` or `PERF_GMS openChannel() START` |
| What do `binning_data`, `live_data`, `location_data` and the other blobs contain? | Inflated to text with `blob_compression` false, base64 of gzip with true. | First capture with `blob_compression` false |
| How does the watch resume a data type cut across chunks? | Skip count and `_sync_status` filter both exist; the commit job is not decompiled. | A capture with more than one chunk; dedupe rows by `datauuid` meanwhile |
| Is a `RESPONSE` with a result other than `SUCCESS` treated as a failure? | The decompiled code runs the same tail for `SYNC_DATA` in both cases and reads the result only when it is the first key. | Send `SUCCESS` always; test `VALIDATION_ERROR` once the path works |
| Does the phone's `REQUEST_DATA` with `last_sync_time` 0 resend everything after every reconnect? | It resets the marking table each time (`S/defpackage/y38.java:876-912`). | Send the stored time after the first run |
| What does the stock phone's capability look like? | Not on disk. The keys the watch reads are in section 1.5. | Compare with a capture from a Samsung phone, if one becomes available |
| Is the exported database encrypted? | The app creates an AES key for its database (`S/defpackage/ha8.java:700-757`). | Export once and inspect the zip |
| Can `sync_debug_detail` be switched on, to make the watch log every body? | Feature in the "Sync" group (`S/defpackage/mn0.java:97`); `FeatureManager` keeps values in preferences `dev_feature_list_pref` and `final_feature_list_pref` (`S/com/samsung/android/app/shealth/config/FeatureManager.java:28-30`). The screen that edits them was not read. | Look for a feature list screen in the settings of the watch app |

## 8. Work estimate and the first capture

Message types the phone side needs:

| Type | Direction | Work |
| --- | --- | --- |
| Capability JSON | phone to watch, one shape | small. Copy the keys of section 1.5 |
| Capability JSON | watch to phone, parse | small. Optional, useful for diagnostics |
| `CHECK_STATUS` request | phone to watch | small. Same envelope and body as the others |
| `REQUEST_DATA` request | phone to watch | small. Same shape with another action |
| `RESPONSE` for `REQUEST_DATA`, `SYNC_DATA`, `LOG_DATA`, `CHECK_STATUS` | phone to watch | small. One builder with the action as a parameter |
| `SYNC_DATA` chunk | watch to phone, decode | medium. One generic row decoder for 91 tables, plus the blob handling |
| `LOG_DATA` chunk | watch to phone | none beyond the acknowledgment |
| `export_watch_db` and the Asset | phone to watch, watch to phone | optional. One request, one data item with an Asset |

So six message types carry the data (one capability, four actions in requests and responses, the chunk
decoder), plus one envelope codec and one body codec. The mapping to Health Connect is a separate medium
task for about twelve record types (section 4.6), and it needs the code tables of exercise type, sleep
stage and the units, which were not read here. The channel case (step 9) depends on what OpenBridge's
`Channels.kt` exposes to the app layer (`docs/protocol/message-catalog.md:329`); that was not read.

Unknowns that need a first capture, in the order they block the work: the app key (section 7, first row),
the existence of the data sync manager, the transport of the first chunk, the content of the blobs, the
resume of a cut data type.

What the first capture needs on the watch:

1. Logcat with every tag that starts with `SHW - WLOG_`. All the sync logs go to logcat at debug, info,
   warn or error level (`S/defpackage/wff.java:26-80`). The tags to read, in the order the lines appear:
   `SHW - WLOG_WearOsListenerService` (capability change, message received, channel opened),
   `SHW - WLOG_WearOsNodeStatusHelper` (`onReceiveGoogleCapabilityChangeEvent()fff`,
   `capabilityChangeEvent checkSamsungHealthCapability`, `sendCapability()`, `onReceiveShealthCapability()`,
   `deviceConnected()`), `SHW - WLOG_WearOsClientManager` (`[GMS][Receive] Size`, `sendShealthCapability()`,
   `Message sent:`, `PERF_GMS openChannel()`), `SHW - WLOG_HealthNodeMonitor` (`nodeConnected()`),
   `SHW - WLOG_WearableMessageManager` (`onReceiveMessage()`, `[W_MESSAGE][RECEIVE]`, `[W_MESSAGE][SEND]`,
   `gmsResultListener() res :`), `SHW - WLOG_DataSyncManager` (`onChange(). connected`, `DataSyncManager init()`),
   `SHW - WLOG_ProcessSyncRequest` (`[SYNC_DATA] sync start`, `[TICK4]`, `[FINISH]`),
   `SHW - WLOG_DataSyncHelper` (`[HANDLE | REQUEST_DATA]`, `[REQUEST] len`, `[RECEIVE DATA]`),
   `SHW - WLOG_DataSyncUtil` (`[D_SYNC][SEND][REQUEST] seqNo`, `[D_SYNC][RECEIVE][REQUEST]`),
   `SHW - WLOG_WearableDataGetter` (`queryCommonSyncData()`, `getUpdatedData count`),
   `SHW - WLOG_DataMarkingTable` (`temporarySave()`, `saveSharedPref()`), `SHW - WLOG_MessageUtil`
   (`checkAndGetCompressedBody()`). Evidence for each string: the extracts A to W of `N`.
2. A WearableService dump after the capability record: section `97-CapabilityService` must list
   OpenBridge's node with `+ samsung_health_wearable_interaction_protocol`, and section
   `10-TrustedPeersService` shows whether the pair was processed (`W:440-458`, `1560-1565`). The command
   is the one recorded in `docs/samsung/companion-identity.md` section 6.
3. On the phone, OpenBridge's frame log, read with `tools/datalayer_trace.py` as in
   `docs/samsung/companion-identity.md` section 6, to see the requests on `/samsung_health/` with
   their size and the package they were sent as.

Reading the result:

| Symptom on the watch | Cause to test |
| --- | --- |
| No `onReceiveGoogleCapabilityChangeEvent()fff` line for `samsung_health_wearable_interaction_protocol` | the capability record is not visible to the app: switch to the other option (OpenBridge sends B; A is section 1.2) |
| The change arrives, `sendCapability()` is logged, and the phone's JSON gets a `JSONException` line | the capability JSON is not an object: check the text |
| The JSON is accepted, no `nodeConnected()` | the node is not in the list of the capability change, or OOBE is not complete: check `isNearby` and `setup_wizard_has_run` |
| `nodeConnected()` without `DataSyncManager init()` | the manager does not exist: the `CHECK_STATUS` poll creates it |
| `gmsResultListener() res : false` with `sync error` | Play services refused the message: size, path or app key |

## 9. What OpenBridge does (2026-11-29)

Built and unit tested on 2026-11-29, and run on the watch five times from 17:25 to 17:57 (section 6a).
The capability exchange, the answers and the requests of the phone are seen on the wire, and since the
channel fix the first data chunk arrives whole. OpenBridge answers it, and keeps it in the capture.

| Piece | Where | What it does |
| --- | --- | --- |
| The records | `CompanionProfile.SAMSUNG_HEALTH` in `core/datalayer/.../companion/CompanionProfile.kt`, added by the `extras` of `CompanionAdvertiser` | While the Health switch is on, the connection publishes the capability under `com.sec.android.app.shealth` (option B) and joins its trust rule to the `trusted_packages` record. |
| The switch | `HealthSettings` in the app (`health_enabled`, default on) | The Watch screen has a "Health sync" line. The records apply at the next connect. |
| The sync | `SamsungHealthSync` in `core/datalayer/.../health/`, the last link of the listener chain | Answers and polls as the recipe says: see the list below. |
| The messages | `HealthEnvelope`, `HealthBodies`, `HealthCapability` in the same package | The envelope with its gzip body, the request and answer bodies, the capability JSON of the phone. The golden messages of section 3 are unit-tested against this code. |
| The capture | `HealthCaptureLog` in the app | Writes every exchange of the sync, both directions and all three carriers, to `files/health/health-<time>.jsonl`, one JSON object per line with the bytes in Base64. The newest 20 files stay. `tools/health_trace.py` reads them. |
| The state | `HealthStatus` in the app | The watch as it named itself, and the messages received, for the Watch screen. |
| The rows, the store, the writer, the import, the screen | `HealthRows` in `core/datalayer/.../health/`; `HealthStore`, `HealthConnectWriter`, `HealthImport`, `HealthPermissionsRationaleActivity` in `app/.../health/`; `HealthScreen` | The data into Health Connect: section 9.1. |

What `SamsungHealthSync` does, in the order it happens on a connection:

1. It records every exchange under `/samsung_health/`: a message (RPC), a data item, or a channel the
   watch opened, read to its end. The channel needs the transport of 2026-11-29 17:55: an open is answered
   with a control request of type 2, the channel id is a fixed64, and every channel request carries the six
   required envelope fields. Unknown paths of the prefix are recorded and left alone.
2. It answers the watch's capability request with the phone's capability (step 3 of the recipe), as
   `com.sec.android.app.shealth`.
3. Five seconds after the sync, when the watch sent no capability at all, it sends the capability as a
   request, to get the watch's.
4. Once the capability went out, it sends `CHECK_STATUS` every 5 s, 24 times at most, and stops at the
   first answer of the watch. The `last_sync_time` of the poll is what `HealthImport` stored, 0 until a
   chunk was written: a 0 makes the watch send its whole window again at the next run.
5. It then asks the watch for a run with `REQUEST_DATA` (recipe step 10): the status check has reset
   the marking table, and only this request starts a run on it.
6. It answers every `REQUEST` of the watch with `action` `REQUEST_DATA`, `SYNC_DATA` or `LOG_DATA` by a
   `RESPONSE` `SUCCESS` with the same sequence, on the same path. The answer goes out after the app got
   the message, the capture was written, and (for a chunk) `HealthImport` saved it: with `acknowledge`
   off, nothing is answered and the watch keeps its rows for the next run.
7. `request(connection, action, lastSyncTime)` sends a request of the phone (recipe step 10). The
   sync itself uses it for the run request after the status answer, and `HealthImport` for "Sync now",
   "Sync everything again" and the chunk after one that is not the last.

Not done: the database export of step 11, and the twelve other tracker addresses the watch listens on.
The store of the rows and the mapping into Health Connect are section 9.1.

The first capture, in order:

1. The Pixel attached and unlocked, the Health switch on. Install the build; the service reconnects by
   itself after the update.
2. The watch attached over wireless ADB, with a logcat recording of every tag that starts with
   `SHW - WLOG_` (section 8).
3. The OpenBridge log, in this order: `Companion record published: capability
   samsung_health_wearable_interaction_protocol as com.sec.android.app.shealth`, `Samsung Health
   capability from ...`, `Samsung Health capability RESPONSE_CAPABILITY sent`, `Samsung Health status
   check 1 sent`, `The watch's Samsung Health answered the status check`, then `Samsung Health message
   from ...: REQUEST SYNC_DATA ... tables ...`.
4. After a few minutes, the capture from the phone: `adb exec-out run-as org.openbridge cat
   files/health/<file>.jsonl > <capture>`, then `python3 tools/health_trace.py <capture> --body`.
5. A WearableService dump of the watch: sections `97-CapabilityService` and `10-TrustedPeersService`
   (`docs/samsung/companion-identity.md` section 6).
6. Read the result with the table of section 8.

The first capture settles, in this order: which app key the watch takes, whether the data sync manager
exists, whether the first chunk is a channel, what the blobs hold, and the units of the columns.

### 9.1 The data into Health Connect (2026-11-29, 18:45 to 19:15)

| Piece | Where | What it does |
| --- | --- | --- |
| The rows | `HealthRows` in `core/datalayer/.../health/` | Reads a chunk: the eleven tables OpenBridge writes, each row a `HealthEntry` (`datauuid`, `update_time`, `time_offset`, the value with its unit), and the deletions. Unit-tested against the rows of the capture of 17:56. |
| The store | `HealthStore` in the app | SQLite `databases/health_store.db`: by `datauuid`, the `update_time` of the row and `<record type>:<id>` of each record written; the last sync time; a counter per record type. |
| The writer | `HealthConnectWriter` in the app | `buildRecords` maps a row to its records (section 4.6; unit-tested with the constructors of the client). `write` inserts by batches of 100 and offers a refused batch one record at a time. A row that came again unchanged is a duplicate; a changed one has its records removed first. `delete` removes the records of a deleted row, `removeAll` every record of OpenBridge. |
| The import | `HealthImport` in the app | The flow below. Its lines are in the app log and in logcat under `OpenBridgeHealth`. |
| The permissions | manifest, `HealthPermissionsRationaleActivity` | The fifteen `android.permission.health.WRITE_*` permissions. The activity answers `VIEW_PERMISSION_USAGE` with the category `HEALTH_PERMISSIONS`, and `ACTION_SHOW_PERMISSIONS_RATIONALE`: Health Connect answers a request only for an app that has such an activity (`HealthPermissionReader.isRationaleIntentDeclared`, read in the APEX `com.android.healthfitness` of the API 36 image; the lookup uses `MATCH_DEFAULT_ONLY`, so the filters carry `DEFAULT` too). |
| The screen | `HealthScreen` in the app, the tab "Health" | The permissions and the button that asks Health Connect, the write switch (`health_write`, on by default), the last sync, what is in Health Connect by record type, "Sync now", "Sync everything again", "Remove from Health Connect". |

The path of a chunk:

1. The sync hands a `SYNC_DATA` to `HealthImport` before it answers. The chunk is saved as
   `files/health_inbox/<arrival>-<sequence>[-last].json`, its body as it was. When that fails,
   `acknowledge` is false: the watch gets no answer and keeps its rows.
2. The watch gets `SUCCESS` and commits the chunk. From then the phone holds the only copy.
3. `HealthImport` drains the inbox in a coroutine. Nothing is written while the write switch is off or
   the phone has no Health Connect: the chunk then only moves the last sync time. With a permission
   missing the chunk waits. Otherwise every row is written and the chunk is deleted; a write that fails
   in Health Connect leaves it for the next attempt. A chunk marked last moves the last sync time to its
   `device_info[0].last_sync_time`, which the poll and the run request send from then on.
4. A chunk that ends a run makes the runs before it obsolete: it was asked from the same last sync time
   or an earlier one, so it holds their rows. Their chunks not written are dropped, and the inbox holds
   one run at most.
5. A run the phone asks for sends one chunk per request (section 2.6). When a chunk is not the last,
   the next is asked for two seconds later, with the `last_sync_time` of the one before.

What was seen:

- Pixel, build `cb18e36b...` at 18:45: after the install the service reconnected, the run brought its
  chunk (953824 characters), saved as `1795974352554-10036-last.json`, and
  `Health Connect: 15 permission(s) missing, 1 chunk(s) wait` followed. The same with the builds at
  18:48 and 19:12 and with the combined build of 19:21 (the media fixes of another thread merged in);
  each new chunk replaced the old one in the inbox.
- A private emulator (`obhealth_test`, image `system-images;android-36;google_apis;x86_64`, created for
  this and deleted after) with the chunk of 18:48 pushed into its inbox. The first request was refused
  (`E PermissionsActivity: App should support rationale intent, finishing!`), which gave the intent
  filters above. With them Health Connect showed its fifteen types, "Allow all" gave 15 of 15, and the
  write ran from the `StartReceiver` of the install, with no screen open.
- The first write crashed the process in the constructor of `SkinTemperatureRecord`
  (`deltas can not be out of parent time range`), after 183 rows (714 records). The client wants every
  sample strictly before the end of the record, and the last bin of a night starts when the night ends.
  `buildRecords` now ends the record a millisecond later and counts a refused constructor instead of
  letting it end the process; the next start wrote the other 334 rows as 2007 records.
- The store then held 517 rows as 2721 records: steps 321, distance 321, active calories 340, heart
  rate 160 (141 rows of the daily tracker and 19 workouts), HRV 994, oxygen 48, respiratory rate 493,
  sleep 1, exercise 19, floors 18, weight 2, body fat 1, basal metabolic rate 1, height 1, skin
  temperature 1. Nothing was refused. `last_sync_time` is 1795974510750.
- Heartwood 1.2.0 on that emulator, with its read permissions: today 150 steps, 0.07 mi, 7 kcal active,
  1,589 kcal in total; the week 4,413, 4,307, 2,343, 0, 250, 358 and 150 steps from Monday 23 November.
  The rows of the chunk sum to the same (150 steps, 115.0 m and 7.4 kcal today). "Remove from Health
  Connect" emptied the store and Heartwood showed "No data"; the same chunk pushed again wrote the
  2721 records again.

Not seen yet on the Pixel: the grant (another session held its device panel), the write there, and the
run after a written one, which would show a `last_sync_time` other than 0 on the wire.
