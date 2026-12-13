# 2026-12-13 watch internet proxy, intermittent failures found in the code

The user reported that internet sharing works only part of the time, with no visible pattern. This note covers a code review of `core/proxy` and its wiring in the app on branch `t3/investigate-intermittent-wifi-proxy` (base `3031483`, the `main` of 2026-12-01). No device run was made.

## Causes found

1. **The relay ran out of threads.** `Flow15Relay` used a fixed pool of eight threads. Each blocking read held one thread: the watch's socket, each open TCP stream, and each UDP flow. UDP flows never ended, because `receive()` had no timeout. The watch resolves names itself and sends each DNS query from a new source port, so each lookup kept a thread for the rest of the proxy session. Once the eight threads were in use, new reader tasks waited in the queue. Requests still reached the internet, but no reply came back to the watch. The session stayed open, so the watchdog saw a healthy proxy. Internet came back only when the Bluetooth link dropped. This matches the record: the watch's own three probes passed (one DNS query, two TCP streams) while real use with watch Wi-Fi off failed. Until build `fa9b3a23…` the 120 s idle close recycled the session and freed the threads. After the idle close was removed on 2026-11-29, a starved session lasted until the link dropped. Reproduced by `manyDnsQueriesAndOpenStreamsDoNotStallTheSession`, which timed out on the old code at the seventh stream.
2. **One slow connect stopped the whole session.** `TCP_OPEN` ran a blocking `connect()` with no timeout on the thread that reads the watch's socket. An address that does not answer stopped every other stream for up to about two minutes. Each write to a server ran on the same thread. Reproduced by `aSlowConnectDoesNotHoldBackOtherStreams`.
3. **A refused open was never answered.** Past 128 streams, `TCP_OPEN` returned without a `TCP_CLOSE`, so the watch's stream waited forever. Reproduced by `aRefusedOpenIsClosedOnTheWatch`.
4. **The phone's network state was sent once per session.** The stock phone sends `ACTIVE_NETWORK_STATE` on each change of its default network (dossier §2.3, opcode 0x0B). OpenBridge sent it only when the session started. A session that started while the phone had no network, or during a VPN reconnect, kept DISCONNECTED (-1). A move between Wi-Fi and mobile data was not reported to the watch.
5. **The RFCOMM listener did not recover from a Bluetooth restart.** On an `accept()` error, `Flow15AndroidServer` called `accept()` again on the same dead socket in a loop. After Bluetooth was turned off and on, the watch could not attach until the companion service restarted, while the app still showed "Listening". Inferred from the code and Android's documented behaviour. Not reproduced on the Pixel.
6. **The watchdog had two bounces per run of the service.** `ProxyWatchdog` never gave its bounces back. The service runs for days, so after the second stuck link of a run (status/2026-11-29-proxy-stuck-after-update.md) it stopped helping.

## Changes

- `Flow15Relay`: cached pool of daemon threads. Each TCP stream has a serial queue for its connect and writes, so the watch's socket is always read. Connect timeout of 30 s. A UDP flow closes after 60 s with no datagram in either direction (`Flow15RelayConfig.udpIdleMillis`). A refused or failed open gets `TCP_CLOSE`. A failed UDP open gets the failure frame. `networkChanged()` sends the new state to every session that has had one, when it differs. `workerThreads` is removed from the config.
- `ProxyController` and `AndroidProxyLifecycle`: a change of the phone's default network reaches the relay once per real change.
- `Flow15AndroidServer`: after an `accept()` error it listens again, at once and then every 3 s while that fails.
- `ProxyWatchdog`: an attached proxy session resets the bounce count. `CompanionService` logs the give-up line again after a later attach.

## Checks

`./gradlew --offline --no-daemon :core:proxy:testDebugUnitTest :core:datalayer:testDebugUnitTest :core:bridges:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` passed: proxy 13, datalayer 162 (1 skipped), bridges 27, app 89 tests, and lint reported 0 errors and 4 warnings. The proxy tests passed three more times with `--rerun-tasks`. New tests: the three reproductions above, `aChangeOfThePhoneNetworkReachesTheWatch`, `aNetworkChangeReachesTheRunningListenerOnce` and `anAttachedProxyGivesTheBouncesBack`. Debug APK SHA-256 `b3efd3c6a07652014db4b7e1a33638224dd9559ab7440ac157e82e922f38930a`. Not installed.

## Still open

- A device run with the watch's Wi-Fi off. Browse or sync for several minutes from a watch app. With the old build the proxy counter should stop rising after a few lookups. With this build it should keep rising.
- Bluetooth off and on with the service running. The watch should attach `Flow` again within a few seconds of the link.
- Whether the watch's `TCP_CLOSE` means a full close or a half close is unknown. The relay still closes the socket fully, as before.
- The stuck state after a data-layer reconnect while a proxy session is open (2026-11-29) can now happen after any quick reconnect, because the proxy session no longer ends on its own. The watchdog repairs it. Closing the proxy sessions when the data-layer session ends might prevent it, but no watch log shows that this would help.
