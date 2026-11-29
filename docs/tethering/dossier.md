# S0.6 — Tethering dossier: how Wear OS watch networking rides the companion link

**Date:** 2026-11-19 · **Step:** S0.6 · **Feeds:** S4.1, S4.2, H4 (scenario 08)

**Evidence tags.** Every claim carries one of these:

- **VERIFIED**: read directly in a cited primary source, either an official doc, AOSP source, or code decompiled from the APK in this workspace (class and line given).
- **INFERRED**: reasoned from verified facts, not observed directly.
- **UNKNOWN**: open question, with how to resolve it.

---

## 0. Headline finding (read this first)

**The phone side of "watch internet over Bluetooth" does not run over the data layer or the Channels API.** It is a separate **socket-level TCP/UDP proxy** carried on its own **RFCOMM socket**. Google's Wear OS Companion SDK implements it. On a Galaxy Watch, that SDK is **embedded in the Samsung Watch6 plugin**, not in phone-side Google Play Services.

- **VERIFIED.** The plugin `com.samsung.wearable.watch6plugin` (APK sha256 `d8da7149…e5be01`) declares the service `com.google.android.libraries.wear.companion.proxy.service.WearProxyService` in its manifest (`exported=false`, separate process). Its log tag is `WearProxy`, and the SDK version string is `[Service]v6.1.9-eap02`.
- **VERIFIED.** The proxy listens for RFCOMM connections from the watch under two SDP service names:
  - `"Flow"` with UUID `fafbdd20-83f0-4389-addf-917ac9dae5b2` (labelled "legacy" in the code).
  - `"Flow15"` with a UUID the integrator configures. Samsung configures **`e9dc66d5-e94f-4ba5-809d-cc5595eefa71`**.
- **VERIFIED.** This solves an open item in the field research. teccheck documented the "Flow" and "Flow15" RFCOMM sockets ("Phone is server … Not sure what it's for", `repos/wearos-research/docs/btcomm.md`). They are the internet proxy.
  - The Flow15 UUID teccheck saw on a Pixel was `6a1eafb1-…`, which is not in the Samsung plugin.
  - **INFERRED:** Flow15's UUID is set per companion app. Pixel Watch app = `6a1eafb1…`, Samsung plugin = `e9dc66d5…`.
- **VERIFIED.** The wire protocol is a 1-byte-opcode binary format with no outer length prefix and no protobuf. It has opcodes for TCP_OPEN, TCP_WRITE, TCP_CLOSE, UDP_DATAGRAM, ACK, PING, handshake, network-state push, and bandwidth probes. The full opcode table is in §2.3.
- **VERIFIED.** This matches the published measurement study. Zhu et al. (SIGMETRICS 2019) describe Wear OS "CPROXY mode": the phone proxy "splits an end-to-end client-server connection into a server-phone TCP connection and a phone-wearable BT RFCOMM connection".

Implication for our app: the phone side of tethering can be built **with ordinary app APIs only**:

- `BluetoothAdapter.listenUsingRfcommWithServiceRecord`
- `java.nio` `SocketChannel` / `DatagramChannel`

It needs no Play Services, no privileged permission, and no data-layer session. That makes it the cheapest option to prototype. Option (a) as written in the brief (tunnelling over data-layer Channels) is **not** how stock Wear OS does it (§4).

---

## 1. Q1: What the official documentation commits to

| # | Claim | Tag | Source |
|---|---|---|---|
| 1.1 | "When a watch has a Bluetooth connection to a phone, the watch's network traffic is generally proxied through the phone." | VERIFIED (verbatim) | https://developer.android.com/training/wearables/data/network-access |
| 1.2 | "When a phone is unavailable, Wi-Fi and cellular networks are used, depending on the watch hardware." | VERIFIED (verbatim) | same page |
| 1.3 | "The platform chooses the default active network by balancing two needs: long battery life and network bandwidth." / "The Wear OS platform handles transitions between networks." | VERIFIED (verbatim) | same page |
| 1.4 | Apps that need bandwidth should `requestNetwork(...)` with `TRANSPORT_WIFI` (code sample) and `bindProcessToNetwork` in `onAvailable`. `TRANSPORT_BLUETOOTH` and `NET_CAPABILITY_*` are **not** mentioned. | VERIFIED | same page |
| 1.5 | "When a watch is connected over a Bluetooth LE connection, your app might have access to a bandwidth of only 4 kilobytes per second, depending on the watch." | VERIFIED (verbatim) | https://developer.android.com/training/wearables/apps/standalone-apps |
| 1.6 | Data Layer overview: "When devices are connected using Bluetooth, Data Layer uses this connection." / "Data is automatically routed through Google Cloud when Bluetooth is unavailable." It says nothing about internet proxying or ChannelClient carrying general traffic. It warns "don't try to open low-level sockets to create a communication channel." | VERIFIED (verbatim) | https://developer.android.com/training/wearables/data/overview |

