# Phone app rebuild plan

Status on 2026-12-22: version 0.4.0 is the app written again in Rust, with a Slint interface. The parts are
described in [contracts.md](../rust/contracts.md). The Kotlin app this plan speaks of ends with commit
`96957e7` (v0.3.2), and the file names below refer to it.

| Screen | State in 0.4.0 |
| --- | --- |
| Watch (home) | The watch with its battery and one button, then one row for each feature. The bar of five tabs is gone: the rows open the pages. |
| Set up a watch | Four steps, of which only the current one is open. Phone switching is behind one row. |
| Notifications, Media, Internet, Health | Done |
| Watch settings | Read only. The watch sends 58 settings that OpenBridge can name. Writing one back has no capture yet. |
| About the watch | Name, model, software, battery and the number of apps, as far as the watch sent them |
| Developer | Seven taps on the version |

The interface has no accessibility tree on Android: Slint 1.19 does not offer one there, so TalkBack does not
read it. The Kotlin app named its switches for TalkBack.

Written 2026-11-29 at 02:05 Europe/Paris, after the user asked for "a full cleanup, simplification and
redesign of the phone app, with all the features of the original wearable app". It is the reference for
the rebuild. The feature inventory of the stock app is being written separately
([stock-features.md](stock-features.md), [matrix](../../analysis/redesign/stock-feature-matrix.csv)) and
fills in stage 3 and 4.

## 1. What is wrong today

Facts from the code of 2026-11-29:

- The session runs only while the user keeps it. `ConnectionService` returns `START_NOT_STICKY`, stops
  itself when the session ends, nothing starts it after a reboot or an app update, and the proxy and the
  notification bridge stop with it. Each app install ends the connection (it happened at 01:45 and 01:53).
- The main screen is an engineering console: transport buttons (RFCOMM or Dev TCP to a fake watch), a
  scanner list with RSSI, proxy counters and a frame log with hex dumps. The settings screen holds node id,
  sequence ids and twelve handshake fields next to the notification access button.
- `BridgeController` (about 620 lines) owns identity, handshake overrides, sequence ids, transport
  choice, target, proxy, transfer, logging, bridges, frame dumps and the two Samsung identity switches.
- Two screens switch on one boolean (`showSettings` in `MainActivity`). There is no navigation, no
  setup flow, no per-app notification list, no battery, no media, no find-my-watch.
- The loopback codecs of the fake watch (`LoopbackCodec`, `BridgePaths.MEDIA`,
  `NotificationBridge`) still run in the app in Dev TCP mode. `testserver/` is its fake watch.
- Three of the four features the user asked for are not there for a real watch: media control, a
  per-app notification list, and internet with watch Wi-Fi off (implemented, untested).

## 2. Target shape

### Screens

