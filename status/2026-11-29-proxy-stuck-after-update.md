# 2026-11-29 watch internet proxy not restarted after an app update, 19:21 to 23:00

Conditions. The user reported at about 22:50 that internet sharing no longer works. Installed build `44469767…` (19:21:28), OpenBridge in REAL mode, the proxy switch on, the data-layer session up since 19:21:32. Sources are `dumpsys bluetooth_manager` on the Pixel, the OpenBridge settings read with `run-as`, and the watch log recorder of the night before (`captures/2026-11-28_companion-identity/watch-logcat-run3.log`). The watch was not attached over ADB (wireless debugging is off, its mDNS name is absent from the LAN), so there is no watch log of the evening.

## What the Pixel shows

The proxy listener is up: the Bluetooth socket events list `Flow15` on channel 29 and `Flow` on channel 30, both `STATE_LISTENING` since 19:21:30. The data-layer link (UUID `5e8945b0…`, channel 11) opened at 19:21:32 and stayed up. No proxy socket was connected after that, for three and a half hours, while the Bluetooth link carried traffic (power mode changes until 22:53).

| Time | Event on the Pixel |
| --- | --- |
| 19:12:50.851 | Data-layer link opened |
| 19:12:54.455 | The watch connected the `Flow` proxy socket |
| 19:21:28.481 | App update: the process died, the proxy socket and the data link closed |
| 19:21:29.475 | The watch ended the Bluetooth link (`REMOTE_USER_TERMINATED_CONNECTION`) |
| 19:21:30.5 | The new process listens on `Flow15` and `Flow` |
| 19:21:31.794 | Bluetooth link back, data-layer link opened at 19:21:32.053 |
| after | No `Flow` connection, no service lookup from the watch |

The session of 19:12:54 lasted eight and a half minutes, so the removal of the 120 s idle close holds. The same absence follows the 19:08:52 reconnect: no proxy socket between 19:08:52 and 19:12:48.

## What the watch does, from its log of the night before

The proxy is run by the watch's system (`WearBluetooth`, `CompanionProxyShard` in system_server), not by an app.

1. When the companion's Bluetooth link comes up, the shard starts the proxy (`setCompanionAclStatus true`, then `start up new sysproxy connection` 3 ms later, 00:54:27.255 and 00:54:27.258). It connects within 3 s.
2. When the data-layer socket closes, the shard stops (`datatransport: onDisconnect complete`, then `Stopped companion proxy shard`, 00:53:01.376), and the watch ends the Bluetooth link half a second later (00:53:01.898).
3. If a proxy session is open at that moment, the stop waits for it (`waiting for sysproxy to disconnect...will retry`, `Reset companion proxy network connection isStarted:true`, 00:36:16.881). A start that arrives meanwhile is taken as done: `start sysproxy already running set connected` (00:36:18.882).

Rule 3 is the failure. The app update kills the process with its proxy session open and brings it back within two seconds, so the watch's shard is still stopping when the link returns. It takes the "already running, set connected" path, and no socket follows. Nothing reaches the phone afterwards, so the watch is not retrying: it believes its proxy is up.

At 00:36 that night the same sequence ran, and the proxy came back only at 00:54:27, after a data-layer disconnect with no proxy session (00:53:01) and the link that followed.

Inference, not observed: the "no internet with Wi-Fi off" result of 2026-11-28 had reinstalls before it too, and this state may be part of it. No watch log exists for that evening either.

## Cure

A data-layer disconnect while no proxy session exists. The shard stops at once, the watch drops the link, and the next link starts the proxy. Two taps in OpenBridge (Disconnect, Connect) do it by hand.

## Fix in OpenBridge

`ProxyWatchdog` (`app/.../engine/ProxyWatchdog.kt`) bounces the link by itself. The companion service feeds it the session state and the proxy status. When the data-layer session and the proxy listener have both been up for 20 s without a proxy session since the session came up, it ends the session (`SessionFollowUp.bounceLink`), the service connects again 2.5 s later (`SessionAction.RECONNECT`), and the watch starts its proxy on the new link. At most two bounces per run of the service; then one error line asks for a toggle of the watch's Bluetooth or a restart of the watch.

A proxy session of an earlier session does not count for the next one, so a watch that attaches late on one link is bounced on the next if it attaches nothing there.

Not changed: the update itself still kills the process with the session open. Android gives an app no step before that. The watchdog repairs it within about 25 s.

## Tests

`ProxyWatchdogTest` (6 tests: the deadline, the grace period from the later of session and listener, nothing while the session is down, a session counted per link, two bounces then give up) and `SessionFollowUpTest.aBounceEndsTheSessionAndAsksForAReconnectOnceIdle`.

## Run on the devices, 23:03 to 23:10

| Time | Event |
| --- | --- |
| 23:03:03 | Build `89148327…` (`e34f239`) installed over `44469767…`. No proxy session was open, so the watch stopped its proxy cleanly. |
| 23:03:07.756 | The watch connected `Flow`, 0.5 s after the data link. Counter 811,808 then 844,980 bytes. |
| 23:04:55 | The same build installed again with a proxy session open. The watch recovered by itself: `Flow` at 23:05:04.470, 4.5 s after the data link. The stuck state did not reproduce on demand, so its cause is the reading of the watch log above, not an observation of this evening. |
| 23:06:50 | A throwaway build (bounce after 1 s, whatever the watch does) to exercise the bounce. Two bounces: data link closed at 23:06:55.963 and 23:07:00.276, the watch ended its Bluetooth link 0.1 s after each, the service reconnected at 23:06:59.141 and 23:07:03.216, the watch attached `Flow` at 23:06:59.321 and 23:07:06.046. The throwaway edits were dropped (`git checkout`). |
| 23:09:04 | Build `a7923123…` of the same source as `e34f239` installed, hash read on the phone. `Flow` at 23:09:11.659. Counter 981,753 bytes. |

Not seen: the watchdog firing on a stuck watch, and the proxy with the watch's Wi-Fi off (the watch was not attached, so its Wi-Fi state is unknown; the user's report came with it presumably off).
