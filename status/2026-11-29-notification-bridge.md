# 2026-11-29 notification bridge, 00:54 to 01:45

Result: OpenBridge sends the phone's notifications to the watch the way the stock phone does, as data items of Google's notification bridge. The code builds and its tests pass. It has not run on the watch: the Pixel left USB and the watch's wireless debugging port closed at about 01:25, before the install.

Protocol record: [notification-bridge.md](../docs/samsung/notification-bridge.md).

## Timeline

- 00:54:23. The user pressed Disconnect in the app; the watch showed its "phone disconnected" icon. Connect restored the session at 00:54:28.
- The watch's label "Galaxy S21 5G" is the phone name the S21's app stored on it on 11-27 (watch dump `watch-wearable-service-now.txt`, lines 380 to 386: the watch-face module still addresses the S21's node `b289a3f5`, `DROPPED no route to target`). The user does not want work spent on it. The handshake burst written for it (`PluginHandshake.kt`, unwired) now compiles.
- 00:55 to 01:25. Findings, each from decompiled code on both ends:
  - Samsung's `notificationbridge` module does not carry notification content.
  - The stock plugin bundles Google's Wear Companion SDK 6.1.9, with its own notification listener (`CompanionNotificationListenerService`, `C1811vp`, `C0374Rq`, `zzewl`).
  - Notifications are data items at `/bridger/stream_item:<node>:<package>:<id>:<tag>:<key>` with a `DataBundle` payload. The payload schema is in the watch's WearServices (`DataBundle.java`) and in the stock capture (306 DataMap items).
  - The receiver is the watch's WearServices (`com.google.wear.services.notification.bridger`), not Play services. Google's code in the watch's Play services only bridges from iPhones.
  - Dismissal on the watch deletes the item; an action is an RPC on `/bridger/rpc`, answered on `/bridger/result`.
- 01:32. `:core:datalayer:testDebugUnitTest` passed, 59 tests (15 new).
- 01:34. Root build passed (bridges and app tests, lint, `assembleDebug`), 109 tests, lint 0 errors and 8 warnings. APK SHA-256 `11d3bcaded99db15fd89e89016956931f69b6a86e4954fbd2deadafe57dccbb4`.
- 01:25 (noticed at 01:36). Both adb recorders had ended with exit 255. `adb devices` lists only a Lenovo tablet; `lsusb` shows no Google device; `adb connect 192.168.1.120:45647` is refused.

## What the tests show

- `BridgerCodecTest`: the DataBundle writer is byte-identical to four stock bodies of the 2026-11-27 capture (bool, int, int with long, string). The item path has the stock format. The payload has the keys the watch reads. The action RPC and its result round-trip.
- `BridgerPublisherTest`: against a watch-role connection, nothing is sent before the watch's `SyncStart`; what the watch reports holding decides what is sent again after a restart; a deletion from the watch reaches the host and a deletion of another phone's item does not; an action RPC runs the host and is answered on `/bridger/result`.
- `tools/test_datalayer_trace.py`: 18 tests; the tool decodes DataBundle payloads and bridger items (`--payload`).

## Mistakes made and fixed during the session

- A scripted edit wrote one file's content into another (`BridgerPublisher.kt` received a copy of `BridgerPayloads.kt`). Caught by the compiler, rewritten from the version that had passed nine tests.
- The first publisher tests assumed the watch sends no `SyncStart` by itself. It sends one with the handshake, as the capture shows (packet 1800). The fake watch now reports what it holds through it.
- Three bugs found by the tests: a bounds check after an array access in the path decoder, a path cut at the wrong slash, and an emoji split into two surrogates by the encoder.

## Next

1. Install the build, grant or check notification access, connect, post a test notification, read the OpenBridge log and the watch's logcat (`WBridgedItemsController`).
2. Dismiss on the watch and on the phone; tap an action button.
3. Icons as assets, then media and volume.

## First run on the watch, 01:45 to 01:48

Build `11d3bcad…` installed at 01:45:28, session connected at 01:45:50. Capture: `captures/2026-11-29_notification-bridge/20261129-004550_rfcomm_s01.frames.csv` (585 frames) and `pixel-logcat.log` in the same directory.

- The watch's `SyncStart` now lists OpenBridge's node: table `[('23e5c93d', 14), ('mig::73be8fe4:23e5c93d', 9), ('73be8fe4', 177311)]`.
- Frame 7: the first item went out after the capability records, seq 17, 930 bytes (`app.seamlessupdate.client`, "Device is up-to-date"). `tools/datalayer_trace.py --payload` decodes it.
- Frame 575: the watch sent that item back with the same bytes and sequence id in its replay, so its data layer kept it.
- Frame 576: the watch deleted it (its own record, `del=1`, seq 177314), which is the dismissal path of `WatchBridgedItemsController`. It is not known whether the user swiped it on the watch.
- Frames 579 and 580: a plain and a conversation-style test notification posted from adb went out (seq 18 and 19). The watch did not delete them; frames 582 to 584 are OpenBridge's deletions after they were cleared on the phone.
- Defect found: the watch spells a stored path with `%3A` for each colon (`/bridger/stream_item%3A23e5c93d%3A…`), and `BridgerPaths.pathOfUri` compared the raw text, so OpenBridge ignored the watch's deletion. Fixed in build `fa9b3a23…` (01:53, installed 01:53:52): the path is percent-decoded, with tests from the real record.

Not confirmed: that the watch displayed the notifications. The watch's wireless debugging was off and the user has not reported it.

## Proxy idle close removed, 01:53

The Pixel log of the same session shows the proxy recycle of [2026-11-29-proxy-recycle.md](2026-11-29-proxy-recycle.md): `session 1 closed` at 01:47:56, `session 2 accepted` at 01:48:01, `session 2 closed` at 01:50:05, about 124 s after each start. `Flow15RelayConfig.idleTimeoutMillis` is now null by default and `Flow15Limits.IDLE_TIMEOUT_MILLIS` is gone. A new test keeps an idle session open and ends it with the socket. Build `fa9b3a23…`: 110 tests, lint 0 errors and 8 warnings. Not yet tested with the watch.
