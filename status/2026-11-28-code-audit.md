# 2026-11-28 application audit

The application audit covered discovery identity handling, permission callbacks, target and transport state, GATT sequencing and teardown, foreground-service actions, frame-dump lifecycle, proxy ownership, data-layer session cancellation, persistence, and the bridge entry points.

The confirmed defects fixed in this pass were:

- BLE scan results could retain stale rows across scans and could persist the live LE address as the RFCOMM target.
- The visible device list used model or display names as identity keys, which could hide separate watches.
- A scan started before runtime permission approval did not resume after the approval callback.
- The transfer action stayed enabled after the live transfer advertisement disappeared.
- GATT calls had no runtime permission handling and an externally closed client could still accept callbacks.
- Connect, target selection, and transport-mode changes could race a transfer or active session.
- A timed-out `SessionManager.disconnect()` could release its session slot while the worker still ran.
- CSV frame dumps stayed registered and open after the service stopped.

Added unit coverage checks the scanner's RFCOMM address precedence, stable bond identity, transfer-action clearing, and session-slot retention during delayed teardown.

Validation on 2026-11-28:

- `./gradlew lint test assembleDebug`
- `./gradlew :core:transport:test :core:datalayer:test :core:bridges:test :core:proxy:test :app:test`

Both commands passed. Lint reports eight existing dependency and tool-version warnings and no errors.

