# Samsung companion identity

Recorded 2026-11-28 from saved captures and local code, then updated after a hardware run at 23:22 the
same day (section 4a). The handoff's open question was how the watch's `com.samsung.android.wcs.extension`
chooses its phone node.

## 1. Answer

The watch extension (`WCSExt` in logcat) finds its phone with the Wear OS Capability lookup for
`wcs_extension/wcs_extension_for_wearable`. With OpenBridge connected it found no node:

```
11-28 19:10:36.416 WCSExt[1.0]: [WearableDataSender] CapabilityListener is registered
11-28 19:10:52.561 WCSExt[1.0]: [WearableDataSender] ConnectedNode with Capability is name[wcs_extension/wcs_extension_for_wearable] #nodes[0]
11-28 19:13:44.625 WCSExt[1.0]: [WearableDataSender] getConnectedNode
11-28 19:13:44.744 WCSExt[1.0]: [WearableDataSender] Fail to send msg (no connected node id)
```

Source: `captures/2026-11-28_watch-stuck/watch-logcat.log` lines 28870, 35807, 58300 and 58373. The
last line appears 18 times between 19:10:46 and 19:14:32. The second `getConnectedNode` came one second
after OpenBridge's handshake, so the extension re-checks when a node connects and fails on an empty
cached result.

The data-layer session was up the whole time. The watch's WearableService dump shows one active
connection to node `23e5c93d` (OpenBridge), and its `97-CapabilityService` section lists only the local
node `73be8fe4` under every app (`watch-wearable-service-connected.txt`, line 993 onward). A stock phone
publishes one data item per capability its plugin advertises. OpenBridge published none.

## 2. What a stock phone sends

Decoded from `captures/2026-11-27_stock-transfer/hci.log` with `tools/datalayer_trace.py`. The Galaxy S21
(node `b289a3f5`) sent these records right after the watch's `SyncStart`:

| Packet | S21 clock | Record |
| --- | --- | --- |
| 1800 | 18:43:02.064 | watch `SyncStart` |
| 1801 | 18:43:02.070 | phone `SyncStart` |
| 1803 | 18:43:02.076 | `/trusted_packages`, 120 bytes |
| 1804 to 1838 | 18:43:02.078 to .132 | 62 capability records: 50 for `com.samsung.wearable.watch6plugin`, 10 for `com.google.android.gms`, 2 for other apps |

A capability record is a `SetDataItem`. Packet 1809 is the one the watch extension needs:

```
packageName      com.google.android.gms
uri              wear://b289a3f5/capabilities/com.samsung.wearable.watch6plugin/9ca5170f381919dfe0446fcdab18b19a143b3163/wcs_extension%252Fwcs_extension_for_wearable
data             0x73 ("s")
seqId            118
deleted          false (encoded as field 6)
source           b289a3f5
signatureDigest  38918a453d07199354f8b19af05ec6562ced5788
lastModified     1795800912351 (2026-11-27T17:35:12Z)
```

| Fact | Evidence |
| --- | --- |
| Path is `wear://<node>/capabilities/<app package>/<app certificate SHA-1, 40 hex>/<capability name>`. The name is percent-encoded twice, so a `/` becomes `%252F` and never splits the path. | 180 capability records in the capture |
| Payload is one byte: `s` when the capability is present, `d` when it is removed. | 124 `s`, 56 `d`. The 9 `d` records of the watch under its extension match the `-` lines of the watch dump, except `phone_switching`, which was `d` on 11-27 and `+` on 11-28 |
| The owner on the wire is Google Play services, for every phone and every record. It publishes on behalf of the app named in the path. | `packageName` and `signatureDigest` identical on 180 records |
| `source` is the advertising node. | 62 records with `b289a3f5`. Records the watch replayed from its previous phone carry `mig::73be8fe4:2a83c3b1` |
| `seqId` is one counter per node across all its records. | S21: 100, 102, 103 ... 190 |
| `lastModified` is the time the record was first written, in ms. | 17:35:12, eight minutes before the connection |