| Screen | Content | Stage |
| --- | --- | --- |
| Watch (home) | The watch: name, connection state, time last seen, battery. One primary action (Connect, or Disconnect while connected). One line per service with its switch: Notifications, Media control, Internet over Bluetooth (session and bytes). Then the list of features the inventory confirms. | 1 (shell), 2 |
| Set up a watch | First run, and from settings: nearby or bonded watch, system pairing, permissions (Nearby devices, Notifications), and for a watch that has another phone the transfer with account check (today's "Phone switching"). | 2 |
| Notifications | Switch, status of notification access, and the list of apps that may show on the watch, each with a switch and its app icon. | 2 |
| Media | Switch, the session the phone is playing (title, artist), and buttons to check play, pause, next, previous and volume from the phone. | 2, after the media bridge |
| Internet over Bluetooth | Switch, proxy state, bytes relayed, the phone network in use, and the hint to turn Wi-Fi off on the watch. | 2 |
| Watch settings | The stock app's watch settings that go over the data layer alone (sound, display, battery, calls and texts, and so on, as the inventory lists them). | 3 |
| About the watch | Model, firmware, battery, storage, node and connection details; software update state. | 3 |
| Developer | Hidden behind seven taps on the version: transport, identity, sequence ids, handshake fields, capability records, frame log and dumps, association, transfer internals, raw log. This is today's main and settings screen. | 1 |

Features of the stock app that depend on a store, an account or a cloud (watch face store, app installs,
accounts, mobile plans) open the matching screen on the watch or are listed as not available. That is
decided feature by feature from the inventory.

### Architecture

- `CompanionService` replaces `ConnectionService`: one foreground service (`connectedDevice`) that owns
  the session, starts on boot and after an update, reconnects by itself, and survives the app being
  swiped away. "Disconnect" pauses it until the user connects again. The proxy, the notification bridge
  and the media bridge live as long as it does.
- `BridgeController` is split into small owners with a `StateFlow` each: `ConnectionController`
  (session, target, reconnect policy), `NotificationSettings` (master switch, per-app list),
  `ProxyController` (service state and counters), `MediaController`, `LogStore`, and `DeveloperOptions`
  (identity, sequence ids, handshake).
- One `CompanionEngine` wires them to the data layer: the session, the listener chain
  (`CompanionAdvertiser`, `BridgerPublisher`, the media bridge) and the proxy.
- The core modules stay as they are (`core/transport`, `core/transport-bt`, `core/datalayer`,
  `core/proxy`), with their JVM tests. `core/bridges` becomes the home of the feature bridges.
- Preferences keep the names that hold state worth keeping (node id, sequence ids, target, proxy
  counters). Everything else moves into one typed settings store.

### Removed

- Dev TCP mode, the fake watch endpoint and the loopback codecs from the app.
- The frame log from the main screen (it stays in Developer).
- The twelve handshake fields from the settings a user sees.

## 3. Stages

Each stage ends with a build that still connects, bridges notifications and relays the watch's internet.

Status on 2026-11-29 at 05:42: stage 1 is built and unit tested on the Ubuntu VM, the device-free parts
of stage 2 (Set up a watch, the per-app Notifications screen, the phone network on the Internet screen),
and a first media bridge (`docs/samsung/media-bridge.md`) with the Media screen. Battery and the run on
the watch are open. None of it ran on a device. Stages 3 and 4 are updated from the wire inventory
(`stock-features.md`); the inventory of the stock app's screens is still open. Details: `HANDOFF.md`.

1. **Foundation.** `CompanionService` with boot start and auto-reconnect; `BridgeController` split;
   navigation shell with Material 3; Watch, Developer and Internet screens; Dev TCP and loopback removed.
2. **Core features.** Set up a watch; Notifications with the per-app list; Media (once the media bridge
   is implemented); battery on the Watch screen.
3. **Watch settings** (updated 2026-11-29 05:40 from [stock-features.md](stock-features.md), an inventory
   of the stock exchange on the wire). Sound mode, display and do-not-disturb sync are typed data items
   under `w_module_sec_watch_setting/` and `protogensettings/`, written back with `from: phone`. Quick
   replies are one JSON RPC (`/wcs_extension/internal/text_template`). The reject messages for calls are
   a data item. None needs an account. Order, smallest and best evidenced first: do-not-disturb sync (one
   boolean), sound mode, display, quick replies, the reject messages, find my watch (one capture with the
   button pressed is needed first), battery (what makes the watch send its level is not known). The
   notification settings of the bridge (`app_settings`, the per-app switches of the stock app) come after
   the Notifications screen has run on the watch.
4. **The rest.** Readable over the data layer: the current watch face and the list of faces, the list of
   tiles, the watch's app list. Not available on a phone without Samsung's account and cloud: the face
   and app stores, accounts, eSIM, backup. The software update menu travels over the data layer
   (`/wfota`); the update itself comes from Samsung. Each starts after its payload is read. The
   inventory of the stock app's screens with their sizes is still open.

## 3a. Health data into Health Connect (added 2026-11-29 02:15)

The user asked for the watch's health data (sleep, heart rate and the rest) on the phone, where the
Heartwood viewer (`dev.easonhuang.heartwood`) reads Android Health Connect. The Pixel has Health Connect
(`com.android.healthconnect.controller`) and Heartwood; nothing writes into Health Connect today.

On the stock setup the flow is: watch, Samsung Health on the phone, Health Connect, third-party apps. For
OpenBridge there are two doors:

| Door | Carries | State |
| --- | --- | --- |
| Google's fitness sync. The watch's Play services sends Health Services data to the phone node that advertises `com.google.android.gms.fitness.service.wearable.RECEIVE_WEAR_DATA_CAPABILITY` (the S21 advertised it; the watch keeps the record). | Steps, distance, calories, floors, heart rate and what else Health Services holds. Probably not sleep stages and stress. | Settled 2026-11-29 16:40: it carries nothing on this watch. A dump of its Play services shows a fitness store with step count only, recorded by Play services itself under the account `none`, which the sync ignores ([google-fitness-sync.md](../health/google-fitness-sync.md), section 7). H1 and H2 of 3a.1 stay unbuilt. |
| Samsung's health sync. The watch's Samsung Health (`com.samsung.android.wear.shealth`) advertises `samsung_health_wearable_interaction_protocol`. | 91 data types as whole table rows: heart rate bins, stress, SpO2, respiration, HRV, sleep tables, workouts with their routes, floors, steps, skin temperature, and the goals and settings. The raw continuous samples and the daily summaries stay on the watch. | Protocol read from the watch's app on 2026-11-29 ([samsung-health-sync.md](../health/samsung-health-sync.md)). The phone side ran on the watch (3a.2): the first chunk arrived at 17:56 and, since 18:48, goes into Health Connect (fifteen record types), verified with that chunk on an emulator; on the Pixel the grant is open. |

Stage: after media. OpenBridge has the Health Connect client (`androidx.health.connect:connect-client:1.1.0`)
since 3a.2 D4, with the write permissions of the fifteen record types it inserts.

### 3a.1 Plan for door 1 (added 2026-11-29 05:45, from [google-fitness-sync.md](../health/google-fitness-sync.md); parked at 16:40)

The research of door 1 is done and has a "minimal recipe" (its section 5). It is parked: the watch's own
state shows the store the recipe would read holds step count under the account `none`, and the sync
ignores that account at every trigger (the document's section 7). No message of the protocol was
ever captured: every field meaning comes from decompiled code, and the ones marked "inferred" there are
the first thing to check on the watch. Order:

- **H1, no device needed.** A pure-JVM `fitness` package in `core/datalayer`: the listener for the eight
  `/WearablesSync/` request paths (split as in section 2.2 of the document), the minimal answers of the
  recipe's table, and the decoders for the data point list (`eqqp`) and the session list (`eqsj`), with
  schemas recovered by `tools/nano_schema.py` from the watch's Play services. Unit tests build their
  vectors from the recovered schemas, since there is no capture. The capability record
  `RECEIVE_WEAR_DATA_CAPABILITY` as Google Play services (`AppIdentity.GMS`, payload `s`), published once
  per connection like the plugin records, and only while the Health switch is on.
- **H2, no device needed.** The Android side: `connect-client` in the version catalog, the `WRITE_*`
  permissions of the record types in the manifest (steps, distance, active energy, basal metabolic rate,
  heart rate, oxygen saturation, respiratory rate, sleep session, exercise session), a store that inserts
  the records with `dataOrigin` OpenBridge and remembers the acknowledged change ids per account, and a
  Health screen with the switch, the state of the permissions and the counts per type.
- **H3, with the watch.** The first run of recipe step 7: log every `/WearablesSync/` message, check the
  inferred fields on real data (the unit of distance and calories, the sleep segment types), and read
  the result in Heartwood.

Open point before H1. The fitness document reads payload `d` as "capability off", and both stock phones
wrote `d` for the receive capability. The media bridge of the same capture shows the other reading: the
S21 wrote `d` for `adaptive_media_bridging` and the watch used its media bridge
([media-bridge.md](../samsung/media-bridge.md)). If `d` means present, the watch had a phone to sync to
during those 70 seconds and sent nothing, for a reason that is not on the wire: no signed-in account,
the event-driven flag off, or nothing unsynced. The first run on the watch settles it. Publish `s`, as
the recipe says, and read the watch's `Fitness` log.

Size: H1 about the size of the media bridge; H2 a screen and a store, plus the permission flow that
Health Connect imposes (one consent per record type). What this door does not carry stays as section 3a
says: sleep stages, stress and the energy score of Samsung Health need door 2, and neither end of it is
on disk.

### 3a.2 Door 2 (added 2026-11-29 17:20, from [samsung-health-sync.md](../health/samsung-health-sync.md))

The watch's Samsung Health was pulled and decompiled on 2026-11-29, and its sync was read end to end.
Every message is JSON: a capability exchange on `/samsung_health/capability`, then `REQUEST_DATA`,
`SYNC_DATA` chunks and `LOG_DATA` on `/samsung_health/wearable_message/<sequence>`, each waiting for a
`RESPONSE` with the same sequence. The data is whole rows of the watch's tables, with the column names.
The metric by metric list is [watch-metrics.md](../health/watch-metrics.md).

- **D1, done, no device.** The phone side: `CompanionProfile.SAMSUNG_HEALTH` (the capability record and
  the trust rule), `SamsungHealthSync` (the capability answer, the `CHECK_STATUS` poll, the answers, the
  channel), the capture under `files/health`, the "Health sync" line on the Watch screen, and
  `tools/health_trace.py`. Root tests 246 (122 in core/datalayer), lint 0 errors.
- **D2, done 2026-11-29 17:56.** The first capture
  ([status/2026-11-29-health-sync-first-capture.md](../../status/2026-11-29-health-sync-first-capture.md)).
  The watch takes OpenBridge as the phone's Samsung Health; the sync manager exists; the first chunk comes
  in a channel; the blobs are gzip over Base64 and inflate to JSON with column names. The chunk arrived
  whole (859 rows from 93 tables) after the channel protocol of `core/transport` was corrected
  (message-catalog 9.4).
- **D3, done 2026-11-29 18:48.** `HealthStore` in the app keeps by `datauuid` what went into Health
  Connect, with the `last_sync_time` of the last chunk written, which the poll and the run request send
  from then on.
- **D4, done 2026-11-29 19:09, on an emulator.** The mapping into Health Connect (section 4.6 of the
  protocol document): steps, distance, active energy, heart rate, SpO2, respiration, HRV, sleep,
  exercise sessions, floors, skin temperature, weight with body fat and basal metabolic rate, height.
  The exercise type ids are in `watch-metrics.md` section 5; the sleep stages are not sent; the units
  are those of the capture of 17:56. Every chunk is saved in an inbox before the sync answers and
  written from there. Seen with the real chunk on a private emulator: 517 rows as 2721 records, and the
  same numbers in Heartwood as in the rows of the watch
  ([status/2026-11-29-health-connect-write.md](../../status/2026-11-29-health-connect-write.md)). On the
  Pixel the write waits for the grant.
- **D5, later.** The twelve other tracker addresses the watch listens on, the database export, the
  Samsung Health Monitor capabilities (ECG, blood pressure), and the live workout stream of Play services
  on `/android/health/tracking`.

Rule for D2 and after: OpenBridge answers `SUCCESS` only once the chunk is written to the capture, and
the switch `acknowledge` of `SamsungHealthSync` turns the answers off for a capture that must leave the
marking table of the watch as it is.

## 4. Defaults chosen

The user can change any of these:

- The look is Material 3 with the system color scheme; the home screen is the watch, not a log.
- Developer tools stay in the app but out of sight.
- No store, account or cloud feature is faked. What cannot work on a phone without Google Play
  services is shown as not available, with the reason.

## 5. Open until the inventory of the stock app's screens lands

- The exact list and order of the stock app's features, with their sizes per screen.
- Which watch settings need Google's companion SDK accounts: none of the settings seen on the wire does;
  the stores, accounts and eSIM do (section 3 above).
- The message of "find my watch": both sides advertise Samsung's `w_apps_find_my_watch` capability and
  no press was captured, so whether it is Samsung's module is likely and not shown.