The validated debug APK was installed successfully on the connected Pixel with `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

The remaining hardware issue is unchanged. The watch displayed the Samsung transfer popup after the GATT request, but OpenBridge still has no parsed response before the 60-second timeout. Real-watch notification, media, and volume payload codecs remain unimplemented until a clean stock feature capture identifies them.

## Afternoon follow-up

OpenBridge now sends the Samsung popup request after the notification descriptor write succeeds. The GATT callbacks, timeout, and teardown run on the service's main looper. The app checks the reply message ID and result before reporting success. The frame log records the GATT stages, notification sizes, and frame types without storing the raw reply.

The scanner now matches advertisements to bonds by Bluetooth address. Separate watches can share a name. A later advertisement that supplies the Classic address merges the corresponding scan and bond rows. The service rejects a transfer request while its RFCOMM session is active.

`./gradlew --offline lint test assembleDebug` and `./gradlew --offline -p core/transport test` passed. The reports contain 109 passing tests. App lint reports eight existing warnings and zero errors.

The debug APK installed successfully over USB on the Pixel 10a Owner profile at about 15:16. Google Play Services was absent from that profile before installation. The Pixel disconnected from ADB before the follow-up check. The next hardware check is one Scan and Ask for transfer attempt, with the watch screen and OpenBridge frame log recorded together.

At 18:49, USB ADB was available again. The installed APK's SHA-256 matched the tested build. The Pixel log showed no new OpenBridge transfer attempt through 18:51.

## Evening hardware test

The user reported that the watch stayed on "Check on phone to finish setup" and needed a restart after each failed attempt. At 18:59 and 19:00 the Pixel connected to the transfer characteristic, enabled notifications, and locally closed each GATT connection in under two seconds. The available system logs do not show how the app interpreted either reply. Later Connect actions opened Wear RFCOMM. The last three saved frame dumps each contain one outbound Connect and no inbound frame. The app retried after receiving no reply. The OpenBridge connection service was stopped on the Pixel at 19:03.

The watch also opened the legacy Flow proxy repeatedly. The relay applied TCP's SO_TIMEOUT to the RFCOMM socket. The adapter throws on that option, so the relay closed before sending network state. The relay now tracks read deadlines and closes idle sockets directly. OpenBridge also ends the initial real-watch attempt if the handshake fails, while retaining reconnect after a successful handshake. The debug build sends GATT stages and the parsed result and category to Android logcat without logging the raw response.

`./gradlew --offline lint test assembleDebug` passed. The reports contain 110 passing tests, including initial handshake timeout and a legacy Flow exchange through the RFCOMM adapter. The new APK installed on the Pixel Owner profile and its SHA-256 matched the local build. No new transfer was started.

The private capture directory is `captures/2026-11-28_watch-stuck/`. It contains continuous Pixel logcat starting from the retained 18:48 buffer, three RFCOMM dumps, the OpenBridge screen, and Bluetooth and service state. Watch recording awaits wireless ADB. No watch-side cause for the stuck screen has been established.

At 19:11, the watch connected over wireless ADB. Both logcat recorders were active by 19:12. The watch log starts at its 19:08 reboot. Its prior-boot log is unavailable. Samsung's setup wizard marked phone switching cancelled at 19:10:33, and Wear OS advertising reported phone-switching status 0 at 19:10:50. The watch and its user report provisioned. Its WearableService has one enabled normal server configuration for the Pixel's Bluetooth address, no migrating configuration, and zero active connections. The recorded screen was asleep. The next useful test is one normal Connect with both logcat recorders active.

## Live connection at 19:13

The watch acknowledged the GATT popup request in a type 12 reply with result true and category 2. The user entered Transfer watch on the watch, which reported phone-switching status 5. OpenBridge then connected over RFCOMM to the watch's existing normal server configuration. Both peers exchanged Connect with migration disabled, both sent SyncStart, and the watch began sending data items. The Pixel Owner profile had no Google Play Services package.

The watch initially stayed on "Ready to transfer" while the data layer connected. The user exited the screen manually at 19:14:21. The advertising service reported phone-switching status 0 with the data layer still connected, and the ADB screenshot showed the watch face. At 19:15:36, WearableService still reported one active connection.

The watch opened the legacy Flow proxy. Watch logs show TCP and UDP responses through it. Android reported COMPANION_PROXY connected and validated. The capture directory now includes the successful RFCOMM dump, watch face, WearableService state, and validated network state. Notifications, media controls, and volume remain unverified.

At 19:16:28 the watch's Wi-Fi setting changed to off. Android disabled wireless debugging and the watch recorder stopped. The saved watch log covers the connection and proxy validation while Wi-Fi was enabled. The user reported that internet sharing did not work in actual use with Wi-Fi off. The Pixel recorder remained active and the Pixel still reported an encrypted Classic Bluetooth link to the watch. The latest OpenBridge screenshot shows one proxy session and a cumulative 42,693 bytes, with no proof of fresh traffic after Wi-Fi turned off. The real-watch notification and media bridges are disabled in this build.

The [project handoff](../HANDOFF.md) indexes the saved evidence, code, build, and unresolved work.

## 2026-11-28 offline trace of Samsung companion activation

- Reassembled the S21 stock capture's Wear OS RFCOMM channel 10 in both directions. Both `Connect` messages enabled migration. The account-control exchange occupies packets 1716 to 1747. At packet 1773 the S21 sent a Wear OS RPC to `/wcs_extension/internal/connection` with package `com.samsung.wearable.watch6plugin`, the plugin APK's signing certificate digest, and payload `{"msgId":"set_device_activation","msgType":1,"data":{"enable":true}}`. The packet precedes both `SyncStart` messages, at packets 1800 and 1801. The capture contains one activation request and no activation response on that channel. The watch logged `onMigrationSucceeded` at 18:43:02.068, failed to deliver the activation message to an app at 18:43:02.076, and reported `Connected` at 18:43:02.701. This stock run completed migration despite the recorded delivery failure. [Stock Bluetooth capture](../captures/2026-11-27_stock-transfer/hci.log) · [Watch logs](../captures/2026-11-27_stock-transfer/watch-wear.log#L135)
- The phone plugin sends activation on Bluetooth node discovery and again when its setup wizard finishes. It tracks a response before manual disconnect, when `enable` is `false`. The `true` branch does not wait for a response. [ConnectionMessenger](../analysis/s3.2/plugin/jadx5/sources/com/samsung/android/companionservice/connection/bluetooth/datalayer/ConnectionMessenger.java#L243) · [ConnectionHandler](../analysis/s3.2/plugin/jadx5/sources/com/samsung/android/companionservice/connection/bluetooth/ConnectionHandler.java#L388)
- The saved OpenBridge session used the normal `server` configuration, with migration off on both peers. The watch sent the same 204-byte `/wearservices/feature/spec` payload as in the stock trace. The phone plugin reads this message and stores feature versions by node. OpenBridge sent `Connect`, `SyncStart`, and a heartbeat. Its app listener handles only the loopback media command. The watch's Samsung companion service logged `no connected node id` after the transfer screen was dismissed, while the WearableService dump showed an active OpenBridge connection and some watch-face messages still routed to the S21's old node. [OpenBridge frame dump](../captures/2026-11-28_watch-stuck/20261128-181345_rfcomm_s01.frames.csv) · [Watch logs](../captures/2026-11-28_watch-stuck/watch-logcat.log#L62617) · [WearableService dump](../captures/2026-11-28_watch-stuck/watch-wearable-service-connected.txt#L337) · [App listener](../app/src/main/kotlin/org/openbridge/app/bridge/BridgeController.kt#L101)
- After stock `SyncStart`, the S21 published `/trusted_packages`, `/peers`, and plugin capability records including `wcs_extension/wcs_extension_for_wearable`. It also sent a per-watch `/setup/sync_marker/` and later deleted it. The S21 sent `protogensettings/network_state/proxy_dns_servers` twice. The bundled SDK reads the phone's active network DNS servers and publishes that setting when the list changes. OpenBridge sent none of those data items in the saved run. Both questions were answered in the next section: the capability record selects the node, and the DNS setting does not explain the Wi-Fi-off failure. [SDK network state](../analysis/s3.2/plugin/jadx3/sources/com/google/android/gms/internal/wear_companion/C1116jp.java#L147) · [SDK DNS writer](../analysis/s3.2/plugin/jadx3/sources/com/google/android/gms/internal/wear_companion/zzeoc.java#L31)
- The next comparison is a normal Connect with the companion identity advertised (next section). The control is the watch's Samsung service selecting the live OpenBridge node while the existing pairing stays in place. A transfer requires separate confirmation that the watch completes migration and exits setup on its own. This pass used saved captures and local code.

## 2026-11-28 companion identity advertisement

This pass ran offline from 20:30. No device was attached over ADB.

- The watch's `com.samsung.android.wcs.extension` picks its phone by the capability `wcs_extension/wcs_extension_for_wearable`. Its log shows the lookup at 19:10:52 with `#nodes[0]` and 18 `Fail to send msg (no connected node id)` lines until 19:14:32, one of them a second after OpenBridge's handshake. [Watch log](../captures/2026-11-28_watch-stuck/watch-logcat.log#L35807)
- A stock phone publishes that capability as one `SetDataItem` right after its `SyncStart`, owned on the wire by Google Play services and filed under the plugin's package and certificate. The watch extension reads a record owned by another package because both apps declare each other as trusted peers. The watch dump and the dump of the Pixel 10a with stock GMS (`captures/2026-11-21_google-user-reference/`) show the two declarations. The wire format, the evidence with line numbers, the rest of the stock exchange and the open points are in [companion-identity.md](../docs/samsung/companion-identity.md).
- The DNS setting is not the cause of the Wi-Fi-off failure. The watch's proxy network had DNS servers `8.8.8.8` and `192.168.1.39` on 2026-11-28 without that record. The failure still needs the before and after proxy byte counts of the handoff's resume step 2.
- New code in `core/datalayer`: package `org.openbridge.datalayer.companion` with `CompanionAdvertiser`, `CompanionProfile`, `AppIdentity`, and `SeqIdStore` in the session package. `BridgeController` wires them. The setting "Advertise the Galaxy Watch6 plugin identity" (default on) turns the records off for a comparison session. [Advertiser](../core/datalayer/src/main/kotlin/org/openbridge/datalayer/companion/CompanionAdvertiser.kt) · [Profile](../core/datalayer/src/main/kotlin/org/openbridge/datalayer/companion/CompanionProfile.kt)
- OpenBridge sends two records per connection: the capability record and `/trusted_packages`. Both take rising `seqId` values from `SeqIdStore` (prefs file `openbridge_seq`), because a peer keeps the record with the highest `seqId` per path.
- New tool `tools/datalayer_trace.py` decodes an HCI snoop log or a frames CSV into one line per message. 14 self-tests in `tools/test_datalayer_trace.py`. The S21 wrote local time into its snoop log, so that capture reads one hour ahead of its logcat. Pass `--time-offset -1`.
- `./gradlew --offline lint test assembleDebug` passed with 91 tests in the root build (76 before) and lint at 0 errors and the same 8 warnings. `./gradlew --offline -p core/transport test --rerun` passed 34 tests. Two unit tests encode the records with the S21's values and compare the bytes with packets 1803 and 1809.
- The built APK is not installed. Its SHA-256 is `0046de0565b78b2b7a02d969a32a3565505fa5be27f22a0a223567a4110bcc39`.

