# Phone app rebuild plan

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

Status on 2026-11-29 at 05:50: stage 1 is built and unit tested on the Ubuntu VM, the device-free parts
of stage 2 (Set up a watch, the per-app Notifications screen, the phone network on the Internet screen),
and a first media bridge (`docs/samsung/media-bridge.md`) with the Media screen. Battery and the run on
the watch are open. None of it ran on a device. Stages 3 and 4 still wait for the feature inventory
(`stock-features.md`), which was not written. Details and the open points: `HANDOFF.md`.

1. **Foundation.** `CompanionService` with boot start and auto-reconnect; `BridgeController` split;
   navigation shell with Material 3; Watch, Developer and Internet screens; Dev TCP and loopback removed.
2. **Core features.** Set up a watch; Notifications with the per-app list; Media (once the media bridge
   is implemented); battery on the Watch screen.
3. **Watch settings.** The data-layer-only settings of the inventory, smallest first: find my watch,
   quick replies, sound mode, display, do-not-disturb sync, calls and texts.
4. **The rest.** Watch faces, tiles, apps, software update, accounts: each after its feasibility and size
   are known.

## 3a. Health data into Health Connect (added 2026-11-29 02:15)

The user asked for the watch's health data (sleep, heart rate and the rest) on the phone, where the
Heartwood viewer (`dev.easonhuang.heartwood`) reads Android Health Connect. The Pixel has Health Connect
(`com.android.healthconnect.controller`) and Heartwood; nothing writes into Health Connect today.

On the stock setup the flow is: watch, Samsung Health on the phone, Health Connect, third-party apps. For
OpenBridge there are two doors:

| Door | Carries | State |
| --- | --- | --- |
| Google's fitness sync. The watch's Play services sends Health Services data to the phone node that advertises `com.google.android.gms.fitness.service.wearable.RECEIVE_WEAR_DATA_CAPABILITY` (the S21 advertised it; the watch keeps the record). | Steps, distance, calories, floors, heart rate and what else Health Services holds. Probably not sleep stages and stress. | The sender's classes keep their names in the watch's decompiled Play services (`com/google/android/gms/fitness/service/wearable/`). Research running since 02:13: `docs/health/google-fitness-sync.md`. |
| Samsung's health sync. The watch's Samsung Health (`com.samsung.android.wear.shealth`) advertises `samsung_health_wearable_interaction_protocol`. | Everything Samsung Health tracks: sleep stages, stress, SpO2, energy score, workouts. | Neither end is on disk: the watch's app can only be pulled from the watch, and the phone side is Samsung Health with its watch plugin. Research needs one of them. |

Stage: after media. OpenBridge then needs the Health Connect client library (`androidx.health.connect:connect-client`)
and the write permissions for the record types it inserts.

## 4. Defaults chosen

The user can change any of these:

- The look is Material 3 with the system color scheme; the home screen is the watch, not a log.
- Developer tools stay in the app but out of sight.
- No store, account or cloud feature is faked. What cannot work on a phone without Google Play
  services is shown as not available, with the reason.

## 5. Open until the inventory lands

- The exact list and order of the stock app's features.
- Which watch settings are plain data items and which need Google's companion SDK accounts.
- Whether the stock app's "find my watch" is Samsung's module or Google's.
