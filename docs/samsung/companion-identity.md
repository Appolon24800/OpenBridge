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
is the S21's order in section 2. Two records:

1. The capability record for `wcs_extension/wcs_extension_for_wearable` under
   `com.samsung.wearable.watch6plugin` / `9ca5170f…`, payload `s`.
2. `/trusted_packages` with the plugin's trust in `com.samsung.android.wcs.extension`.

Only these two. The watch log names that capability as the selection key. The other 49 plugin
capabilities promise features OpenBridge does not implement (`contacts_sync_phone`, `w_media_control`,
`samsung_weather_capability`), so each one belongs in the profile together with the code that answers
what the watch sends for it.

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

Decoded from the same capture. OpenBridge sends none of it yet.

The plugin talks to the watch as `com.samsung.wearable.watch6plugin` with `signatureDigest`
`9ca5170f381919dfe0446fcdab18b19a143b3163` (40 hex in `Request.signatureDigest`). Every stock RPC also
sets `generation = 2` and `unknown5 = 0`. OpenBridge's default `rpcGeneration` is 1 and it omits
`unknown5`.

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