`/trusted_packages` is the phone's trust map as protobuf: repeated field 1 = entry, entry field 1 = app
key, entry field 2 = repeated app key, app key field 1 = package, field 2 = raw 20-byte digest. The S21's
payload holds one entry:

```
com.samsung.wearable.watch6plugin (9ca5170f…) trusts com.samsung.android.wcs.extension (9ca5170f…)
```

The watch publishes the same kind of item (758 bytes, 5 entries). The first entry is the reverse
declaration: its extension trusts `com.samsung.wearable.watch6plugin` under two certificates,
`9ca5170f…` and `29c647cb…`.

## 3. Why the two apps can read each other's records

Capability records are scoped by app. The watch extension (package `com.samsung.android.wcs.extension`)
reads a record owned by `com.samsung.wearable.watch6plugin` because each app declares the other as a
trusted peer. Both WearableService dumps show it:

| Dump | Section | Entry |
| --- | --- | --- |
| Watch, 2026-11-28 (`watch-wearable-service-connected.txt` line 246) | `10-TrustedPeersService`, local map | `AppKey[com.samsung.android.wcs.extension, 9ca5170f…] - Trusted Peers: AppKey[<hidden#270a2b0e>, 9ca5170f…], AppKey[<hidden#270a2b0e>, 29c647cb…]` |
| Pixel 10a with stock GMS, 2026-11-21 (`captures/2026-11-21_google-user-reference/dumpsys-wearable.txt` line 193) | local map | `AppKey[<hidden#270a2b0e>, 9ca5170f…] - Trusted Peers: AppKey[<hidden#5789ea58>, 9ca5170f…]` |
| Same phone (line 200) | remote map for the watch | `AppKey[<hidden#5789ea58>, 9ca5170f…] - Trusted Peers: AppKey[<hidden#270a2b0e>, 9ca5170f…], AppKey[<hidden#270a2b0e>, 29c647cb…]` |

GMS prints package names as `<hidden#hash>`, one hash per package name on both devices. Two
identifications:

- `<hidden#270a2b0e>` is `com.samsung.wearable.watch6plugin`. The S21 log names it as the package that
  holds the plugin's listener services (`captures/2026-11-27_stock-transfer/s21-wear.log` line 88), and
  the 2026-11-21 phone logcat shows it operating the plugin's connection configuration (from line 1768).
- `<hidden#5789ea58>` is `com.samsung.android.wcs.extension`. The watch dump prints that name in clear for
  the entry the phone dump prints hashed.

The same phone dump files the watch's 39 capability records under the plugin's app (from line 647, section `97-CapabilityService`).
That is the trust at work on the phone side: the plugin listens for watch capabilities such as
`phone_switching`, which the watch advertises under its own package.

The 2026-11-21 dump is the Pixel 10a with Google Play services, before its current state. Its node
`2a83c3b1` is the old phone the watch replayed to the S21. The phone dump lists
`+ wcs_extension/wcs_extension_for_wearable` under the plugin's local node, so the working stock
companion advertised the same record the S21 did.

## 4. What OpenBridge sends now

`core/datalayer/src/main/kotlin/org/openbridge/datalayer/companion/CompanionAdvertiser.kt` publishes
`CompanionProfile.SAMSUNG_WATCH6_PLUGIN` once per connection, when the peer's `SyncStart` arrives. That
is the S21's order in section 2. Four records:

1. The capability record for `wcs_extension/wcs_extension_for_wearable` under
   `com.samsung.wearable.watch6plugin` / `9ca5170f…`, payload `s`.
2. The capability record for `w_apps_media_controller` under the same app, payload `s`: the older media
   control the watch's media controller sends its volume to ([media-bridge.md](media-bridge.md), section 5).
3. The capability record for `adaptive_media_bridging` under the same app, payload `s`: the media bridge
   the watch's media app subscribes on ([media-bridge.md](media-bridge.md)).
4. `/trusted_packages` with the plugin's trust in `com.samsung.android.wcs.extension`.