## 2026-11-28 night hardware run

The user attached the Pixel at 23:17. The watch was not attached, so the run has Pixel evidence only. Capture and timeline: `captures/2026-11-28_companion-identity/notes.md`.

- The 19:13 session had stayed connected for four hours with watch Wi-Fi off. Its proxy counter read 719080 bytes against 42693 at 19:17. The user does not know whether watch Wi-Fi stayed off, so the counter is inconclusive for the Wi-Fi-off failure.
- Build `0046de05…` is installed on the Pixel Owner profile. The old session was ended with the Disconnect button first.
- The user sent the GATT popup at 23:21:31 (reply `result=true category=2`) and pressed Connect at 23:22:46. That was a normal session: no scan showed a transfer advertisement and the `isMigrating` override was off.
- OpenBridge sent the capability record and `trusted_packages` with the S21's bytes. The watch extension answered within a frame: `/wcs_extension/quickaction/info`, 1846 bytes, addressed to OpenBridge. In four hours without the records it had sent nothing of the kind. The proof, the watch line `#nodes[1]`, needs a watch log.
- The watch dropped the first data-layer connection 0.4 s after it opened, together with hands-free, then accepted the reconnect and reconnected hands-free itself. The same drop happened on every attempt this afternoon. The cause needs the watch log.
- The watch stays on "Check your phone to complete setup". That screen is the phone-switching step of the watch's setup wizard (`com.google.android.wearable.setupwizard`, Samsung `SUW_` code, `SecPhoneSwitchActivity`). It does not follow a normal connection. In the stock flow it follows the plugin's phone-switching procedure after the popup: the re-pair and the migrating data-layer session with account matching and the OOBE steps (docs/samsung/transfer-channel.md §5, phases F and G). OpenBridge sends the popup only.
- The wizard's headset check dismissed its own phone at 19:13:44: the connecting device's address ended in `1A:64` (the Pixel's Bluetooth LE identity) and its stored companion address ended in `BC:41` (the Pixel's classic address). Three events, three times `ignore another device`. The S21 has one address for both transports. Whether this check blocks the wizard tonight is not known.
- The stock Samsung GATT handshake is encrypted on the wire (type 0 public keys, type 1 ciphertext), so the 11-27 capture cannot show its plaintext. The non-Samsung message set comes from the plugin code.
- At 19:14:21 the user left that screen by hand and the wizard logged "User setup complete" and exited.

