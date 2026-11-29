# 2026-11-29 watch internet proxy, observed 00:54 to 00:59

Conditions. Installed build `38829927…`, OpenBridge in REAL mode with the proxy setting on, watch Wi-Fi on and joined to the LAN access point, so the watch's default network was Wi-Fi (network 103) during the observation. Sources are the watch log recorder (`captures/2026-11-28_companion-identity/watch-logcat-run3.log`), `adb logcat -d -s Flow15Proxy:V` on the Pixel, and `dumpsys connectivity` on the watch. No setting was changed and no request was sent from either device.

## What is implemented

The proxy is OpenBridge's rebuild of the stock Wear OS internet path. It is not a Wi-Fi hotspot and not Bluetooth PAN. The watch's `sysproxy` dials the phone over RFCOMM on the legacy Flow UUID `fafbdd20-83f0-4389-addf-917ac9dae5b2` and hands it its TCP streams and UDP datagrams. The phone opens the real sockets on its own default network and relays. The code is `core/proxy` (`Flow15Protocol.kt`, `Flow15Relay.kt`, `Flow15AndroidServer.kt`, 905 lines) and `app/src/main/kotlin/org/openbridge/app/service/ProxyHost.kt`. The setting "Proxy (watch internet)" is on by default. DNS is resolved on the watch and the addresses are IPv4 only.

## Proof that traffic passes

Each time the watch connects, its NetworkManager probes the new proxy network. Watch log for the session that started at 00:54:30 (network 104):

```
00:54:30.251 WearBluetooth: [CompanionProxyShard] ProxyConnection successfully connected, if=lo, mtu=1500
00:54:30.821 NetworkMonitor/104: PROBE_DNS connectivitycheck.gstatic.com 471ms OK 142.251.150.120
00:54:30.962 NetworkMonitor/104: PROBE_HTTP http://connectivitycheck.gstatic.com/generate_204 time=127ms ret=204
00:54:31.062 NetworkMonitor/104: PROBE_HTTPS https://connectivitycheck.gstatic.com/generate_204 time=236ms ret=204
00:54:31.077 ConnectivityService: [104 BLUETOOTH] validation passed
```

A DNS query over UDP to 8.8.8.8:53, TCP streams to 142.251.150.120 on ports 80 and 443, and the HTTP and HTTPS requests all went through OpenBridge and came back within 0.1 s to 0.5 s. The same probes passed for network 105 at 00:56:38 and network 106 at 00:58:45. One session carried about 20 KB in its first second (watch line `Total bytes RX/TX: 14157/5722`).

This observation does not cover requests from watch apps, and it does not cover the Wi-Fi off case. The result of 2026-11-28 (user reported no internet with watch Wi-Fi off) still has no watch-side capture.

## OpenBridge closes the proxy session after 120 s of silence

`Flow15Limits.IDLE_TIMEOUT_MILLIS` is `120_000` (`Flow15Protocol.kt:195`). `PeerSession.closeIfReadTimedOut` (`Flow15Relay.kt:238`) closes the session when a read from the watch has been blocked for that long, and the phone never sends a ping of its own. The watch log shows the effect three sessions in a row:

| Session | Last traffic from the watch | Watch sees the socket closed | Pixel logs the close | New proxy network | Validated |
| --- | --- | --- | --- | --- | --- |
| 1 (network 104) | 00:54:31.17 | 00:56:32.03 | 00:56:33.61 | 00:56:38.01 (105) | 00:56:38.86 |
| 2 (network 105) | between 00:56:38.9 and 00:56:39.2 | 00:58:39.24 | 00:58:40.78 | 00:58:45.27 (106) | 00:58:45.86 |

```
00:56:32.030 W sysproxy: [B] Reading from BluetoothSocket returns 0 bytes: Try again
00:56:32.031 D sysproxy: Signaled to terminate. Exit the poll loop.
```

The socket closes 120.9 s after the last bytes from the watch. That delay matches the relay timer and no timer on the watch. The earlier notes that say the watch reopens its Flow session every 128 s (`notes.md` line 29 of the 2026-11-28 night run, HANDOFF resume step 4 before this date) describe this timer. After the close the watch removes its proxy network, reconnects about 4 s later and validates the new network 0.9 s after that. It spends about 6 s of every 127 s without the proxy network, and each session gets a new network id.

What this means for Wi-Fi off is inferred, not observed. With its Wi-Fi off, the proxy network is the watch's only network. A drop every two idle minutes, each followed by a new network that must validate again, may be part of the "no internet" result of 2026-11-28. A second cause may also exist.

## Fix to try

Keep a session open while the Bluetooth link to the watch is up, and end it from the link state instead of from read silence. Before adding any keepalive, check the 2026-11-27 S21 capture (`captures/2026-11-27_stock-transfer/hci.log`) for PING frames (opcode 0x05) on the Flow channel and for how long a stock session stays idle. After the change, repeat this observation for three sessions. The watch should then keep one network id.

## Test still needed for Wi-Fi off

Turn the watch's Wi-Fi off, make one deliberate request from a watch app, and read the Pixel's proxy byte counter before and after. Wireless debugging stops with Wi-Fi off, so turn Wi-Fi on again afterwards and pull the watch log with `adb logcat -d`. The log buffer keeps the lines of the gap, as it did for the 00:04 to 00:38 period of run 3.