The watch log names the first capability as the selection key. The other 47 plugin capabilities promise
features OpenBridge does not implement (`contacts_sync_phone`, `w_media_control`, which is the media
control for watches before One UI 5 Watch, `samsung_weather_capability`), so each one belongs in the
profile together with the code that answers what the watch sends for it.

Every record takes its `seqId` from `SeqIdStore` (prefs file `openbridge_seq`, written synchronously).
The first record of a session gets an id above the value the session advertised for its own node in
`SyncStart`. A peer keeps the record with the highest `seqId` per path, so ids must grow across restarts
and reconnects. Before this change OpenBridge advertised 0 and never sent a record.

The switch "Advertise the Galaxy Watch6 plugin identity" in Settings (default on, applies on the next
connect) turns it off for a comparison session.

Verification without hardware:

- `CompanionRecordsTest` encodes both records with the S21's node, `seqId` and `lastModified`, and
  compares the bytes with packets 1803 and 1809.
- `CompanionAdvertiserTest` runs the phone against the loopback fake watch. The records arrive after the
  watch's `SyncStart`, in the S21's order, with `seqId` 1 and 2, once per connection, and continue at 3
  and 4 on the next connection.
- `tools/datalayer_trace.py` reads the Kotlin test's bytes to the same lines as the S21 packets.

## 4a. Hardware run of 2026-11-28, 23:22

The build with the records was installed on the Pixel at 23:20. A normal Connect at 23:22:46 produced the
records with the S21's bytes. The watch dropped the first connection after 0.4 s and kept the reconnect.
On the reconnect OpenBridge sent the capability record (seq 3) and `trusted_packages` (seq 4), and the
watch extension answered within a frame: `/wcs_extension/quickaction/info`, 1846 bytes, from
`com.samsung.android.wcs.extension` to OpenBridge's node. In the four-hour session before, without the
records, the extension had sent no such message. Timeline and files:
`captures/2026-11-28_companion-identity/notes.md`.

That is strong evidence that the watch accepted the capability. The proof is the watch log line
`ConnectedNode with Capability ... #nodes[1]`, which needs the watch attached over ADB.

## 5. Not verified

- The watch log line and the WearableService dump that prove the capability was accepted (section 4a).
- Why the watch drops the first data-layer connection after a popup and keeps the second.
- The setup wizard's "Check your phone to complete setup" screen is not about this capability. It is the
  phone-switching step, which follows the stock plugin's transfer procedure (re-pair, migrating
  data-layer session, OOBE steps). See HANDOFF.md resume step 3.
- The S21's GMS logged capability-change notifications for the phone's own
  `com.samsung.android.wcs.extension` app with empty node lists (`s21-wear.log` lines 35 to 62 and 73 to 83,
  39 notifications), while the apps that own their package on both sides got the watch node (lines 63 to
  70 and 84).
  The cause is unknown. It may belong to that Samsung phone app or to the migration running at the time.
  If the watch's extension receives an empty list too, publishing the record is not enough.

## 6. Next session

1. Normal Connect with both logcat recorders on. The watch needs Wi-Fi for its wireless ADB recorder.
2. OpenBridge's log should show two `Companion record published:` lines within a second of
   "Handshake complete".
3. The watch log should stop printing `Fail to send msg (no connected node id)` for `WCSExt[1.0]`, and
   messages from `com.samsung.android.wcs.extension` should reach OpenBridge (`/indicator_battery`,
   `/w_stf`, `/wearservices/...`).
4. A WearableService dump from the watch should show node `23e5c93d` with
   `+ wcs_extension/wcs_extension_for_wearable` in `97-CapabilityService`, and `23e5c93d` under
   "Nodes with trusted peers data processed" in `10-TrustedPeersService`. The saved dumps start with
   `SERVICE com.google.android.gms/.wearable.service.WearableService`; the command that produced them
   was not recorded. `adb shell dumpsys activity service com.google.android.gms/.wearable.service.WearableService`
   is the likely one. Record the command that works in the runbook.
5. Pull the session's `*.frames.csv` from the phone and read it with
   `python3 tools/datalayer_trace.py --csv <file> --kinds set_data_item`.