**What the docs do *not* commit to (VERIFIED by absence on the three pages):**
- which component proxies the traffic
- which Bluetooth transport it uses
- that it is a TCP-terminating proxy
- IPv6 or UDP support
- any public API for a third-party phone app to provide the proxy

"Generally proxied" is behavioral only.

**Supporting non-normative source (VERIFIED, peer-reviewed):** X. Zhu, Y. E. Guo, A. Nikravesh, F. Qian, Z. M. Mao, *Understanding the Networking Performance of Wear OS*, Proc. ACM Meas. Anal. Comput. Syst. 3(1), 2019, doi:10.1145/3311074. PDF: https://www-users.cse.umn.edu/~fengqian/paper/wearos_sigm19.pdf. Quotes:
- §2: "the wearable OS typically introduces a pair of proxies on the smartphone and the wearable to bridge TCP/IP and BT. For the phone-side proxy, it maintains TCP connections to remote servers on behalf of the wearable. It strips off TCP/IP (BT) headers for downlink (uplink) traffic …"
- §2.1: "surfing the Internet via the smartphone as the gateway (called the CPROXY mode in Wear OS)"
- §4: "the CPROXY splits an end-to-end client-server connection into a server-phone TCP connection and a phone-wearable BT RFCOMM connection, while being transparent to both the wearable-side and server-side apps."
- §5: "all 7 smartwatches except Huawei Watch 2 use BT (through the CPROXY) when both BT and WiFi networks are available."
- Caveat: the paper covers Wear OS 1.5–2.20 (2015–2018), not Wear OS 4/5 on Samsung.

---

## 2. Q2: Mechanics, watch side and phone side

### 2.1 Watch side: what the open-source platform shows (AOSP `packages/modules/Connectivity`, `main`, head commit `2519a787…`, fetched 2026-11-19)

| # | Claim | Tag | Source |
|---|---|---|---|
| 2.1.1 | `ConnectivityManager.TYPE_PROXY = 16`, javadoc "The network that uses proxy to achieve connectivity." It is `@Deprecated @SystemApi {@hide}`. | VERIFIED | [ConnectivityManager.java ~L730-737](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/framework/src/android/net/ConnectivityManager.java) |
| 2.1.2 | ConnectivityService registers `TYPE_PROXY` as a supported legacy type only when the device has `FEATURE_WATCH`: `// TYPE_PROXY is only used on Wear`. | VERIFIED | [ConnectivityService.java L1203-1206](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/service/src/com/android/server/ConnectivityService.java) |
| 2.1.3 | ConnectivityService treats a network with `TRANSPORT_BLUETOOTH` on a `FEATURE_WATCH` device as **"wear proxy"**: `// Do not avoid captive portal when network is wear proxy.` So on the watch, the phone-proxy network is a NetworkAgent with transport **BLUETOOTH**. | VERIFIED (code + comment) | same file, L5150-5154 (`getCaptivePortalMode`) |
| 2.1.4 | The platform has no `NetworkCapabilities` transport or capability named "companion" or "proxy". `TRANSPORT_BLUETOOTH = 2` ("Indicates this network uses a Bluetooth transport.") is the only relevant transport. | VERIFIED (grep of full file: no "companion"/"proxy"/"watch") | [NetworkCapabilities.java L1320-1323](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/framework/src/android/net/NetworkCapabilities.java) |
| 2.1.5 | AOSP has a hook for **wear tethering in the Tethering module**, but it is a stub. `TetheringConfiguration` has the experiment flag `tether_enable_wear_tethering` ("Experiment flag to enable TETHERING_WEAR"), gated on API ≥ 33. `WearableConnectionManager` ("Manages Bluetooth connections from Wearable devices.") has an **empty** constructor and `dump()`. `CompanionDeviceManagerProxyService` exists "for use by Tethering with NetworkStack permissions" and only exposes `getAllAssociations()`. `TetheringManager` defines **no** `TETHERING_WEAR` constant. | VERIFIED | [Tethering/…/wear/WearableConnectionManager.java](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/src/com/android/networkstack/tethering/wear/WearableConnectionManager.java), [TetheringConfiguration.java L129-132, L655-658](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/src/com/android/networkstack/tethering/TetheringConfiguration.java), [service/…/wear/CompanionDeviceManagerProxyService.java](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/service/src/com/android/server/connectivity/wear/CompanionDeviceManagerProxyService.java) |
| 2.1.6 | The component that owns the watch-side proxy NetworkAgent is **not in AOSP**. It is proprietary Wear OS ("Clockwork") code. The paper agrees: "Unlike Android for handheld, Wear OS is not open-source." | VERIFIED (absence in AOSP; paper §2) | — |