## 2026-11-28 phone-switching analysis and build, 23:40 to 23:58

What ends the wizard, from the watch's own log of the stock transfer on 11-27 (`watch-wear.log`, 18:43:01 to 18:43:04):

- The stock phone's connection was handled by a configuration named `migrating_server` (`Migrating=true`, "Handling phone switching connection", "Migrating from previous phone: 2a83c3b1").
- The watch ran the account matching ("Starting asynchronous account matching" to "Accounts Matched", 0.23 s), logged `onMigrationSucceeded` at the sync, then `terminateAssociation(oldNode=..., reason=Migration Complete)`.
- The watch removed its `phone_switching` capability at packet 2127, 1.85 s after the sync. No plugin message is needed for that.
- The stock exchange on the wire: S21 `GET_ACCOUNTS` (packet 1716), watch `ACCOUNTS_RESPONSE` with one account (1743), S21 `REMOVE_ACCOUNTS` with an empty list (1745), watch `REMOVE_ACCOUNTS_CONFIRM` (1746). OpenBridge implements the same four messages.
- In the same log the watch delivers capability notifications with the phone node in the list (`/c_runestone/capability`, `w_cmc_phone`, ... with `NodeInfo{Galaxy S21 5G, id=b289a3f5}`), which confirms the capability path of [companion-identity.md](../docs/samsung/companion-identity.md).

