# The watch away and back

2026-12-23. How OpenBridge learns that the watch is there again, since 0.5.2. Code: `crates/app/src/presence.rs`, `engine.rs` (`reconcile_presence`), `platform/Presence.kt`.

## 1. What the watch does

`WearBluetoothAdvertiser` in the system of the watch follows the state of the data layer. Seen on the Galaxy Watch6 Classic:

| Seen | Source |
| --- | --- |
| "DataLayer state : 0", and the advertising set starts within 50 ms. "DataLayer state : 2", and it stops | `captures/2026-11-28_companion-identity/watch-logcat-run3.log`, 00:36:13 to 00:54:27 |
| A connectable legacy advert each 275 ms (440 x 0.625 ms), 1 dBm, no end | `captures/2026-11-28_watch-stuck/watch-bluetooth.txt`, "GATT Advertiser Map" |
| Manufacturer data `01 00 02 00 01 03 ff 00 00 43 1e 00 24 03 19 c0 00` of company 0x0075: version 1, service 2, plugin 1, purpose 3, id 431E, OS 36. The scan response is the whole name, "Galaxy Watch6 Classic (4N1Y)" | `captures/2026-11-27_stock-transfer/hci.log`, 16 addresses |

So an advert means that the watch is on, near and without a phone. The watch does not page the phone by itself as far as the captures show. The address of the advert changes. The Pixel has the LE key of the pairing (`le_linkkey_known:T`), with which Android gives the address of the pairing instead. The name is the second way to know the watch.

## 2. What the phone does

An attempt to connect to a watch that is not there pages it for 5.1 seconds. Listening is a scan in Android's low power mode, with a filter that the Bluetooth chip applies.

1. After a lost link come attempts with pauses of 1, 2, 4 and 8 seconds. From the pause of 8 seconds on, the phone listens too.
2. An advert of the chosen watch ends the pause. A wake lock of at most 15 seconds keeps the phone awake for the connection.
3. Once the advert of this watch was heard one time (setting `watch_advertises`), the attempts rest for an hour from the pause of a minute on. Before that, and when Android refuses the scan, they go on with pauses up to 15 minutes, as in 0.4.6.
4. A watch that is heard and refuses gets one series of attempts, then one attempt after 60 seconds, 2 minutes, and so on up to 15 minutes. An inexact alarm wakes the phone for it.
5. An advert without a name and with an unknown address gets one attempt, and only while rule 3 has not found the watch yet.

## 3. An empty battery

When the last level was 3% or less, or the watch's own forecast is over by a quarter, and it was not charging, the battery is taken for empty. The page and the notification say "Battery probably empty". The attempts rest after the second failure, and only the listening goes on. The first advert ends that.

## 4. Checked

With two emulators, whose shim advertises these bytes: the phone asleep, heard after 33 ms and connected 1.6 s later. Not run with the real watch. For its first run, look in the log for "The watch is back" with its signal strength, and for `listenForWatch`. If the watch comes back without that line, neither the address nor the name matched.
