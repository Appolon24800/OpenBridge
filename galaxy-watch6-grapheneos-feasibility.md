# Galaxy Watch 6 Classic on GrapheneOS without Google Play Services — Feasibility Study

> **Addendum (2026-11-19, post wave-1 research — see PLAN.md for the living version):**
> Corrections from deep analysis: (1) the Bluetooth-tethering proxy is implemented in the
> **Samsung Watch6 plugin** (service UUID `e9dc66d5…`, "Flow15"), not in phone-side GMS, and
> does not use the data layer/Channels — its message format was recovered from the decompiled
> plugin, cutting the tethering risk and effort substantially (§Phase 4 of PLAN.md). (2) SAK
> secure channels are skipped entirely on non-Samsung phones running Android 13+. (3) An
> unencrypted BLE "transfer watch to new phone" channel (plain JSON on non-Samsung phones)
> exists — the most promising path to adopting an already-set-up watch without factory reset.
> (4) The full data-layer codec (protobuf field numbers) was recovered from microG's
> Apache-2.0 `Wearable` library. (5) microG PR #3473 does not compile (missing classes) and its
> app-layer paths are the author's invention. Overall verdict unchanged pending gate G1
> (watch accepting a non-GMS host node).

**Date:** 2026-11-19
**Scope:** Full analysis of what it takes to drive a stock Samsung Galaxy Watch 6 Classic (Wear OS, no OEM unlock, no watch mods) from a GrapheneOS phone with **zero Google Play Services on the phone**, covering: Bluetooth internet sharing (tethering), media controls, volume, notifications.
**Verdict up front:** Not in "a few days". A few days gets you a research plan and maybe a pairing PoC skeleton. Realistic: **4–10 weeks of focused work** for a partial (notifications + media) standalone companion app, with tethering and first-pairing being the two genuinely unproven parts. The zero-effort fallback (GrapheneOS sandboxed Play, no Google account needed on the phone) already delivers all four features today.

---

## 1. TL;DR answer