**Plausible watch-side components (not observable from here):**

| Component (hypothesis) | Role | Confidence |
|---|---|---|
| A proprietary Wear system service that registers a NetworkAgent (`TRANSPORT_BLUETOOTH`, legacy type `TYPE_PROXY`) when the proxy RFCOMM link to the phone is up | Makes ConnectivityService report the watch as "online via phone" | **INFERRED, high.** Follows from 2.1.2 and 2.1.3. |
| A watch-side userspace TCP/IP terminator (TUN interface plus a user-space stack, or a native "sysproxy"-style daemon) that turns app sockets into TCP_OPEN, TCP_WRITE and UDP frames | The watch half of the CPROXY pair (paper Fig. 1: "Wear OS proxy, TCP/IP stack" on both ends) | **INFERRED, medium.** The protocol carries dst IPv4+port per TCP stream and src+dst address pairs for UDP_V2, which fits translation from IP packets. The component name is UNKNOWN. |
| Availability signal: the phone pushes `ACTIVE_NETWORK_STATE` (network type + metered flag) to the watch; the watch probably uses it to set its agent's connected and metered state | "Is internet available via phone" | **VERIFIED** that the phone sends it (§2.3). **INFERRED** how the watch uses it. |
| netd / VPN | Not involved in any evidence found | **UNKNOWN, low.** The proxy network is a normal NetworkAgent from netd's point of view. |
| Data layer (GMS `WearableService`, `WearIoStream`) | No evidence that internet traffic rides it. `WearIoStream` is listed only as a GMS log tag in `repos/wearos-research/docs/logging.md`, and nothing links it to the proxy. | **INFERRED, medium:** not the internet path. |

**Open watch-side question (UNKNOWN, critical for us):** how does the watch learn which UUID to dial? Possibilities:
1. It always tries the legacy `fafbdd20…` ("Flow").
2. Its OEM build is preconfigured with Samsung's `e9dc66d5…`.
3. The UUID is provisioned during setup over the data layer or the setup channel.

The plugin has a setup-channel step logging `"set tether config not supported."` and a `TetherConfigManager` tag, which supports option 3.
- Caution: in companion-SDK vocabulary, `ConnectionType.TETHERED` means "phone-paired watch" as opposed to `UNTETHERED` (LTE child watch). It does **not** mean network tethering. The tether-config strings may concern pairing mode rather than the proxy.
- H4 resolves this question (§5).

### 2.2 Phone side: Google Wear Companion SDK as shipped in the Samsung plugin (decompiled)

Reproduce with:

```
unzip downloads/com.samsung.wearable.watch6plugin.apk 'classes*.dex'
jadx --no-res -d out3 classes3.dex
jadx --no-res -d out5 classes5.dex
```

The workspace's `analysis/jadx-watch6plugin/` lacks most of these classes. They are in `classes3.dex`, and `jadx --single-class` recovers them.

| # | Claim | Tag | Location (plugin 2.2.13) |
|---|---|---|---|
| 2.2.1 | `WearProxyService` is an Android `Service` (exported=false, own process). The CDM-bound path starts it (`zzcom.PROXY_SERVICE_STARTED_CDM` in `onBind`), as do boot, restart, watchdog and OOBE intents. It starts the proxy when Bluetooth is ON and either paired watches > 0 or setup is active ("STARTED - there are paired watches"). It schedules a stop when there are no paired watches ("WILL STOP - no paired watches"). | VERIFIED | `libraries/wear/companion/proxy/service/WearProxyService.java` L61, L181, L212, L347-350; manifest `<service … WearProxyService>` |
| 2.2.2 | Samsung initialises the SDK with `new ProxyConfiguration(UUID "e9dc66d5-e94f-4ba5-809d-cc5595eefa71", enableBleProxy = default false)`. | VERIFIED | `com/samsung/android/companionservice/HMApplication.java` L174-176; `NotificationBridgeApplication.java` L179-181; default in `ProxyConfiguration` synthetic ctor L85-86 |
| 2.2.3 | `ProxyServiceManager` (obfuscated `Uv`, log `WearProxy [Manager]`) owns a `bluetoothConnectionManager` (`Pv`) and a `networkConnectionManager` (`Rv`), with states STOPPED/STARTED/RESTARTING/STOPPING and a health-check job. | VERIFIED | `wear_companion/Uv.java` ctor |
| 2.2.4 | `BluetoothConnectionManager` (`Pv`, `[BTConnMgr]`) **listens** (phone = server) with `listenUsingRfcommWithServiceRecord("Flow", fafbdd20-…)` ("produceLegacyRfcommSocketJob") and `("Flow15", <configured UUID>)` ("produceRfcommSocketJob"). These are secure RFCOMM sockets (authenticated and encrypted, needs a bond). | VERIFIED | `Pv.java` L48, L80, L107; `zzfta.java` ("Flow"), `zzftb.java` ("Flow15") |
| 2.2.5 | A BLE path exists. On API ≥ 35 with `enableBleProxy`, it listens with `listenUsingL2capChannel()` (L2CAP CoC, PSM published through a "psmGattManager" GATT service) **instead of** the Flow15 RFCOMM listener. Samsung leaves it off. | VERIFIED | `Pv.java` L141; `zzfsy.java` L76 |
| 2.2.6 | `NetworkConnectionManager` (`Rv`, `[NetConnMgr]`, single "Proxy-hub" thread, NIO selector) opens real sockets on the phone's **default network**: `SocketChannel.open(); configureBlocking(false); connect(dst)` for TCP and `DatagramChannel.open().connect(dst)` for UDP. It does not bind to a specific `Network`. | VERIFIED (code); "default network" **INFERRED** from the absence of `bindSocket`/`Network` calls | `C1586rw.java` L124-140; `Rv.java` cases 4-5 |
| 2.2.7 | Telemetry counts `proxy-service-tcp-connection-opened` ("Number of times a TCP connection is opened"). | VERIFIED | `zzcom.java` |
| 2.2.8 | Per-link transfer stats are kept per remote device as Upload/Download over the windows 1 min, 10 min, 1 h and 24 h. They appear in `dumpsys activity service …WearProxyService` output. | VERIFIED | `Pv.c()` dump; `WearProxyService.dump()` |