If the watch still reports `#nodes[0]` with the two records on the wire, the empty-list case in section 5
is the next thing to test. One variable is the record's app: the old Pixel node also had
`wcs_extension/wcs_extension_for_wearable` under `com.samsung.android.wcs.extension` itself (replayed
record, packet 1901), which the watch reads without any trust rule. Adding that second record to
the profile is a one-line change in `CompanionProfile`.

## 7. The rest of the stock exchange, for later work

Decoded from the same capture. OpenBridge sends rows 1 to 6, 8, 9 and 15 to 19 since 2026-11-29 (section 8),
one `/battery/refresh` of the two. The rest is open.

The plugin talks to the watch as `com.samsung.wearable.watch6plugin` with `signatureDigest`
`9ca5170f381919dfe0446fcdab18b19a143b3163` (40 hex in `Request.signatureDigest`). Every stock RPC also
sets `generation = 2` and `unknown5 = 0`. OpenBridge's default `rpcGeneration` is 1. OpenBridge sends
`unknown5 = 0` because the stock Watch6 rejects RPCs that omit this field.

| Order | Path | Direction | Content |
| --- | --- | --- | --- |
| 1 | `/settings/rpc` | phone to watch | protobuf settings, `settings.COMMAND` |
| 2 | `/timezone/rpc` | phone to watch | protobuf settings: UTC offsets, dates, `TIME_ZONE` |
| 3 | `/wcs_extension/internal/feature` | phone to watch | JSON, phone model, locale, timezone |
| 4 | `/wcs_extension/quickaction/info` | phone to watch | request |
| 5 | `/wcs_extension/internal/packages` | phone to watch | request. The watch answers with its app list (14.5 KB at 18:43:18.751) |
| 6, 8 | `/wcs_extension/internal/status` | phone to watch | responses: quick responses support, then locale, plugin version 2.2.13, OS version, SIM country |
| 7 | `/wcs_extension/internal/p2p` | phone to watch | phone Wi-Fi P2P address |
| 9 | `/wcs_extension/internal/connection` | phone to watch | `set_device_activation`, `enable: true` |
| 10 | `/wcs_extension/quickaction/info` | phone to watch | request |
| 11 to 14 | `/wcs_extension/sysui/notification/settings` | phone to watch | notification settings and the allowed apps list |
| 15 | `/wcs_extension/sysui/widget` | phone to watch | request |
| 16 | `/wcs_extension/sysui/notification/bridge` | phone to watch | feature exchange |
| 17, 18 | `/battery/refresh` | phone to watch | protobuf, request id |
| 19 | `/wcs_extension/sysui/nowbar/settings` | phone to watch | request |

The watch answers after its sync: `/wearservices/feature/spec`, `/indicator_battery` (asks for the
phone battery five times between 18:43:06 and 18:43:41), `/wcs_extension/internal/feature`, `/status`, `/packages`, `/text_template`,
`/settings/rpc` (`settings.HOME_TIME`, the phone answers `COMPANION_TIME`), `/w_stf` (watch battery),
`/w_alarm/resetweardb`, and `/adaptive_media_bridging/rpc/watch_request` with a session id. That last
pair (`watch_request` then `media_update` from the phone) is the stock media path, to decode when the
media bridge is implemented.

Other phone records after the sync, for the same reason:

- `protogensettings/network_state/proxy_dns_servers` (plugin-owned, 35 or 44 bytes): field 1 is the
  phone's DNS servers joined with `;`, each one the base64 of its 4 or 16 address bytes. Field 2 is the
  time in ms. The bundled SDK republishes it when the active network's DNS list changes. The watch's
  proxy network had `8.8.8.8` and `192.168.1.39` on 2026-11-28 without this record, so it is not the
  cause of the Wi-Fi-off failure. It keeps LAN names resolving once the phone is on the home network.
- `/peers` (Google Play services as owner): the phone's view of the network (`ids`, `names`, `isWatch`,
  `name`). GMS-internal. No consumer found.