| Question | Answer |
|---|---|
| Can all 4 features work on GrapheneOS with *no* Play Services at all? | **Eventually plausible, unproven.** The wire protocol is an open-ish book (RFCOMM + length-prefixed protobuf, no account-bound crypto in the data layer), but nobody has demonstrated a full Samsung watch + de-Googled phone pairing on real hardware yet. |
| In a few days with a few agents? | **No.** The microG project has had a $1,340–$2,340 bounty open on this for **10+ years** (issue #2843, 0/10 subtasks done). The best existing implementation (PR #3473 / #3286) was closed unmerged and **never verified on real hardware**. |
| Biggest blockers | (1) Samsung's first-time setup/provisioning handshake, (2) the watch possibly refusing a non-GMS "host", (3) the network/tethering proxy layer. See §6. |
| Does the phone need to be "spoofed"? | Less than you think. Samsung's checks are app-level (package existence + min version) and trivially patchable. The real work is **reimplementing the protocol**, not spoofing an identity. |
| Zero-work alternative that meets your constraints *today* | GrapheneOS **sandboxed Play** in the main profile (or a secondary user/work profile for isolation), **with no Google account logged in on the phone**. Watch keeps its own Google account on-watch. Notifications, media, volume, tethering all work. |

---

## 2. Artifacts collected (this session)

| Artifact | Path | Notes |
|---|---|---|
| Galaxy Wearable 2.2.72 (`com.samsung.android.app.watchmanager`) | `downloads/com.samsung.android.app.watchmanager.apk` (15 MB) | Decompiled: `analysis/jadx-watchmanager/` |
| Galaxy Watch6 Plugin 2.2.13 (`com.samsung.wearable.watch6plugin`) | `downloads/com.samsung.wearable.watch6plugin.apk` (167 MB, 8 dex) | Decompiled (no-res): `analysis/jadx-watch6plugin/` |
| microG WearOS implementation (PR #3473 diff) | `analysis/pr3473.diff` (3,327 lines) + extracted classes `analysis/pr_*.java` | RFCOMM transport, Call/Media/Notification bridges, ChannelManager |
| TecCheck WearOS research repo | `repos/wearos-research/` | BT UUIDs, protobuf framing, log tags, Wireshark dissector |
| Firmware | *not downloaded* | Not needed: watch stays 100% stock (your constraint). All RE happens phone-side + over-the-air. If ever needed: samfrew/samfw-style mirrors carry SM-R950/R960 images. |

---

## 3. How the stack actually works (verified from the APKs)

### 3.1 Phone-side components

```
┌─ PHONE (stock) ──────────────────────────────────────────────┐
│ Galaxy Wearable (com.samsung.android.app.watchmanager)       │
│  └─ setup wizard, plugin host, checks GMS pkg + min version  │
│ Galaxy Watch6 Plugin (com.samsung.wearable.watch6plugin)     │
│  └─ 167 MB: setupwizard AIDL, companionservice/bluetooth,    │
│     clockwork API settings, embedded GMS API clients, watch  │
│     faces/apps assets, call & message relays                 │
│ Google Play Services (com.google.android.gms)  ← THE CORE    │
│  └─ Wear OS companion stack: RFCOMM data-layer, node mgmt,   │
│     notification listener, media session hook, net proxy     │
└──────────────────────────────────────────────────────────────┘
          │  BR/EDR RFCOMM + BLE GATT (after standard bonding)
┌─ WATCH (stock Wear OS, keeps its own GMS + Play) ────────────┐
│ Watch-side GMS ↔ phone-side GMS speak the "data layer"       │
└──────────────────────────────────────────────────────────────┘
```

**The single most important fact:** for Wear OS 3/4/5 watches (Watch4+, including Watch6 Classic), the phone half of the watch's companion protocol lives **inside Google Play Services**, not inside Galaxy Wearable. Samsung's app is "just" the setup wizard + plugin host; it hard-checks GMS:
- `GoogleRequirementUtils.isGooglePlayServiceAvailable()` — requires `com.google.android.gms` installed **and enabled** (`analysis/jadx-watchmanager/.../GoogleRequirementUtils.java`).
- `PairingProblemChecker` enforces a **minimum GMS version** declared per watch plugin; setup UI: *"To set up your watch, you need to update Google Play Service"*.

### 3.2 Wire protocol (verified: Samsung APK constants + teccheck repo + microG PR)

| Layer | Detail |
|---|---|
| Transport | BR/EDR **RFCOMM**, standard Android bonding (no custom link-layer crypto observed in the data layer) |
| Primary data channel UUID | `5e8945b0-9525-11e3-a5e2-0800200c9a66` ("DATA_LAYER" in Samsung's own `BluetoothUuidUtil`; "WearableBt" in teccheck's captures) |
| Alt/PR UUID | `a3c87500-8ed3-4bdf-8a39-a01bebede295` (used by microG PR; also present in GMS) |
| Samsung SAK channels | `0aa62597-f040-42ef-82e4-0314fdfb7478` (secure) / `0bb62597-…` (insecure), plus `BluetoothSecureManager` in the app |
| Aux channels | "Flow" `fafbdd20-83f0-4389-addf-917ac9dae5b2`, "Flow15" `6a1eafb1-61c0-42a0-8bb0-a336fb1c3f00` (phone is server) |
| BLE | Service `C9C92447-8F77-4C63-9C79-25E71B4CA9B3`, characteristic `ABDD3056-28FA-441D-A470-55A75A52553A` (used by GMS; role not fully documented) |
| Framing | 4-byte big-endian length prefix + **protobuf** payload, multiple messages per RFCOMM PDU (see `repos/wearos-research/tools/wear_dissector.lua`) |
| Node/session | `SyncTableEntry` seqId sync per node, `ConnectionConfiguration`, node IDs, Channel open/data/close messages |
| **Crypto** | **No account-bound crypto found in the implemented pairing/data path.** Auth appears to be: standard BT bond + app-level protocol. This is the single biggest piece of good news. |

### 3.3 Your four features → concrete wire paths (from the microG PR implementation)

| Feature | How it rides the data layer | Status of knowledge |
|---|---|---|
| **Notifications** | `NotificationListenerService` on phone → encode → path **`/wearable/notification`** → watch shows/dismisses | Well understood (PR implements it, incl. removal sync & action dispatch) |
| **Media controls** | Phone `MediaSession` state → **`/wearable/media`**; watch buttons → **`/wearable/media/command`** | Well understood: play, pause, next, previous |
| **Volume** | Same media path — **volume up/down are media commands** (`MediaBridge`) | Well understood for *media* volume; system/watch volume is watch-local anyway |
| **BT internet sharing** | Watch network traffic is proxied over the companion link (Android docs: "the watch's network traffic is generally proxied through the phone") via the **Channels API** (stream/socket semantics — `ChannelManager`, `WearIoStream` log tag) | **Least documented.** Channels API is implemented in the PR; the full network-proxy behavior (how watch GMS decides "internet available", DHCP-ish handover, MTU behavior) is unverified |

Bonus already implemented in the PR: phone call state + answer/end/silence (`/wearable/phone`, `/wearable/phone/command`).

---

## 4. Prior art (what you build on)

1. **microG PR #3473** (closed, unmerged, 2026) and its parent **PR #3286** by `samuel-asleep` — the only known phone-side Wear stack implementation in source form: `BluetoothConnectionThread`, `MessageHandler`, `CallBridge`, `MediaBridge`, `NotificationBridge`, `ChannelManager`, node DB. **Caveats:** never confirmed working on retail hardware by a third party; bounty-claim drama ("AI vibecoding" accusations); test builds on `samuel-asleep/GmsCore` Actions. Treat as a *very good map*, not a working product. Apache-2.0 licensed — code is reusable in a standalone app.
2. **teccheck/wearos-research** — live RE effort (Pixel Watch based): UUIDs, protobuf framing, Wireshark dissector, log-tag cheat sheet (`Wear_Transport`, `Wear_PlaySetup`, `Wear_AccountMatching`, …).
3. **microG issue #2843** — bounty $1,340–$2,340, open 10+ years, 0/10 subtasks: calibration for how hard the *full* problem is considered to be.
4. **Gadgetbridge** — explicitly supports **no** Galaxy Watch4+ (Wear OS) device. Supports Amazfit/Pebble/etc.; a Gadgetbridge-style architecture is exactly what you'd be building for Wear OS.
5. **GrapheneOS community threads** — Galaxy Watch works reliably **with sandboxed Play** (requirements: same owner profile, Nearby-devices + notification access for GMS, battery unrestricted). Confirms both "GMS-dependence" and "works when GMS present".

---

## 5. The GrapheneOS reality check

- **microG is not an option on GrapheneOS.** GrapheneOS does not and will not support signature spoofing (official FAQ/forum position). So even if microG merged WearOS support tomorrow, you couldn't use it as a GMS *replacement*. **However**: the Wear protocol code doesn't need signature spoofing if you lift it into a **standalone companion app** (your "maybe an app" idea) — opening RFCOMM sockets, `NotificationListenerService`, `MediaSessionManager`, and a local VPN/proxy are all normal-app permissions.
- **Sandboxed Play (the fallback)** runs GMS as a normal sandboxed app; it never gets system privileges, and it works **without any Google account on the phone**. Watch setup then signs the *watch's* Google account on the watch itself. This is A-to-Z functional today, zero development, and is what most GrapheneOS + Galaxy Watch users run. If your threat model is "no Google account on the phone / minimal phoning-home" rather than "zero GMS binaries", this is the rational choice. You can further isolate it in a secondary user profile so it only runs when you open that profile.

---

## 6. Honest blocker & risk list for the from-scratch path

| # | Risk | Severity | Why |
|---|---|---|---|
| 1 | **First-time pairing / provisioning.** Watch4+ factory-resets when moving to a new host; out-of-box setup runs Samsung's wizard (SAK secure channels, `BluetoothSecureManager`, GMS `Wear_PlaySetup`, account matching). No public RE of the full provisioning handshake exists. | **High** — this is the make-or-break. Mitigation: do initial setup once on any stock phone (watch keeps its Google account, Knox intact), then attack *reconnection* with your app impersonating the bonded host. Unknown: whether the watch re-runs provisioning when the host identity/node ID changes. |
| 2 | **Watch-side node validation.** Watch GMS may expect the peer to identify as `com.google.android.gms` with a consistent node ID / certificates. The microG PR found no crypto handshake — encouraging but unverified on a Samsung watch (PR targeted the generic Wear protocol; nobody reproduced it on a Watch6). | Medium-High |
| 3 | **Tethering layer.** Network proxying over Channels is implemented at the API level but the runtime behavior (availability signaling, proxy protocol details, performance) is undocumented. May additionally need the phone to look like a "watch companion" for the watch to even attempt routing. | Medium-High |
| 4 | **Samsung extras.** Some Samsung features (watch faces, settings sync, Bixby, Samsung account features) ride Samsung's own SAK/SAP channels with proprietary crypto (XDA SAP threads from 2014 already flagged the crypto as the hard part). You must live without them — fine for your stated feature set. | Low (scope excludes them) |
| 5 | **Protocol churn.** Wear OS 4→5→6 updates have changed the data layer before (e.g., Wi-Fi/cloud relay removal, transport changes). Your implementation is a moving target; watch firmware updates can break you. | Medium (ongoing maintenance) |
| 6 | **Obfuscated Samsung code.** Galaxy Wearable/Plugin are R8-obfuscated (though `twatchmanager`/`companionservice` package names survive; strings and UUIDs are intact). GMS itself is far harder (DexGuard, native). You mostly RE GMS via *traffic*, not code. | Medium |

---

## 7. Effort estimate (standalone companion app, standalone — not microG)

Assumptions: you know Android + Kotlin/Java well, have a btmon/hci sniffing setup (developer options → Bluetooth HCI snoop log), a stock sacrificial phone for captures, and the watch already set up.

| Phase | Deliverable | Estimate (solo) | With parallel agents |
|---|---|---|---|
| 0. Tooling + captures | HCI snoop of full setup + steady state on stock phone; decode with the Lua dissector; log-tag instrumentation | 2–4 days | 1–2 days |
| 1. Transport PoC | RFCOMM connect on `5e8945b0…`/`a3c87500…`, framing, node handshake, watch shows *something* (e.g., accepts a message) | 1–3 weeks | 4–7 days |
| 2. Reconnection without GMS | Watch bonds to *your app* as host after being set up elsewhere (risk #1/#2 answered here) | 1–3 weeks (or: hard wall) | 4–10 days (or blocked) |
| 3. Notifications both ways | `/wearable/notification` + actions + dismissal | 3–6 days | 2–3 days |
| 4. Media + volume | `/wearable/media(+command)` | 2–4 days | 1–2 days |
| 5. Tethering | Channels-based proxy + availability signaling | 2–5 weeks | 1–2 weeks (high variance) |
| 6. Hardening | Reconnects, BLE fallback, watch firmware update resilience | 1 week+ | 1 week |
| **Total** | | **~2–3 months** | **~4–8 weeks** if phase 2 doesn't wall you |

A few days of agent time gets you phases 0–1 at best. Phase 2 is a binary gate: either the watch accepts a non-GMS host node (then everything downstream is grind), or it doesn't (then the project dies without watch-side changes, which you've excluded).

### Suggested agent split (when you get there)
- Agent A: traffic RE (btmon + dissector + protobuf wrangling, produces message catalog)
- Agent B: port microG PR wearable module into a standalone app skeleton (Apache-2.0; strip microG plumbing)
- Agent C: Samsung APK static analysis (setup wizard state machine, SAK/`BluetoothSecureManager`, min-GMS gates)
- Agent D: integration harness on the GrapheneOS phone (logcat tags from `repos/wearos-research/docs/logging.md`, scripted reconnect tests)

---

## 8. Recommendations

1. **Decide your real constraint.** If it's "no Google *account* / minimal telemetry on the phone" → run sandboxed Play **without an account** (optionally in a secondary profile), done in an afternoon, all 4 features work. If it's truly "zero GMS binaries" → continue below.
2. **First milestone (week 1):** phase 0+1 above — prove *your app* can hold an RFCOMM data-layer session with the watch using the microG PR code as reference. That single experiment de-risks the whole project.
3. **Reuse aggressively:** microG PR #3286/#3473 (Apache-2.0), teccheck repo, the extracted APKs in this workspace. Do not start from zero.
4. **Keep the watch stock** (your plan is right): no OEM unlock means firmware RE is unnecessary — everything you need is observable over the air and in the phone-side APKs.
5. **Set expectations for tethering:** it's the last feature to attempt and the most likely to remain broken; plan your MVP as notifications+media+volume with tethering as stretch.

---

## 9. Source index

- microG WearOS bounty: https://github.com/microg/GmsCore/issues/2843
- microG WearOS PR (closed): https://github.com/microg/GmsCore/pull/3473 · parent: https://github.com/microg/GmsCore/pull/3286 · test builds: https://github.com/samuel-asleep/GmsCore/actions
- WearOS RE research: https://github.com/teccheck/wearos-research · blog: https://teccheck.xyz/blog/wearos-p1
- GrapheneOS + Galaxy Watch (works w/ sandboxed Play): https://discuss.grapheneos.org/d/12299-grapheneos-not-letting-my-galaxy-watch-work
- GrapheneOS on microG (unsupported): https://discuss.grapheneos.org/d/8749-grapheneos-with-microg-or-somehow-with-gsf-enabled
- Gadgetbridge device support (no Galaxy Watch4+): https://gadgetbridge.org/gadgets/wearables
- Watch network proxied through phone (Android docs): https://developer.android.com/training/wearables/standalone-devices
- /e/OS users failing to pair Watch7 (microG): https://community.e.foundation/t/support-for-wearos-devices/78064