**Consequence (INFERRED, high):** stock tethering for a Galaxy Watch does **not** need phone-side GMS. The feasibility report attributed "net proxy" to phone GMS (§3.1 of `galaxy-watch6-grapheneos-feasibility.md`). That should be corrected: the proxy lives in the Samsung plugin's embedded companion SDK. Whether the *watch* will dial the proxy without a healthy data-layer session is a separate UNKNOWN (§5).

### 2.3 Proxy wire protocol on Flow/Flow15 (phone-side view, decompiled)

All integers are big-endian (Java `ByteBuffer` default). Each message starts with a 1-byte opcode, and its length follows from the opcode and its length fields. There is **no** u32 length prefix, which is a difference from the data layer. The receive buffer is 65 567 bytes, and the TCP_WRITE payload length field is u16 (max 65 535).

| Op | Name | Direction | Layout (after opcode) | Tag |
|---|---|---|---|---|
| 0x01 | TCP_OPEN | W→P | `u32 streamId, ipv4[4], u16 dstPort, u16 x` (13 bytes total). `x` is stored per connection; meaning UNKNOWN (app/uid tag?) | VERIFIED layout; `x` UNKNOWN |
| 0x02 | TCP_CLOSE | both | `u32 streamId` (5 bytes) | VERIFIED |
| 0x03 | TCP_WRITE | both | `u32 streamId, u16 len, payload[len]` (7 + len) | VERIFIED |
| 0x04 | UDP_DATAGRAM | both | `ipv4[4], u16 port, u16 len, payload` (9 + len) | VERIFIED |
| 0x05 | PING | both | `u32 nonce`; phone echoes it | VERIFIED |
| 0x06 | ACK | both | `u32 streamId`; the phone sends it after accepting each TCP_WRITE (flow control) | VERIFIED (phone sends after TCP_WRITE); watch use INFERRED |
| 0x07 | UDP_DATAGRAM_FAILURE | P→W | same layout as 0x04 | VERIFIED |
| 0x08 | PULL_REQUEST | W→P | `u32 id, u32 nbytes`; the phone answers with zero-filled PULL_DATA chunks of ≤ 65 535 bytes (a downlink bandwidth probe) | VERIFIED |
| 0x09 | PULL_DATA | P→W | `u32 id, u16 len, zeros` | VERIFIED |
| 0x0A | PACKAGE_NAME | W→P | `?[2], u16 len, utf8[len]`: attributes traffic to a watch package | VERIFIED length rule; field semantics INFERRED |
| 0x0B | ACTIVE_NETWORK_STATE | P→W | `i32 networkType, u8 isMetered` (6 bytes). Types: DISCONNECTED = -1, CELLULAR = 0, WIFI = 1, BLUETOOTH = 2, ETHERNET = 3, VPN = 4, WIFI_AWARE = 5, LOWPAN = 6. The phone sends it to every connected node on each change of the phone's default network. | VERIFIED |
| 0x0C / 0x0D | PUSH_REQUEST / PUSH_DATA | W→P | `u32 id, u32 n` / `u32 id, u16 len, data`: uplink probe | VERIFIED (parse); semantics INFERRED |
| 0x0E | UDP_V2_DATAGRAM | both | `srcIpv4[4], u16 srcPort, dstIpv4[4], u16 dstPort, u16 x, u16 len, payload` (17 + len outbound, 15 + len failure) | VERIFIED |
| 0x0F | UDP_V2_FAILURE | P→W | as above, without `x` | VERIFIED |
| 0x10 | HANDSHAKE_START | W→P | `u32 a, u16 len, body[len]` | VERIFIED layout |
| 0x11 | HANDSHAKE_ACK | P→W | `u32 5, u16 0` (7 bytes). **INFERRED:** 5 = protocol version. | VERIFIED bytes |
| 0x12 | HANDSHAKE_DONE | W→P | `u32, u16 len, body` | VERIFIED |
| 0x7F | UNKNOWN | — | an unrecognised opcode makes the phone throw `IOException` and drop the link | VERIFIED |