- `/setup/sync_marker/<watch>`, written then deleted by the phone after the sync. GMS-internal.

Three `Connect` fields differ between the S21 and OpenBridge and did not stop the handshake: the S21
sends field 6 (`0`), field 11 (`35`, the watch sends `36`) and field 12 (`0`), OpenBridge sends field 7
(its node id as network id) and none of the others.

## 8. The opening burst (2026-11-29)

What the stock plugin sends when the data-layer connection is up, and what OpenBridge sends of it.

The S21 sent 19 RPCs in 0.44 s, right after its `Connect` and before its `SyncStart` (packets 1748 to 1796,
18:43:01.570 to 18:43:02.010), as `com.samsung.wearable.watch6plugin` with its digest. The third one carries
the name of the phone, and the watch's extension keeps it as the name of its phone. A watch that last saw a
Galaxy S21 shows that name until this message arrives.

OpenBridge sends twelve of them, in the stock order ([PluginHandshake.kt](../../core/datalayer/src/main/kotlin/org/openbridge/datalayer/companion/PluginHandshake.kt)):

| Order | Path | Body | Values from |
| --- | --- | --- | --- |
| 1 | `/settings/rpc` | `settings.COMMAND` = 0. The time service of the watch starts an update (`TimeCompanionClientLegacy`). | stock bytes |
| 2 | `/timezone/rpc` | current offset, offset after the next time change, date of the calculation, raw offset, date of the next change, zone id | the phone's zone and clock, stock formula |
| 3 | `/wcs_extension/internal/feature` | JSON `feature_exchange` with `deviceBtName`, `screenWidth`, `screenHeight`, `deviceName`, `modelNumber`, `vender`, `isTablet`, `csc`, `locale`, `timezone`, `time`, `sepLiteDevice`. `deviceId` is the node id of the watch. | the phone |
| 4 | `/wcs_extension/quickaction/info` | request `quick_settings` | stock bytes |
| 5 | `/wcs_extension/internal/packages` | request `wappslist`. The watch answers with its app list. | stock bytes |
| 6 | `/wcs_extension/internal/status` | `active_info` | stock bytes |
| 7 | `/wcs_extension/internal/status` | JSON `status_exchange`: locale, `fbeMode`, `pluginVersion`, `mcc`, `mnc`, `devicePlatformVersion`, `oneUiVersion`, `swVersion`, `SDKVersion`, `timezone`, `time`, `simCountry`, `roamingStatus` | the phone, plugin version stock |
| 8 | `/wcs_extension/internal/connection` | `set_device_activation`, `enable: true` | stock bytes |
| 9 | `/wcs_extension/sysui/widget` | request `addable_tile_info` | stock bytes |
| 10 | `/wcs_extension/sysui/notification/bridge` | `notification_feature_exchange`, version 1.0.0 | stock bytes |
| 11 | `/battery/refresh` | `request_id` = the clock | the phone's clock |
| 12 | `/wcs_extension/sysui/nowbar/settings` | request `request_package_list_update` | stock bytes |

Not sent: `/wcs_extension/internal/p2p` (the Wi-Fi P2P address of the phone), the second `quickaction/info`, the
four `/wcs_extension/sysui/notification/settings` messages of the capture (notification settings and the
allowed apps list), and the second `/battery/refresh`.

When. `PluginHandshake` is in the listener chain below `CompanionAdvertiser` and sends in
`onHandshakeComplete`, once per connection. The transport queues our `SyncStart` before that callback, so the
order on the wire is our `Connect`, our `SyncStart`, the burst, then the companion records once the watch's
`SyncStart` arrives. The stock phone sent the burst before its `SyncStart`. The Developer screen has the
section "Phone name on the watch" with the switch "Plugin handshake" (key `plugin_handshake`, default on) and
the name (key `phone_name`, empty is `Build.MODEL`). Both apply on the next connect. The app log has one line
per message, "Plugin handshake: <path> (<n> bytes)".

What the watch does with it (its decompiled extension, `StatusInfoManager` in `analysis/watch/jadx/ClockworkWcsExt`):

