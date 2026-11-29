# 2026-11-27 watch connection

The Pixel's Owner profile had no Google Play Services package. User 10 still had Google Play Services and the Samsung Watch6 plugin. The Galaxy Watch6 Classic SM-R960 ran Android 16, firmware `R960XXS2CZF5`. The watch was provisioned and still bonded to the Pixel. The user said a factory reset was acceptable if needed.

The earlier "Connected" report was premature. The app counted a received `Connect` as an established session. Its frame log count also included status messages. The 2,514 saved RFCOMM attempts each contained a phone `Connect`, a watch `Connect`, and a phone `SyncStart`. The watch sent no `SyncStart` in those attempts. The app retried about every two seconds until it was stopped. Restoring the original Wear node and the sync positions from the November 21 reference did not resolve the drop.

Watch logcat confirmed `isMigrating state mismatch: local config isMigrating=true, message isMigrating=false`. The watch's WearableService listed only `migrating_server`, with zero active connections. The stock phone APK identifies `Connect` field 9 as the migration flag. The watch's `Connect` confirmed that flag on the wire.

OpenBridge now stops a migration mismatch before sending `SyncStart`. A link that drops less than 10 seconds after its handshake counts toward the retry limit. The debug APK was installed on the Pixel. At 18:27, OpenBridge displayed `Failed` and `Peer is in phone transfer mode`. The capture contained just the two `Connect` frames and the foreground service exited. All 60 transport, data layer, and app tests passed.

The next reference test is a supported transfer to the second phone with Galaxy Wearable and a Bluetooth capture. Use its result to identify the stock steps before a persistent data-layer session. The current transfer diagnosis does not establish that OpenBridge can provision a factory-reset watch. Internet sharing, notifications, media controls, and volume on the real watch remain unverified. The Pixel's OpenBridge still has the original Wear identity and one-attempt setting.

## Stock transfer to the Galaxy S21

The user transferred the watch from the Pixel to a Galaxy S21 running Android 15 with the same Google account. Galaxy Wearable and the Watch6 plugin were installed on the S21 from the signed copies on the Pixel. At 18:43 the stock Wear data layer reported an active connection. The watch logged a migration handshake, an asynchronous account match, and migration success. The watch replaced `migrating_server` with `server` and ended its Wear association with the Pixel. Galaxy Wearable finished setup without a factory reset.

The private capture is in `captures/2026-11-27_stock-transfer/`. TShark read 9,472 packets from `hci.log`. Displayed packet times are one hour ahead of the matching device log events. The S21 opened the Wear data layer over RFCOMM channel 10 in this capture. Both `Connect` messages set field 9 to true. The S21 advertised wire version 1 and Android SDK 35. The watch advertised wire version 21 and Android SDK 36. Both advertised minimum wire version 0. The successful stock transfer therefore used the same phone wire version that OpenBridge had used in the rejected direct attempt.

The watch requested the legacy Flow UUID `fafbdd20-83f0-4389-addf-917ac9dae5b2` and opened RFCOMM channel 7. The first payload was the S21's six-byte `ACTIVE_NETWORK_STATE` with Wi-Fi and unmetered values. No Flow15 handshake preceded the proxy traffic. The stock proxy reported about 25 KB uploaded and 83 KB downloaded in the first check. OpenBridge currently registers only the Flow15 UUID and waits for its handshake before sending network state. The stock transfer covers this reference device only. OpenBridge still needs a way to establish the data layer on GrapheneOS, and notifications, media controls, and volume were outside this capture.

At 18:47, the S21's temporary Bluetooth packet logging was restored to disabled. The necessary Bluetooth restart interrupted the stock link. The watch's Bluetooth proxy reconnected, but the Wear data layer remained disconnected after a retry from Galaxy Wearable. Watch wireless ADB disappeared when stock setup finished, so there is no watch-side log for this reconnect yet. The watch remains paired to the S21.

At 18:56, the user reported that the watch said it was connected while Galaxy Wearable still had no live session. The S21 showed an open, encrypted RFCOMM data-layer socket. Phone logcat showed a reconnect ending with `no connect received before IOException`. Android recorded two Play Services background ANRs during the reconnect period, at 18:48 and 18:55. Their cause remains undetermined. The Pixel's Bluetooth was off. The next check needs wireless ADB on the watch to inspect its side of the handshake.

At 19:01, the user restarted the watch and recovered the stock connection. The S21 showed one active Wear session with the watch and one proxy node. The proxy reported traffic in both directions in the preceding minute. Bluetooth packet logging was disabled.

## Pixel transfer retry

At 23:16, the stock RFCOMM capture showed four data-layer control messages between the two migrating `Connect` frames and the first `SyncStart`. The phone requested the watch account list, checked it, then sent an empty removal list. The watch confirmed the request, then sent `SyncStart`. The empty list preserves the accounts on the watch. The Samsung BLE popup precedes transfer mode. A watch advertising legacy `purpose=5` is already past that step.