Per-link state machine: `ACCEPTING_HANDSHAKE → ACKNOWLEDGED → PASSED`. Whether data frames are refused before PASSED is UNKNOWN; check the full `C1297mw.b`.

Other properties:
- **IPv4-only.** Addresses are fixed 4-byte fields (VERIFIED). IPv6 destinations cannot be expressed. INFERRED: the watch's proxy network is IPv4-only, and DNS answers for IPv6-only hosts fail.
- **DNS.** There is no DNS opcode, and TCP_OPEN carries a literal IP. So **DNS resolution happens on the watch**, and queries leave as UDP_DATAGRAM / UDP_V2 frames to port 53 of some resolver address. INFERRED, high. Which resolver IP the watch uses is UNKNOWN (H4).

---

## 3. Q3: What official Android exposes to normal phone apps (target API 35/36)

| # | API | What it gives us | Who may use it | Tag / source |
|---|---|---|---|---|
| 3.1 | `CompanionDeviceManager.associate()` with `AssociationRequest.DEVICE_PROFILE_WATCH` (API 31) | Association with the watch; the system grants watch-profile role privileges | Normal apps. `REQUEST_COMPANION_PROFILE_WATCH` (API 31, normal). The user confirms in a system dialog. | VERIFIED: [AssociationRequest](https://developer.android.com/reference/android/companion/AssociationRequest), [Manifest.permission](https://developer.android.com/reference/android/Manifest.permission) |
| 3.2 | `REQUEST_COMPANION_RUN_IN_BACKGROUND`, `REQUEST_COMPANION_USE_DATA_IN_BACKGROUND` (API 26) | Run, and use data, in the background with an association. This is exactly what an always-on proxy needs. The Samsung plugin declares both. | Normal (protection level normal) | VERIFIED: Manifest.permission; plugin manifest |
| 3.3 | `CompanionDeviceService` (API 31; `onDevicePresenceEvent` API 36; `onDeviceAppeared(AssociationInfo)` API 33-35) | The system binds our service when the watch connects over BT or appears over BLE. The Samsung SDK starts the proxy from this binding. | Normal apps with an association. `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE` (API 31). | VERIFIED: [CompanionDeviceService](https://developer.android.com/reference/android/companion/CompanionDeviceService); plugin `WearCompanionDeviceService` + `BIND_COMPANION_DEVICE_SERVICE` |
| 3.4 | `CompanionDeviceManager.attachSystemDataTransport(id, in, out)` (API 34) | Lets the **system** move its own data (permission sync, call metadata) over our stream. It is **not** a network or IP transport. | Needs `DELIVER_COMPANION_MESSAGES`. The docs list no protection level. INFERRED: privileged or signature, not grantable to us. | VERIFIED (API + perm): [CompanionDeviceManager](https://developer.android.com/reference/android/companion/CompanionDeviceManager); protection level UNKNOWN |
| 3.5 | `ConnectivityManager.requestNetwork` + `NetworkCapabilities` | No "companion" transport or capability exists to request or provide. `TYPE_PROXY` is `@SystemApi @hide` and only registered on watches. | — | VERIFIED (§2.1) |
| 3.6 | Providing a network on the **phone** side (NetworkAgent / NetworkProvider) | Irrelevant here (that would be the watch side) and system-only anyway | — | INFERRED |
| 3.7 | `TetheringManager` (public since API 36) | Only `TETHERING_WIFI` is public. `startTethering` is annotated `@RequiresPermission(TETHER_PRIVILEGED, conditional = true)`. `TETHERING_BLUETOOTH = 2` is `@SystemApi @hide`. There is no `TETHERING_WEAR` constant; the wear path is an experiment flag with a stub (§2.1.5). | Third-party apps cannot start BT tethering | VERIFIED: [TetheringManager ref](https://developer.android.com/reference/android/net/TetheringManager); [TetheringManager.java L179-185, L1401](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/common/TetheringLib/src/android/net/TetheringManager.java) |
| 3.8 | `BluetoothPan` (PAN/BNEP) | The class is `@SystemApi`. `setBluetoothTethering()` requires `BLUETOOTH_CONNECT + BLUETOOTH_PRIVILEGED + TETHER_PRIVILEGED`. Not in the public SDK (the developer.android.com page returns 404). | System apps only. **But** the user can enable "Bluetooth tethering" by hand in GrapheneOS Settings. | VERIFIED: [BluetoothPan.java L68-69, L498-505](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/heads/main/framework/java/android/bluetooth/BluetoothPan.java) |
| 3.9 | `BluetoothAdapter.listenUsingRfcommWithServiceRecord` / `listenUsingL2capChannel` (API 29) | Everything the stock proxy uses | Normal apps with `BLUETOOTH_CONNECT` (runtime, API 31+) | VERIFIED (public SDK; used by the stock proxy, §2.2.4) |

**Answer to Q3:** official Android has **no public "companion networking" API**. The companion APIs (3.1-3.3) give lifecycle, background and presence privileges that help us *host* a proxy. The proxy itself has to be implemented by hand on public Bluetooth and socket APIs, which is exactly what Google's own companion SDK does. All of this works on API 35/36. The minimum floor is API 31 for the watch profile; API 36 adds `onDevicePresenceEvent`.

---

## 4. Q4: Implementation options

### Option A′: reimplement the native Wear proxy (Flow/Flow15 RFCOMM socket proxy). **Recommended first.**

- **Watch must support:**
  - its stock proxy client, which exists on all Wear OS watches per §1 (VERIFIED behaviour)
  - dialling our phone on `fafbdd20…` or `e9dc66d5…` (UNKNOWN: which one, and on what trigger)
  - a bond to our phone (needed already for G1)
- **We implement:**
  - two RFCOMM server sockets using the same SDP names and UUIDs as stock
  - the §2.3 protocol: handshake, TCP_OPEN, TCP_WRITE, ACK, TCP_CLOSE, UDP_DATAGRAM, UDP_V2, PING, ACTIVE_NETWORK_STATE push, and PULL/PUSH probes
  - an NIO selector loop
  - a CDM watch association plus `CompanionDeviceService` for background lifetime and the background-data exemption

  Roughly 1-1.5k lines of Kotlin. Testable against `testserver/` with a fake watch client.
- **Risks:**
  1. The watch may only dial the proxy UUID after the data-layer / Samsung session reports a healthy "companion" (couples to G1).
  2. The UUID may be provisioned per companion, possibly over the setup channel.
  3. Undiscovered parts of the handshake body may carry an identity or version check.
  4. IPv4-only.
  5. Bufferbloat and latency, as the paper documents. Mitigate with a small per-stream send buffer.
  6. Protocol churn across SDK versions (current `v6.1.9-eap02`).
  7. Licensing: we reimplement from documentation, without copying decompiled code. Clean-room note: this dossier is the spec.
- **Evidence strength:** phone side VERIFIED; watch-side behaviour INFERRED.

### Option A: data-layer Channel proxy (as framed in the brief)

- **Watch must support:** a watch-side component that captures app traffic and sends it over `ChannelClient`. **No evidence** that stock watch-side GMS does this for system traffic (INFERRED: the stock path is Flow/Flow15, §2.2). On a stock watch this means **installing our own watch app** that runs a `VpnService` and tunnels packets over Channels. Whether Wear OS on the Watch6 allows `VpnService` is UNKNOWN.
- **We implement:**
  - the Channels API (S2.4, from the microG `ChannelManager`, Apache-2.0)
  - a watch-side VPN app
  - a phone-side user-space TCP/IP stack (or SOCKS endpoint) to terminate the tunnelled packets
- **Risks:**
  - It needs a watch app, which may be outside the "stock watch" spirit (it is not a firmware change, though).
  - Throughput is limited by data-layer framing: microG chunks at 8 KiB, adds protobuf overhead per chunk, and uses an ack scheme.
  - It competes with notification and media traffic on the same RFCOMM link.
  - It duplicates what the OS already does natively.
- **Use only if A′ is blocked by watch-side gating.**

### Option B: Bluetooth PAN/BNEP tethering

- **Watch must support:** the PAN client (PANU) role, and Wear OS must accept a BNEP network as default. **UNKNOWN.**
  - ConnectivityService on any device with `FEATURE_BLUETOOTH` registers `TYPE_BLUETOOTH` (VERIFIED, ConnectivityService L1200-1202).
  - Whether Samsung's Wear OS build enables the PAN profile, and whether the Wear system UI ever *initiates* a PANU connection, is unknown. Stock Wear OS uses the proxy instead (§2), so INFERRED: unlikely to be wired up.
- **We implement:** nothing in-app. The phone side cannot be driven by a normal app (§3.8). The user toggles "Bluetooth tethering" in GrapheneOS Settings, and the watch must connect as PANU.
- **Risks:**
  - No API to trigger the watch to connect.
  - It would likely collide with the proxy NetworkAgent, since both are TRANSPORT_BLUETOOTH.
  - Zero control from our app.
- **Cheap to falsify:** read the watch's SDP UUIDs (H4 step B1). If `0x1115` (PANU) is not advertised or not consumed, drop the option.

### Option C: official companion networking APIs

- **Does not exist** for normal apps (VERIFIED, §3). The CDM pieces are **complements** to A′ (lifecycle, background data, presence), not alternatives.
- AOSP's `TETHERING_WEAR` / `WearableConnectionManager` is an unfinished, system-only stub (VERIFIED, §2.1.5). Watch it as a long-term signal: if Google moves the proxy into the Tethering mainline module, a future GrapheneOS might provide it natively.

| | A′ native proxy | A Channel tunnel | B PAN | C official |
|---|---|---|---|---|
| Watch changes | none | watch app | none | n/a |
| Phone permissions | BLUETOOTH_CONNECT, CDM (normal) | same | system only | n/a |
| Matches stock | yes | no | no | n/a |
| Main unknown | does the watch dial us | VpnService on watch | PANU on watch | — |

---

## 5. Q5: Instrumentation plan for H4 / scenario 08 (HCI snoop + logcat)

### H4a: passive capture, stock phone with Galaxy Wearable plugin, tethering working

**Setup:**
- Enable the HCI snoop log (full). Phone Wi-Fi on, watch Wi-Fi **off**, watch LTE off (if LTE model).
- `adb logcat -s WearProxy:V` on the phone. Before capturing, run `adb shell setprop log.tag.WearProxy VERBOSE`: the SDK checks `Log.isLoggable(tag, DEBUG)` on `user` builds.
- After the run: `adb shell dumpsys activity service com.google.android.libraries.wear.companion.proxy.service.WearProxyService`. This prints state history, the Flow/Flow15 jobs, connections, and upload/download bytes per window.
- On the watch, if ADB debugging can be enabled: `dumpsys connectivity` to see the proxy NetworkAgent (transport BLUETOOTH, legacy type PROXY?), its LinkProperties (interface name, DNS servers, MTU), and whether it is IPv4-only.

**Wireshark checks (filters):**

1. **Who dials whom.** Filter `btsdp`: look for SDP ServiceSearchAttribute requests **from the watch** for UUID `e9dc66d5-e94f-4ba5-809d-cc5595eefa71` and/or `fafbdd20-83f0-4389-addf-917ac9dae5b2`, and the RFCOMM server channel returned. This answers the "which UUID" UNKNOWN.
2. **Timing relative to the data layer.** `btrfcomm` with SABM on the proxy DLCI. Compare its timestamp with the data-layer link (`5e8945b0…` DLCI) coming up. Does the proxy connect only after a data-layer handshake? This is the gating question for G2.
3. **Handshake.** The first frames on the proxy DLCI should be `0x10 …` (watch), `0x11 00000005 0000` (phone), `0x12 …` (watch). Record the HANDSHAKE_START body: does it contain node ID, version or capabilities?
4. **Availability signal.** Expect a 6-byte `0x0B 00000001 00` (WIFI, unmetered) from the phone right after the handshake. Toggle phone Wi-Fi ↔ cellular mid-capture and expect `0x0B 00000000 01`.
5. **DNS path.** On the watch, browse to a fresh hostname. Expect a `0x04` or `0x0E` frame with dst port `0x0035` (53) and a DNS query in the payload, before the `0x01` TCP_OPEN to the resolved IPv4. Record the resolver IP: it shows whose DNS the watch uses (phone's? fixed?). If no port-53 frame appears, DNS travels another way. Then search the **data-layer** DLCI (`wear_dissector.lua`) for the hostname string, and check for DoT/DoH (TCP_OPEN to :853 / :443 of 8.8.8.8, 1.1.1.1 and similar).
6. **Frame sizes and throughput.** Run a large download on the watch:
   - Measure RFCOMM frame sizes (negotiated RFCOMM MTU / L2CAP MTU in the PN and L2CAP config frames).
   - Measure TCP_WRITE `len` distribution (≤ 65 535; expect many near the RFCOMM MTU or 4 KiB / 64 KiB buffer boundaries).
   - Check the ACK cadence (one `0x06` per `0x03`).
   - Compute goodput from frame timestamps and compare with `dumpsys` byte counters.
7. **Probes.** Look for `0x08`/`0x09` (PULL) and `0x0C`/`0x0D` (PUSH) bursts. These are bandwidth tests that likely drive watch-side network selection. Log their sizes and cadence.
8. **Package attribution.** Collect the `0x0A` PACKAGE_NAME frames to learn which watch apps generate traffic.
9. **Negative controls.** Confirm that **no** BNEP (`bnep` filter, L2CAP PSM 0x000F) traffic and **no** large `ChannelDataRequest` streams on the data-layer DLCI coincide with browsing. This confirms that A and B are not the stock path.
10. **PAN feasibility (B1).** Read the watch's advertised UUIDs (phone app: `BluetoothDevice.fetchUuidsWithSdp()`, or `sdptool browse` from a Linux host). Note any `0x1115` PANU / `0x1116` NAP. Optionally enable GrapheneOS Bluetooth tethering and watch for a BNEP connect attempt from the watch (expect none).

### H4b: our app

1. Start the A′ listener. Confirm the watch dials it (same SDP/RFCOMM signature as H4a).
2. Diff our handshake and network-state bytes against the H4a capture.
3. Pass criteria for **G2**:
   - The watch reports "connected via phone".
   - DNS + HTTPS work from a watch app.
   - Sustained goodput ≥ 50 % of the stock figure measured in H4a.

**Dissector work (S0.5 / S4.1):** add a `wearproxy` Lua dissector for the §2.3 opcodes (opcode-driven lengths, no u32 prefix). Register it by RFCOMM channel number learned from SDP. The existing `wear_dissector.lua` assumes u32-length protobuf and will mis-parse these frames.

---

## 6. Open questions → owners

| ID | Question | Resolve via |
|---|---|---|
| U1 | Which UUID the Watch6 dials, and what triggers it | H4a check 1 |
| U2 | Is the proxy dial gated on a data-layer session or a Samsung/GMS state? | H4a check 2; H4b with the data layer down |
| U3 | HANDSHAKE_START/DONE body semantics; any identity check | H4a check 3; finish decompiling `C1297mw.b` and the watch→phone handshake handling (S4.1) |
| U4 | Meaning of the `u16 x` in TCP_OPEN / UDP_V2 and the first 2 bytes of PACKAGE_NAME | S4.1 static analysis + capture correlation |
| U5 | Watch DNS resolver address and IPv6 behaviour | H4a check 5; watch `dumpsys connectivity` |
| U6 | PANU support on the Watch6 | H4a check 10 |
| U7 | `DELIVER_COMPANION_MESSAGES` protection level | AOSP `frameworks/base/core/res/AndroidManifest.xml` (low priority: not needed for A′) |

## 7. Source index

- Android docs: [network-access](https://developer.android.com/training/wearables/data/network-access), [standalone-apps](https://developer.android.com/training/wearables/apps/standalone-apps), [data overview](https://developer.android.com/training/wearables/data/overview), [AssociationRequest](https://developer.android.com/reference/android/companion/AssociationRequest), [CompanionDeviceManager](https://developer.android.com/reference/android/companion/CompanionDeviceManager), [CompanionDeviceService](https://developer.android.com/reference/android/companion/CompanionDeviceService), [Manifest.permission](https://developer.android.com/reference/android/Manifest.permission), [TetheringManager](https://developer.android.com/reference/android/net/TetheringManager)
- AOSP (`refs/heads/main`, fetched 2026-11-19): Connectivity [ConnectivityManager.java](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/framework/src/android/net/ConnectivityManager.java), [NetworkCapabilities.java](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/framework/src/android/net/NetworkCapabilities.java), [ConnectivityService.java](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/service/src/com/android/server/ConnectivityService.java), [CompanionDeviceManagerProxyService.java](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/service/src/com/android/server/connectivity/wear/CompanionDeviceManagerProxyService.java), [Tethering wear/](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/src/com/android/networkstack/tethering/wear/), [TetheringConfiguration.java](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/src/com/android/networkstack/tethering/TetheringConfiguration.java), [TetheringManager.java](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/Tethering/common/TetheringLib/src/android/net/TetheringManager.java); Bluetooth [BluetoothPan.java](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/heads/main/framework/java/android/bluetooth/BluetoothPan.java)
- Paper: Zhu et al., SIGMETRICS 2019, doi:10.1145/3311074
- Workspace: `downloads/com.samsung.wearable.watch6plugin.apk` (classes3.dex = Google companion SDK; classes5.dex = Samsung companionservice); `repos/wearos-research/docs/btcomm.md` (Flow/Flow15); `analysis/pr_…ChannelManager.java` (Channels, relevant to option A only)