When the watch is in that state it answers `migrating=True`. It did so on 11-27 18:27 and on 11-28 03:17. It answered `migrating=False` on 11-28 at 19:13:45 and at 23:22:48, from its normal `server` configuration for the Pixel's address (dump of 19:12: one config, `migratingConfig: null`).

What switches the watch's configuration, from its log of 11-28 after the 19:08 reboot: the system app `com.google.wear.services` (`WearServices`) has a `ConnectionSetup` module that calls GMS `putConfig` with `isMigrating`. At boot: `phoneSwitchStatus=0`, `putConfig: isIosPaired=false, isMigrating=false`. It observes the Samsung setting `phone_switching_status`. Before the reboot that status was 11 ("migration in progress", cancelled to 10 at 19:10:33 after the reboot). The wizard's phone-switch step sets it to 5.

Two ways into the wizard step, both in that log:

- From watch Settings ("Transfer watch to new phone?"): `launchPhoneSwitchingActivity() : verified(false), btAddress(null), path(0)`. The wizard then used its stored companion address (classic address of the Pixel) and dismissed the Pixel's own Bluetooth events three times (`ignore another device`) because the events carried the Pixel's LE identity address. Status stayed 5.
- From the phone's popup: the afternoon state was status 11 with `migrating_server` ("Check on phone to finish setup").

The Samsung GATT handshake of the stock S21 is encrypted on the wire (type 0 public keys, type 1 ciphertext), so the 11-27 capture cannot show its plaintext.

Changes in the build of 23:56 (SHA-256 `3882992725e36353655b59162818937c8d6315a860a5b3330144a5a676e8a122`, installed on the Pixel Owner profile at 23:57):

- A "Phone switching" button next to Connect starts the phone-switching session directly, without depending on a scan catching the watch's transfer advert. The account dialog is prefilled with the last accounts used.
- `SessionManager` repeats a phone-switching attempt once when the watch closes the link after its own `Connect` and before the sync. A refusal from the watch (accounts that do not match, a cancellation, an error) is not repeated. Those refusals now throw `TransferRefusedException` in core/transport.
- `core/transport/.gradle` was removed. Its execution history came from the scratch workspace and broke `:app:mergeLibDexDebug` with "located outside the root directory" as soon as core/transport was recompiled.

Verification: `./gradlew --offline lint test assembleDebug` passed with 94 tests (3 new for the repeat rule), lint 0 errors and the same 8 warnings. `./gradlew --offline -p core/transport test --rerun` passed 34 tests. The repeat rule and the button are not tried on the watch.

## 2026-11-29 transfer completed, 00:16 to 00:40

Result: the watch left "Check your phone to complete setup" at 00:35:09, its setup wizard finished (`persist.sys.setupwizard` is `FINISH`, watch face on top), and the watch's extension treats OpenBridge as its phone. Watch logcat for the run: `captures/2026-11-28_companion-identity/watch-logcat-run3.log` (recorder started at 00:38, buffer reaches back to 00:04).

Proof from the watch's log:

```
00:36:17.337 WCSExt[1.0]: [WearableDataSender] Listener ConnectedNode with Capability is name[wcs_extension/wcs_extension_for_wearable] #nodes[1]
00:36:17.337 WCSExt[1.0]: [WearableDataSender] Listener capability node is [23e5c93d] [OpenBridge] [true]
```

No `Fail to send msg (no connected node id)` after that. The watch sent `/wcs_extension/sysui/watchface`, `/w_module_sec_watch_setting/general/input/suggested_replies` and `/wcs_extension/sysui/notification/bridge` to OpenBridge.

The procedure that worked:

1. 00:16:38. Forget the watch bond on the Pixel (Settings > Connected devices > See all > watch > Forget).
2. On the watch, Settings > General > Transfer watch, confirm.
3. 00:32:52. Pair from the Pixel's Settings > Connected devices > Pair new device. The watch was listed there (classic inquiry, limited discoverable class `0x280704`). Passkey confirmation on both. Bonded at 00:33:03 over BR/EDR, then CTKD for LE.
4. The wizard reacted at once: `SUW_DefaultPairingHandler: registering new companion device with address: <Pixel classic address>`, `onPairingComplete. success:true`, then `WearServices: [ConnectionSetup]phoneSwitchStatus= 6`, `putConfig: isIosPaired=false, isMigrating=true`, `Successfully put GMS config`, and `SecPhoneSwitchMigrationActivity` started. GMS: `maybeStartConnection: ConnectionConfiguration[ Name=migrating_server, ...]`.
5. 00:36:07. OpenBridge "Phone switching" with the account. The watch handled it as `migrating_server`: "Handling phone switching connection", "Migrating from previous phone: 23e5c93d", "Accounts Matched" (0.17 s), `onMigrationSucceeded`, `terminateAssociation(oldNode=23e5c93d, purgeNode=false, reason=Migration Complete)`, "A->A no-reset transfer". It then removed the migrating configuration and dropped the link; OpenBridge reconnected normally.

Why earlier attempts stayed stuck:

- The wizard's transfer step (`SecPhoneSwitchActivity`) only moves on after a pairing it has seen. A phone that is already bonded gets `ignore another device` (11-28 19:13) or nothing. With a fresh BR/EDR pairing the watch reports the phone under its classic address, which then matches `companionAddress`.
- The migration screen has a two-minute limit: `SecPhoneSwitchMigrationActivity: Timeout reached, show cancel button` at 00:35:02, two minutes after it opened. The user pressed cancel at 00:35:06; the wizard then ran its success and exit screens. The phone-switching session at 00:36 completed the migration at the service level after that.
- A normal Connect never moves the wizard. The sessions at 23:22:48 and 00:06:40 were normal. `migrating_server` exists only from the pairing until the migration ends.

Facts about the watch's side:

- `settings get global phone_switching_status`: 11 at 00:40 (migration in progress, left over). On the last reboot the wizard's pre-check turned 11 into 10 and exited by itself.
- During the transfer step the Pixel's scanner received no LE advert from the watch in three scans (about 4 minutes), so OpenBridge's "Pair watch" was not offered. Earlier at 00:06 it had been ("Pair watch" label).
- The wizard and its strings are now available for reading: apps pulled from the watch to `analysis/watch/apk/` (SetupWizard, WearServices, ClockworkWcsExt, SecClockworkSysUi, GmsCore-base) and decompiled with jadx under `analysis/watch/jadx/`.

App defects found during the run:

- A watch selected from a BLE advert row while unbonded is saved with its rotating LE address as the target (`70:9D:5E:35:54:8C`). The data-layer connect then fails. The user hit this at 00:09 to 00:35. Select the bonded row after pairing.
- The bonded list is not refreshed after a new pairing until the app restarts.
- The phone-switching exchange is not recorded in the frame dump by design (account names), so the account matching can be read only from the watch's log.
- The status row wraps "Disconnect" since the third button was added.