OpenBridge now asks for the watch's account email addresses when connecting in transfer mode. It checks them locally and only sends the empty removal list if all watch account names match. It waits for the watch's `SyncStart` before reporting Connected and switches later retries in that run to normal mode. It skips frame capture on the transfer connection because the account response contains personal data. The owner supplied the account address for future attempts. It is in the private local note at `~/.config/openbridge/local-notes.md`.

At 23:20, the debug APK built and installed on the Pixel Owner profile, which had no Google Play Services package. The 34 transport, 27 Bluetooth, 24 data-layer, and 4 app tests passed. The transfer tests cover a mismatch, account preservation, the wait for data sync, and a reconnect without the migration flag.

At 23:24, the Pixel observed `purpose=5` and opened secure RFCOMM with its existing bond. The watch closed the socket about 110 ms later during the handshake. At 23:26, the Pixel forgot that bond. A fresh pairing started against the same Bluetooth address and timed out at numeric confirmation. The watch's response to the account check is still unverified.

At 23:27, Android Settings bonded to the alternate LE address. Android derived the Classic key and mapped the LE address to the watch's identity address. The watch stayed on "Ready to transfer". At 23:28, secure RFCOMM opened and the watch closed it again during the handshake.

At 23:34, OpenBridge's new Pair watch button used Android 17's public `createBond(TRANSPORT_BREDR)` on the advertised Classic identity. The app now compiles against API 37 and still targets API 36. The Pixel confirmed the requested BR/EDR transport in logcat and displayed the numeric comparison dialog.

## 2026-11-28 follow-up

The stock Galaxy S21 currently has the Google account `zguerret@proton.me`, and Android reports an active RFCOMM data-layer connection to the bonded Galaxy Watch6 Classic on `5e8945b0-9525-11e3-a5e2-0800200c9a66`. This confirms that the stock phone path is provisioned with the matching account. The GrapheneOS Pixel is not currently connected to ADB, so OpenBridge has not yet rerun the transfer handshake.

An earlier log slice at 01:51 was interpreted as a transfer test, but the user has since confirmed that no transfer test was performed. Treat that log slice as pre-existing activity, not as a verified hardware result. The account check therefore remains untested.

OpenBridge was rebuilt and installed at 02:00. The build passed `./gradlew test assembleDebug`. The app now ignores duplicate GATT transfer requests, ignores duplicate MTU/service callbacks, retains the last valid Samsung advertisement when a scan result omits manufacturer data, and labels the two transfer actions separately as `Pair watch` and `Ask for transfer`. The watch must advertise a transfer-capable mode before the BLE request is enabled. The UI now keeps `Pair watch` once that mode has been observed during the current scan session, so transient advertisements cannot downgrade the action.

## 2026-11-28 diagnostic reset

The user requested a full protocol plan before another transfer attempt. The dated plan is
`docs/samsung/diagnostic-plan-2026-11-28.md`. It separates BLE discovery, the non-Samsung GATT popup, watch-side phone transfer, BR/EDR bonding, SDP, RFCOMM, the data-layer handshake, and feature traffic.

The Pixel package preferences still select the saved watch target `AC:80:FB:B4:52:19` and REAL transport. The current Bluetooth manager state is OFF. Its event history shows `BluetoothAutoOff` disabling Bluetooth at 02:09 after it was enabled at 02:07. No Pair watch or GATT transfer action appears in the current log slice. OpenBridge did start direct Connect actions around 02:07 and 02:08; RFCOMM opened on `5e8945b0-9525-11e3-a5e2-0800200c9a66` and the watch closed the socket shortly afterward. This was a direct data-layer attempt, not a verified transfer or account test.

After Bluetooth auto-off was disabled, the Pixel was enabled again and OpenBridge's discovery scan found the watch at RSSI -60 dBm. The selected device was bonded and advertised `LEGACY_WATCH`, device ID `431E`, purpose 3, OS 36. OpenBridge displayed `Ask for transfer`. This is the expected normal transfer-capable state, not phone-switching mode 5. No transfer action was pressed.

The user then pressed `Ask for transfer` once. At 02:22:30 the Pixel connected to the watch's transfer GATT service, negotiated MTU 512, discovered the expected service and characteristic, and enabled notifications. The watch displayed the GATT popup. OpenBridge did not log a parsed response and timed out at 02:23:30 while waiting after the popup write. The GATT transport path is therefore reachable; the remaining question is whether the watch was waiting for a user choice or sent a response type/fragment that the client did not record.

At 02:26 the Pixel removed the old `52:19` bond. Android still reported two Galaxy Watch6 Classic bond records with different addresses ending in `D0:8F` and `66:B9`, while the live legacy BLE advertisement reported `45:2A:B1:57:66:B9` and OpenBridge persisted target `55:9E:5D:60:D0:8F`. The app indexes scan results by their reported address and adds bonded devices separately, so these alternate LE/BR or stale bond records can appear as duplicate watches. This is address-list state, not evidence of two physical watches.

OpenBridge now deduplicates the visible device list by the watch name or model identity, while keeping the live watch advertisement as the selectable row. `./gradlew test assembleDebug` passed and the rebuilt APK was installed on the Pixel. The change does not alter bonding or transport behavior.