- It stores each value by its JSON type in its companion information and notifies the matching URI of its
  companion provider. So `SDKVersion` is a string on the wire, as the stock plugin sends it.
- `deviceName` is stored under the companion device name. Which screen shows it, and whether that screen
  follows the provider, is not known from the decompiled code.
- It adopts the time zone of the phone when it differs from its own, and starts a time sync.
- With the status exchange it adopts the locale of the phone when that differs from its own.
- It answers `feature_exchange` and `status_exchange` with its own values (message type 4) on the same paths.
- Its notification settings show "Phone notifications on watch" only when `vender` is "samsung".

Inferred, where the capture shows only the S21's value:

- `deviceName` is the Developer name, else `Build.MODEL`. The stock plugin sends the device name of the
  phone's settings.
- `vender` is `Build.BRAND`, "google" on a Pixel. The S21 sent "samsung".
- `csc` is empty. The S21 sent its sales code.
- `deviceBtName` is the Bluetooth address of the saved watch. That is what the stock plugin sends there.
- `screenWidth` and `screenHeight` are fixed at 1080 and 2340. The stock plugin reports the window without
  the system bars (1080 by 2320 on the S21). No decompiled watch app reads the two values.
- `isTablet` false, `sepLiteDevice` "false", `mcc` and `mnc` empty, `simCountry` empty, `roamingStatus` false,
  `fbeMode` true, `oneUiVersion` 0.
- The time zone body follows the plugin's own time sync (bundled library, package
  `com.google.android.libraries.wear.companion.timesync.impl`): the next transition from java.time, and the
  offset ten days ahead.
- The envelope of each RPC carries `unknown5` 0, as the stock sends. The generation is a stored one per
  process and the ids count from 1 per process, as a stock node does (message-catalog §6.1). The priority
  (field 13) is not sent.

Verification without hardware: `PluginHandshakeTest` (core/datalayer) compares eight constant bodies, and the
time zone body and the status exchange at the clock of the capture (packets 1749 and 1772), with the S21 bytes,
and runs the handshake against the loopback watch. Nothing of it ran on a device.

Not verified: whether the label on the watch changes at once or at the next connection. What the watch
sends after the burst is in section 9.

## 9. Hardware run of 2026-11-29, 14:25

`PluginHandshake` in the listener chain (commit `e73c3af`), build `f86c25ec…` on the Pixel 10a, with
`unknown5 = 0` and the request ids of message-catalog §6.1 on every RPC. The phone's capture
`20261129-132500_rfcomm_s01.frames.csv` (UTC in the name) holds the exchange.

The phone sends the twelve messages of section 8 in wire order, ids 1 to 12, right after its `Connect`
and before its `SyncStart`, as the S21 does. The watch's extension answers within its sync:

| Path from the watch | Bytes | `msgId`, `msgType` |
| --- | --- | --- |
| `/wcs_extension/internal/feature` | 1526 | `feature_exchange`, 4: the watch's model, build, battery |
| `/wcs_extension/internal/status` | 442 | `status_exchange`, 4: `countryCode` `FR`, Wear OS 6.0, Play services 26.45.31 |
| `/wcs_extension/internal/packages` | 11975 | `wappslist`, 3: the app list |
| `/wcs_extension/internal/text_template` | 751, 767 | the quick replies and the emoji |
| `/wcs_extension/quickaction/info` | 1840 | `quick_settings`, 3: the order of the quick settings |
| `/wcs_extension/internal/connection` | 108 | `set_device_activation`, 3, `result` 0 |
| `/wcs_extension/sysui/notification/bridge` | 171 | `notification_feature_exchange` from the watch |
| `/wcs_extension/sysui/nowbar/settings` | 594 | `update_package_list_to_phone` |

The same burst went out at 13:33 under ids 1 to 12 that the watch had already taken, and reached no
app (§6.1). OpenBridge answers none of these messages. They are the input for the features behind
them. Whether the watch shows the phone as "Pixel 10a" now was not checked: the watch's wireless
debugging went off at 14:17.
