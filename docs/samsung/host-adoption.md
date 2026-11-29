# Host adoption — integration strategy and H2 first-contact test plan (S3.1)

How OpenBridge becomes the companion host of the user's own, stock, already-set-up Galaxy Watch6 Classic
on their GrapheneOS phone, and the QA test plan for the first hardware attempt (**H2**, which decides
**gate G1** in [`PLAN.md`](../../PLAN.md)).

Documentation only. Nothing here changes code. The watch stays unmodified: every watch-side action in this
plan is a standard menu action in the watch's own Settings.

Inputs: [`transfer-channel.md`](transfer-channel.md) + [`status/S3.2-verify.md`](../../status/S3.2-verify.md) (S3.2),
[`setup-flow.md`](setup-flow.md) + [`reconnect-flow.md`](reconnect-flow.md) (S0.2),
[`../protocol/message-catalog.md`](../protocol/message-catalog.md) + [`../protocol/handshake-sequence.md`](../protocol/handshake-sequence.md) (S0.1),
[`../protocol/bt-surfaces.md`](../protocol/bt-surfaces.md) (S0.3), [`core/transport/README.md`](../../core/transport/README.md) (S1.2),
[`testserver/README.md`](../../testserver/README.md) (S1.3), [`tools/runbook.md`](../../tools/runbook.md) (S0.5),
[`repos/wearos-research/docs/logging.md`](../../repos/wearos-research/docs/logging.md).

---

## 0. How to read this document

**Labels**

| Label | Meaning |
|---|---|
| **EVIDENCE** | Backed by a cited input doc. The input's own label follows in brackets: `[VERIFIED]` = read in code, `[INFERRED]` = reasoned from code, `[UNKNOWN]` = not answerable from code. |
| **DESIGN CHOICE** | A decision made here. It can be changed without contradicting any evidence. |
| **UNKNOWN → `NAME`** | A protocol value nobody has observed yet. It becomes a named test variable with a default, so the H2 run can record or change it. |

**Citation shorthand:** `TC` = transfer-channel.md, `S32V` = status/S3.2-verify.md, `SF` = setup-flow.md,
`RF` = reconnect-flow.md, `MC` = message-catalog.md, `HS` = handshake-sequence.md, `BTS` = bt-surfaces.md,
`TR` = core/transport/README.md, `TS` = testserver/README.md, `RB` = tools/runbook.md, `LOG` = wearos-research
logging.md. Source-code anchors (`WM:`, `WP3+:`…) are quoted from those docs; this doc does not re-audit them.

**Code facts read for this doc** (all in this workspace; cited as file paths): handshake defaults in
`core/transport/src/main/kotlin/org/openbridge/transport/TransportConfig.kt` and
`core/datalayer/src/main/kotlin/org/openbridge/datalayer/session/{HandshakeConfig,NodeIdentity}.kt`; RFCOMM
retry policy in `core/transport-bt/src/main/kotlin/org/openbridge/transport/bt/RfcommClient.kt`.

---

## 1. Integration approaches

### 1.1 What every approach has to deliver

Whatever the route, the end state is the same (RF §6, R1–R5):

1. The phone holds a BR/EDR bond with the watch. **EVIDENCE** [VERIFIED phone side] (RF §6 R1; HS §1 P0).
2. The watch is provisioned: its SDP lists the data-layer UUID `5e8945b0-9525-11e3-a5e2-0800200c9a66` and no
   SAK UUIDs. **EVIDENCE** [VERIFIED predicate / INFERRED watch behaviour] (RF §2.2; SF §6.3; BTS §3.3).
3. Our app opens the RFCOMM data-layer link as client and passes the watch's data-layer handshake in the place
   GMS normally holds. **EVIDENCE** [VERIFIED that GMS owns this on stock / UNKNOWN what the watch checks]
   (RF §5, R4; SF §1 item 5; BTS §1 #1).
4. No stock Samsung/Google companion component on the phone acts on the same watch. **EVIDENCE** [VERIFIED]
   (RF §6 R5: GW and the plugin call `removeBond` on several paths).

Items 1, 2 and 4 are achievable with public APIs. Item 3 holds the decisive unknown, the same one for every
approach: **what the watch requires from the phone before it serves a data-layer session** (S0.2 Q1, S3.2 Q5).

### 1.2 The approaches

**(A) Direct connect after the watch's own Transfer watch flow.**
The user starts *Settings → General → Transfer watch* on the watch. The watch leaves its old phone and waits
for a new one. OpenBridge bonds with it (`createBond()`), probes SDP and opens the data layer.

- Watch-initiated transfer is the standard non-Samsung route. On a non-Samsung phone, GW itself can only tell
  the user to "go to Settings > General and tap Transfer watch" (TC §1 item 2, §4.1). **EVIDENCE** [VERIFIED phone side;
  menu path INFERRED from the GW string, TC §1 item 3].
- After Transfer watch, the watch is expected to advertise `PHONE_SWITCHING_MODE` (purpose/DeviceMode 5).
  The stock phone then bonds with a plain `createBond()` (TC §5 phases E–F; TC §7). **EVIDENCE** [createBond VERIFIED;
  watch advertising mode 5 INFERRED; how a non-Samsung phone enters this phase is not traced in code, S32V §3(c)].
- A fresh bond via Transfer watch satisfies R1 for a *new* phone address. Bond-loss recovery does not apply
  to non-Samsung phones (RF §6.1(c)). **EVIDENCE** [VERIFIED].
- **Main risk:** in the stock flow, phase G (plugin OOBE, Google `PhoneSwitchingSetupStep`) completes the
  transfer through GMS `putConfig` and needs a **matching Google account** (stream value −2 ⇒ `ACCOUNTS_MISMATCH`)
  (TC §5 phase G, §6; S3.2 summary item 8). Whether the *watch* will serve a plain data-layer session before or
  without that step is UNKNOWN. That is what H2 measures. **EVIDENCE** [VERIFIED phone/plugin; watch side UNKNOWN].
- **Second risk:** the SDK's `SetupEngine.abort()` defaults to `resetWatch=true`, and S3.2 warns that a stalled
  adoption "may leave the watch mid-switch and self-reset" (TC §5.2; SF §7.4; S3.2 Q6). **EVIDENCE** [VERIFIED SDK default;
  watch behaviour INFERRED].

**(B) Assisted: OpenBridge also drives the phone side of the transfer channel before connecting.**
Same as (A), plus a GATT pre-step: connect to service `eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6`, characteristic
`2fb6a5aa-1219-4129-bc97-dd4df70613cd`, and send the single non-Samsung `msg_popup_request` (TLV type 12).

- All of it uses public `BluetoothGatt` client APIs and needs only `BLUETOOTH_CONNECT` (+ `BLUETOOTH_SCAN`)
  (TC §1 item 4, §7). **EVIDENCE** [VERIFIED].
- On a non-Samsung phone the channel **cannot start a transfer**. It sends one plaintext
  `msg_popup_request{category: DEPEND_ON_WATCH_STATUS=2}`. The watch answers `msg_popup_response{result, category}`,
  and the user then acts on the watch (TC §1 item 2, §4.1, §5 phase D; S32V §5). **EVIDENCE** [VERIFIED phone side].
- What (B) adds over (A): (i) a classification, "transfer or reset possible" vs "reset only" (`category==0`),
  *before* the user touches the watch; (ii) a watch-side popup that may lead the user straight to the transfer
  screen (popup content UNKNOWN, TC §6). It does **not** remove the phase-G risk of (A).
- Constraints: open GATT only if the watch advertises DeviceMode **3 or 4** (TC §1 item 3, §5 phase B). For other
  modes GW's default handler writes a raw, unframed `0x01` (`RESET_VALUE`). OpenBridge must never write that byte
  (S32V §6 item 1). **EVIDENCE** [VERIFIED]. The watch may reply with TLV type 2 or 12 (UNKNOWN, S32V §6 item 2),
  so our parser accepts both.

**(A′) Same-phone one-time provisioning, then direct connect over the existing bond.** *(Fallback, user decision.)*
Provision the watch once from *this* GrapheneOS phone with the stock stack present (e.g. sandboxed Google Play
in a profile), then remove the stock apps and connect with OpenBridge over the bond that remains (RF §6.1(a)).
**EVIDENCE** [INFERRED, untested]. It conflicts with the project's zero-GMS goal during setup. Whether a bond made
in one profile is usable from the owner profile is UNKNOWN (RF §6.1(a); S0.2 Q4). The decisive data-layer
unknown (item 3) is the same as for (A).

**(C) Reimplement full first-time provisioning.**
Factory-reset the watch and run the whole Google SDK OOBE from OpenBridge: `WATCH_CONNECTION`, account and
`FACTORY_RESET_PROTECTION` steps, app install and so on, all over the data layer (SF §3, §3.2 P1–P4; StepType list).
**EVIDENCE** [VERIFIED step list; payloads UNKNOWN, SF §4 row 8]. Many of these steps ride on GMS and Google
accounts (SF §5.2 P5). It also wipes the watch. **Not pursued.**

### 1.3 Comparison

| | (A) Direct | (B) Assisted | (A′) Same-phone provisioning | (C) Full provisioning |
|---|---|---|---|---|
| Watch data | Kept by design; at risk if phase G stalls (TC §6; S3.2 Q6) | Same as A | Kept until the one-time setup; that setup itself is a normal stock provisioning | **Wiped** (factory reset) |
| New code beyond the transport | none (scan, `createBond`, SDP probe exist or are trivial) | + GATT client and TLV framer (~1 small class) | none | very large: OOBE emulation |
| Phone APIs | public (TC §7) | public (TC §7) | public, plus stock apps once | public |
| Needs GMS or a Google account on the phone | not by us; the *watch* may expect phase G (UNKNOWN) | same as A | yes, once | yes, for several steps (SF §5.2) |
| Safety exposure | user picks the wrong option on a watch screen | + GATT write path (`0x01` hazard, S32V §6) | low | total (reset is the starting point) |
| What H2 learns | the decisive unknown (item 3) | item 3 + popup classification (S3.2 Q1/Q2) | item 3 for a same-phone bond | n/a |

### 1.4 Recommendation and fallback order — DESIGN CHOICE

1. **H2 runs (A).** It has the fewest moving parts, uses only standard watch menus and plain bonding, and goes
   straight at the decisive unknown.
2. **(B)'s popup exchange is an optional, separately gated step inside H2** (§3, step 2). Run it only if the
   build contains the transfer-channel probe and the advert shows DeviceMode 3/4. Its result is diagnostic; the
   rest of the test does not depend on it.
3. If (A) fails because the watch never reaches a bondable phone-switching state, retry with (B) driving the
   popup (step 2 mandatory).
4. If (A)/(B) bond but the watch withholds the data layer pending a Google-account-matched setup (§4 branch b2),
   the next candidate is (A′). It is the **user's decision** because of the temporary-GMS trade-off.
5. (C) is not on the path. If (A), (B) and (A′) are all blocked, G1 = NO and the project stops per PLAN.md
   ("no watch-side changes").

### 1.5 What S0.2's "China edition" finding means here

S0.2 found that Galaxy Wearable classifies a GMS-less non-Samsung phone as **China edition**. That skips the
min-GMS gate but fails the post-bond region XOR check, which removes the bond (SF §1 items 1–3; §5.1 G1–G5).
**EVIDENCE** [VERIFIED].

- **All of that is phone-side logic in Samsung's wizard.** OpenBridge never runs that wizard, so G1–G9 and P1–P2
  do not apply. Requirement R5 also keeps GW and the plugin off the test phone (§3.1 PC-5). **DESIGN CHOICE**
  backed by EVIDENCE [VERIFIED: the gates live in `WM:`/`WP:` code, SF §5].
- The only question left is **what the watch expects**. Per approach:
  - **(A)/(B):** the watch never sees the phone's "China edition" flag. Nothing in the transfer channel carries it:
    the non-Samsung popup request has only `category` (TC §4.1), and the `is_china` field exists only in the
    watch's Samsung-path `msg_status_response` (TC §4.2). What the watch *can* observe is (i) whatever our
    `Connect` says (§2, §3 step 7) and (ii) that no Google-account-matched phase G happens (TC §5 phase G).
    **EVIDENCE** [VERIFIED phone side] / watch interpretation UNKNOWN.
  - **(A′):** if sandboxed Play is present during the one-time setup, the phone is *not* China edition for that
    run (SF §5.1 G2 tests GMS presence), so the global path runs. **EVIDENCE** [VERIFIED predicate; INFERRED outcome].
  - **(C):** a global watch would run Google steps, not China ones (`CHINA_PERSISTENT_SERVICE`, China TnC are
    phone-chosen, SF §3.2 P0/P5). Moot, since (C) is not pursued.
- The watch publishes a China region UUID `1E4D4A34-…` only if it is a China model (INFERRED, SF §5.1 G3). H2
  records the watch's SDP list anyway (§3 step 5), which settles that.

---

## 2. Node identity

The phone node presents itself in `Connect` (fields `id`, `name`, `peerAndroidId`, `networkId`, TR "Session
behaviour" 1; proto in `core/transport/src/main/proto/wearable.proto`). The node ID also keys the sync table
(MC §5.2–5.3). **EVIDENCE** [VERIFIED]. Its format, and whether the watch accepts a new one, are UNKNOWN and
"critical for gate G1" (MC §5.4).

### 2.1 Options

| | Option 1 — fresh random ID (default) | Option 2 — format derived from the user's own stock capture |
|---|---|---|
| What | A new random ID generated on first run and persisted | Same generator, but length/alphabet (and if needed casing) are set to match what the user's own stock phone sent to the watch |
| How to obtain | Already implemented: `NodeIds.random()` → 8 lowercase hex chars, stored once in prefs `cw_node` / key `node_id` (`NodeIdentity.kt`, `NodeIdentityStore`) | From an H1 capture of the user's own stock session (RB §F scenario 01 or 02): decode the phone's `Connect` on the data-layer DLCI (RB §E2–E4) and read `Connect.id` and `Connect.networkId`. `dumpsys-wearable.txt` (RB §D step 4) may also list node IDs |
| Matches a phone that is new to the watch | yes: after Transfer watch the watch expects a *new* phone (TC §5) | yes |
| Risk | The 8-hex format is a guess (`NodeIds.DEFAULT_HEX_LENGTH` comment: "stock format is UNKNOWN") | Needs H1 first; capture data is personal (RB privacy note) |
| Label | DESIGN CHOICE (format) / EVIDENCE that the code exists | EVIDENCE once H1 exists |

**Reusing the old phone's exact node ID** is technically possible (`NodeIdentity` accepts any hex string and the
debug UI can save it; `NodeIdentity.kt` doc comment). After a Transfer, however, the watch is moving to a new
phone, so the old phone's ID is unlikely to be what it expects. That ID is also live on the old phone, which must
then stay off. It belongs to (A′)-style "same host" questions, not to the first H2 run. **DESIGN CHOICE:** not
used in H2 run 1; kept as variant `NODE_ID_SOURCE=reuse_own_stock` for a later run if §4 points at identity.

### 2.2 Recommendation — DESIGN CHOICE

- **H2 run 1:** Option 1. If an H1 capture exists before H2, apply Option 2's *format only* (length and alphabet;
  still a fresh random value).
- The node ID stays stable across app restarts and H2 re-runs (`NodeIdentityStore.load` persists it). Never
  regenerate it between the bond and the session within one run. A changed ID would confound the result.
- `peerAndroidId` stays `0`. A GMS-less phone has no GSF check-in ID (`NodeIdentity.NO_ANDROID_ID` comment). If
  §4 points at identity, `PEER_ANDROID_ID` is a sweep variable.

### 2.3 Identity variables to make configurable for H2

All of these exist as fields today (`NodeIdentity`, `HandshakeConfig`); S1.4's debug UI must expose them before H2
(precondition PC-5).

| Variable | Default | Source of default | Status |
|---|---|---|---|
| `NODE_ID_SOURCE` | `random` | DESIGN CHOICE | `random` \| `random_format_from_capture` \| `reuse_own_stock` |
| `NODE_ID` | 8 lowercase hex, random, persisted | `NodeIds.DEFAULT_HEX_LENGTH = 8` | UNKNOWN format (MC §5.4) |
| `NODE_ID_HEX_LEN` | 8 | same | UNKNOWN |
| `NODE_NAME` | `"OpenBridge"` | `NodeIdentity.DEFAULT_NAME` | DESIGN CHOICE (stock likely sends the phone model; UNKNOWN) |
| `PEER_ANDROID_ID` | `0` | `NodeIdentity.NO_ANDROID_ID` | UNKNOWN whether checked |
| `NETWORK_ID` | `null` → equals `NODE_ID` | `NodeIdentity.effectiveNetworkId`; `microgConnect(networkId = nodeId)` | UNKNOWN |
| `SEQ_ID_START` | `0` for every node (fresh install) | `SessionManager(seqIds = { 0L })` | UNKNOWN whether the watch accepts it (MC §5.3) |

---

## 3. H2 test plan — "first contact"

**Objective:** with the stock watch moved to the GrapheneOS phone through the watch's own Transfer watch flow,
establish whether OpenBridge can open and hold a data-layer session. **Output:** a capture set in
`captures/<YYYY-MM-DD>_h2-first-contact[_rNN]/` (RB §G naming), the completed step log (§3.6), and a G1 verdict
via §4.

**Executor:** the user (hands on watch + phone). **Duration:** about 45 min, plus capture pulling.

### 3.1 Preconditions

| ID | Precondition | How to check | Basis |
|---|---|---|---|
| PC-1 | **Backup done and re-provisioning accepted.** Watch data backed up from the current stock phone (Samsung backup / Smart Switch). The user accepts that a stalled transfer *might* leave the watch needing a reset. | User confirms in notes | TC §6 retention is INFERRED on the watch side; TC §5.2 and S3.2 Q6 warn about self-reset. See SR-4 |
| PC-2 | Watch provisioned, worn, battery ≥ 50 %, currently connected to its stock phone; watch software version recorded (Settings → About watch) | Photo of the About screen | RF §6 R1; H5 needs the version |
| PC-3 | Watch Wi-Fi: OFF unless watch logcat over Wi-Fi ADB is wanted (PC-8). LTE off. | Watch quick panel | RB §A5 (traffic must use BT) |
| PC-4 | Old stock phone at hand, Bluetooth ON until step 3, then OFF (SR-6). | — | DESIGN CHOICE: avoids a competing host |
| PC-5 | GrapheneOS phone: OpenBridge debug build installed; `BLUETOOTH_SCAN` + `BLUETOOTH_CONNECT` granted; **no** Galaxy Wearable / Watch6 plugin / Google companion app installed; the watch **not** in the bonded list. The S1.4 debug UI exposes every variable in §2.3 and §3.4. | Settings → Apps; Settings → Connected devices | R5 (RF §6); TC §7 permissions |
| PC-6 | **Fake-watch preflight passed** with the exact identity/handshake config used below: `testserver --scenario hello` (exit 0), then `--scenario reconnect-drop` (exit 0), over `adb reverse tcp:5601 tcp:5601` and the app's DEV-TCP transport (removed from the app on 2026-11-29; the preflight now stands on the testserver's own scenarios and the `core/datalayer` tests). Keep the session CSV. | testserver exit code; TS "Scenarios" | TS; PLAN S1.4. Proves the build and config, not watch compatibility |
| PC-7 | Phone capture armed: Developer options → Bluetooth HCI snoop log = **Enabled** (full), BT toggled off/on afterwards; `tools/setup-tags.sh h2-first-contact` streaming logcat **unfiltered** in terminal A; `tools/mark.sh` ready in terminal B. | RB §A2, §C, `capinfos` after the run (RB §D2) | RB. The Wear tags (LOG) are GMS tags and log nothing on a GMS-less phone; the phone-side value is HCI + our own app log |
| PC-8 | *(Optional, recommended)* Watch logcat: on the watch enable Developer options → ADB debugging (+ debug over Wi-Fi, which needs watch Wi-Fi on; note the PC-3 deviation in notes). Then on the watch: `for t in $(sed -e 's/#.*//' -e '/^ *$/d' tools/wear-tags.txt); do adb -s <watch> shell setprop log.tag.$t V; done` and stream `adb -s <watch> logcat -v threadtime -v UTC -v usec > watch-logcat.log`. | `adb devices` lists the watch | LOG tag list; RB §B mechanism. These are stock settings, not modifications. DESIGN CHOICE: this is the main source for §4 (a)/(b) |
| PC-9 | Clocks: phone and host on network time (RB §A4); the watch syncs time from its phone, so record the watch's displayed time against a marker at the start. | — | RB §A4 |
| PC-10 | If H1 captures exist: copy observed stock values into §2.3/§3.4 variables before starting and note which ones changed. | — | DESIGN CHOICE |

### 3.2 Safety rules (apply to every step)

| Rule | Statement | Basis |
|---|---|---|
| **SR-1** | Open a GATT session to `eed6d5cc…` **only** when the advert shows DeviceMode **3 or 4**. Any other mode: skip step 2. The app enforces this in code; the tester double-checks the displayed mode. | TC §1 item 3, §5 phase B; S32V §6 item 1 |
| **SR-2** | **Never write the raw legacy byte `0x01`**, or any unframed byte, to `2fb6a5aa…`. The only permitted write is the one 73-byte TLV frame in step 2 (type `0x0C`). Never send `msg_mode_change_request` (any category; category 0 = `RESET`), `msg_popup_request` with category 0/1, or any Samsung-path message (TC §4.2). | S32V §6 item 1; TC §4.1–4.2, §8 |
| **SR-3** | **Never choose a Reset option**, on any watch screen, at any step. If a watch screen offers only Reset, or its confirm button would erase/reset the watch, press Back/Cancel and **ABORT** (§3.5). | Brief; TC §4.1 (`RESET_ONLY` popup), SF §7.4 (`ModeChange.RESET` = factory reset) |
| **SR-4** | **Data retention is not guaranteed by evidence.** TC §6 says (verbatim): "Does the transfer keep the watch's data (no factory reset)? — **Yes, by design** — `isPhoneSwitching=true` engine adds only eSIM + DataSync, no wipe; strings promise 'keep your apps, watch faces' (`WPstr tips_and_user_manual_transfer_watch_without_reset_desc`). — VERIFIED(phone)/INFERRED(watch retention)". TC §5.2 adds that `SetupEngine.abort()` defaults to `resetWatch=true` ("Whether the watch actually wipes is **INFERRED**"), and S3.2 Q6 says "test only when a re-provision is acceptable". So: run H2 only with PC-1 satisfied. Treat "data kept" as an H2 *observation* (step 9), not a premise. | TC §6, §5.2; status/S3.2.md Q6 |
| **SR-5** | No LE bond during step 2. GW's mode-change session is bond-less (TC §2.1). If a pairing dialog appears during step 2, cancel it and record it (S32V §3(a) lists this as UNKNOWN). | TC §2.1; S32V §3 |
| **SR-6** | After step 3 starts, the old phone's Bluetooth stays OFF until H2 ends. Do not uninstall anything on it (it is the rollback host, §3.7). | DESIGN CHOICE |
| **SR-7** | Bounded retries: at most `N_SESSION_ATTEMPTS` (3) consecutive data-layer attempts per configuration, and at most 2 configurations per sitting. No tight reconnect loops; the stock plugin itself enters error protection at ≥ 5 restarts/min (RF §7). | RF §7; DESIGN CHOICE |
| **SR-8** | Captures contain personal data. Keep them local (`captures/` only). | RB privacy note; captures/README.md |

### 3.3 Timeouts and named variables (non-handshake)

| Variable | Default | Basis |
|---|---|---|
| `T_SCAN` | 30 s | GW device-list scan 30 s (RF §7) |
| `T_GATT_CONNECT` / `T_GATT_EXCHANGE` | 10 s / 10 s; ≤ 2 GATT reconnects | TC §2 table |
| `T_MODE5` | 50 s | GW MODE_CHANGE scan for mode 5 (TC §5 phase F) |
| `T_BOND` | 60 s | DESIGN CHOICE (a human confirms a passkey; GW's 10 s non-SAK pairing watchdog, SF §9, is too short for a manual run) |
| `T_UUID_AFTER_BOND` / `T_SDP` | 3 s / 10 s | GW waits ≤ 3 s for `ACTION_UUID` after bonding (SF §3.1 W4); `SetupModeManager` SDP timeout 10 s (RF §7) |
| `RFCOMM_UUID` | `5e8945b0-9525-11e3-a5e2-0800200c9a66` | BTS §1 #1; HS §2.1 step 1 recommendation; `WearUuids.DATA_LAYER` |
| `RFCOMM_SECURE` / `RFCOMM_INSECURE_FALLBACK` | secure / off | `RfcommConnectPolicy(insecureFallback = false)`; a bond exists |
| `RFCOMM_ATTEMPTS` / backoff | 3 / 500 ms doubling, cap 4 s | `RfcommConnectPolicy` defaults |
| `N_SESSION_ATTEMPTS` | 3 (override `ReconnectPolicy.maxAttempts`, default `null` = forever) | DESIGN CHOICE (SR-7) |
| `T_SOAK` | 300 s | DESIGN CHOICE |
| `T_FAST_DROP` | 2 s | DESIGN CHOICE (§4 discriminator) |
| `GATT_REPLY_TYPES` | accept TLV type 2 **and** 12 | S32V §6 item 2 |
| `OB_LOG` | the app's in-app log + frame log export (`RawFrameTap`, `SessionManager` frame listener) | App code; a dedicated logcat tag is not defined yet (S1.4) |

### 3.4 Handshake field values (step 7) — exact defaults

Everything below is the current core/transport + core/datalayer default. Every field can be overridden through
`HandshakeConfig` / `NodeIdentity` (TR "API"; `HandshakeConfig.kt` doc: "every field can be overridden for the H2
experiments").

**Our `Connect` (phone → watch, sent first because the phone role sends first, TR `ConnectionRole`):**

| Proto field (#) | Variable | Default | Origin | Status |
|---|---|---|---|---|
| `id` (1) | `NODE_ID` | random 8 lowercase hex, persisted | `NodeIdentity.nodeId` | UNKNOWN format (§2) |
| `name` (2) | `NODE_NAME` | `"OpenBridge"` | `NodeIdentity.DEFAULT_NAME` | DESIGN CHOICE |
| `peerAndroidId` (3) | `PEER_ANDROID_ID` | `0` | `NodeIdentity.NO_ANDROID_ID`; `microgConnect` default | UNKNOWN |
| `unknown4` (4) | `CONNECT_UNKNOWN4` | `3` | `TransportConfig.microgConnect` ("2015-era values") | UNKNOWN meaning (TR "Not yet verified") |
| `peerVersion` (5) | `CONNECT_PEER_VERSION` | `1` | `microgConnect` | UNKNOWN |
| `peerMinimumVersion` (6) | `CONNECT_PEER_MIN_VERSION` | **unset** (`null`) | `microgConnect` leaves it unset; `HandshakeConfig` inherits that | UNKNOWN. Note: the fake watch sends `0` (TS "What the watch does") |
| `networkId` (7) | `NETWORK_ID` | = `NODE_ID` | `microgConnect(networkId = nodeId)` | UNKNOWN |

**Session behaviour around it:**

| Variable | Default | Origin |
|---|---|---|
| `SEND_CONNECT_FIRST` | `true` | `ConnectionRole.PHONE.sendsConnectFirst`; HS §2.1 steps 4–5 (order UNKNOWN) |
| `SEND_SYNC_START` | `true` (after the watch's `Connect`) | `TransportConfig.sendSyncStart` |
| `SYNC_START_VERSION` | `2` | `TransportConfig.syncStartVersion`; MC §5.2 [VERIFIED in PR] |
| `SYNC_RECEIVED_SEQ_ID` | `-1` | TR "Session behaviour" 2 |
| `CLOUD_SEQ_ID` | `1` (entry `"cloud"=1`) | `TransportConfig.cloudSeqId`; MC §5.2 (meaning UNKNOWN) |
| sync table | `["cloud"=1, <NODE_ID>=0, <watch node>=0]` | TR; `SEQ_ID_START` (§2.3) |
| `FRAME_ENVELOPE` | `[u32 BE len][MessagePiece{data=RootMessage, digest=SHA-1 b64url, thisPiece=1, totalPieces=1}]` | TR "Wire format (L1)". **Not configurable today**; MC §3.1 F9 says bare RootMessage. A mismatch shows up as a §4(a) signature and needs a code change |
| `MAX_OUTBOUND_PIECE` | `null` (no splitting) | `TransportConfig.maxOutboundPieceSize` |
| `HEARTBEAT_AFTER_RPC` | `true` (empty `Heartbeat` after every inbound RPC) | microG behaviour (TR) |
| `HEARTBEAT_INTERVAL` / `PEER_TIMEOUT` | off / off | TR (interval UNKNOWN) |
| `HANDSHAKE_TIMEOUT` | 30 000 ms | `HandshakeConfig.handshakeTimeoutMillis` |
| `RPC_GENERATION` | `1` | `TransportConfig.rpcGeneration`, used when a connection has no `TransportConfig.rpcSequence`. The app gives every session a `PersistedRpcSequence`: the generation is a stored counter per process start and the ids count from 1 per process, as a stock node does (MC §6.1). The Developer field changes nothing on the phone-to-watch link. |

### 3.5 Test steps

Each step: action → observables → PASS / FAIL. Write a marker before each step:
`tools/mark.sh "H2 S<n> <short label>"`. **ABORT** conditions are global and listed at the end of this section.

---

**Step 0 — Baseline.**
Action: photograph the watch home screen, About watch, and the old phone's Galaxy Wearable showing "Connected".
List the watch's apps and watch faces (for the step-9 retention check).
PASS: recorded. (No FAIL.)

---

**Step 1 — Scan and parse the advertisement.**
Action: OpenBridge → Scan (filter: manufacturer ID 0x0075 and 0x7500, `SCAN_MODE_LOW_LATENCY`; BTS §3.1). Wait ≤ `T_SCAN`.

| Observable | Expected | Basis |
|---|---|---|
| App scan list | a device with category **33** (watch), 2-byte device ID, **DeviceMode ∈ {2,3,4}**, BR/EDR address if the assoc flag bit3 is set | BTS §3.2(a); RF §2.1; TC §5 phase A [INFERRED watch] |
| HCI | `HCI_LE_Advertising_Report` / `LE_Extended_Advertising_Report` events containing AD type `0xFF`, company `75 00` | BTS §3.1 |
| Watch screen | unchanged | — |

PASS: watch found, category 33, mode recorded. Note the mode: it answers S3.2 Q1 / BTS Q4.
FAIL: not found within `T_SCAN` (move closer, rescan once; then FAIL), or parsed as legacy `WatchMFFormat`.
Record the raw scan record hex in both cases.
**ABORT** if DeviceMode = 1 (SETUP): the watch is unprovisioned.

---

**Step 2 — (Optional, approach B) Transfer-channel popup exchange.**
Run only if (i) the build includes the transfer-channel probe and (ii) step 1 showed DeviceMode **3 or 4** (SR-1).
Otherwise record "skipped" and go to step 3.

Action: probe → `connectGatt(TRANSPORT_LE, autoConnect=false)` → `requestMtu(512)` → `discoverServices()` → find
`eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6` / `2fb6a5aa-1219-4129-bc97-dd4df70613cd` → write CCCD `01 00` → write **one**
frame with `WRITE_TYPE_NO_RESPONSE` (TC §2, §2.1, §3):

```
0c 00 00 00 44  {"msgId":"msg_popup_request","sender":"phone","data":{"category":2}}
^type 12  ^len 68 (u32 BE)           68 bytes UTF-8 JSON  → 73 bytes total, one chunk (≤ 500)
```

The fields and values are EVIDENCE [VERIFIED, TC §4.1, BTS §2.1]. The key order (`msgId, sender, data`) follows
GW's insertion order in `buildRequestPopUpData` (TC §4.1 cites `:192-205`); byte-exactness against a real GW
capture is UNKNOWN.

| Observable | Expected | Basis |
|---|---|---|
| HCI / ATT | `LE Connection Complete`; ATT MTU exchange (512); primary service discovery listing `eed6d5cc…`; ATT Write Request on the CCCD handle `01 00`; one ATT **Write Command** (73 B) on the `2fb6a5aa…` handle; then ATT **Handle Value Notification(s)** from the watch | TC §2 |
| App log | reassembled reply frame: type (2 or 12, `GATT_REPLY_TYPES`), JSON `msg_popup_response{result, category}` | TC §4.1; S32V §6 item 2 |
| Watch screen | a popup (content UNKNOWN, TC §6): photograph it | S3.2 Q2 |
| Timing | connect ≤ `T_GATT_CONNECT`, reply ≤ `T_GATT_EXCHANGE` | TC §2 |

Tester action on the watch popup: if it offers **Transfer watch** (or equivalent), choose it and continue at step 3
with the watch already on the transfer screen. If it offers only Reset → SR-3 → ABORT. If unclear, press Back.

PASS: reply parsed; `result=true`; `category≠0` (transfer-or-reset possible). Record category.
FAIL (non-blocking, continue to step 3 manually): no service `eed6d5cc…` (`UUID_NOT_FOUND`, TC §5.1), no reply in
`T_GATT_EXCHANGE`, `result=false` (`POPUP_FAIL`).
**ABORT:** `category==0` (RESET_ONLY: the watch says transfer is not possible); any LE pairing dialog that cannot
be cancelled (SR-5).
After the step: disconnect GATT; confirm the watch is **not** in the phone's bonded list (TC §2.1: the session is
bond-less).

---

**Step 3 — Start Transfer watch on the watch.**
Action: on the watch, *Settings → General → Transfer watch* (path INFERRED, TC §1 item 3; screenshot the real path,
S3.2 Q3). Follow the on-screen prompts that move the watch to a new phone. Photograph every screen. Never choose
Reset (SR-3). Once the watch says it is waiting for a new phone, switch the old phone's Bluetooth OFF (SR-6).

| Observable | Expected | Basis |
|---|---|---|
| App scan (keep scanning) | same device advertising **DeviceMode 5** (`PHONE_SWITCHING_MODE`) within `T_MODE5` | TC §5 phase E [INFERRED watch]; RF §2.1 |
| Watch screen | a "connect to new phone" state (exact text UNKNOWN, TC §6) | TC §6 |
| Watch logcat (PC-8) | activity under `Wear_ConnectionMgr`, `WearableService`, `Wear_PlaySetup` (exact lines UNKNOWN) | LOG |

PASS: mode 5 observed. FAIL: mode 5 not seen within `T_MODE5` (record the modes seen). Then, if step 2 was skipped
and SR-1 allows it, the fallback is to run step 2 and retry step 3 once (§1.4 item 3).
**ABORT:** DeviceMode 1 appears (watch went to setup mode = reset), or the watch shows an erase/reset confirmation.

---

**Step 4 — Bond (`createBond`).**
Action: OpenBridge → Bond, on the BR/EDR address (advert BR address if present, else the scanned address; record
which, BTS Q7). Confirm the numeric comparison on **both** devices only if the numbers match.

| Observable | Expected | Basis |
|---|---|---|
| Phone UI | the GrapheneOS system pairing dialog (no vendor UI on non-Samsung phones) | SF §3.1 W3 |
| Broadcasts (app log) | `ACTION_BOND_STATE_CHANGED` BONDING → **BONDED** | SF §3.1 W4 |
| HCI (BR/EDR) | `Create_Connection` → `Connection_Complete` (status 0x00) → `IO_Capability_Request/Response` → `User_Confirmation_Request` → `Simple_Pairing_Complete` (0x00) → `Link_Key_Notification` → `Authentication_Complete` (0x00) → `Encryption_Change` (on) | Standard SSP; TC §5 phase F "normal SSP" |
| Watch screen | passkey; then a progress/"connecting" screen (UNKNOWN) | — |

PASS: BONDED within `T_BOND`, link key notified. Record whether HFP auto-connects (BTS Q6).
FAIL: bond rejected (`Simple_Pairing_Complete` ≠ 0x00, `Authentication_Complete` 0x05), timeout, or the bond
drops by itself within 60 s (record the HCI `Disconnection_Complete` reason).

---

**Step 5 — SDP probe for the data layer.**
Action: OpenBridge → `fetchUuidsWithSdp()` (also log the UUIDs from the bonding-time `ACTION_UUID`, within
`T_UUID_AFTER_BOND`). Wait ≤ `T_SDP`; up to 3 probes 10 s apart.

| SDP result | Classification | Action | Basis |
|---|---|---|---|
| `5e8945b0…` present, SAK `0aa62597…`/`0bb62597…` absent | provisioned / auto-connection | → step 6 | RF §2.2 (`isAutoConnectionMode`); BTS §3.3 |
| SAK present **and** `5e8945b0…` absent | **setup mode = the watch was reset** | **ABORT** | RF §2.2 / §4.3 (`ConnectionUtil.isSetupModeUUIDStatus`) |
| neither present | not ready (perhaps waits for phase G; UNKNOWN) | record; try step 6 once anyway, then go to §4 branch "pre-session" | DESIGN CHOICE |

Also record: China UUID `1E4D4A34-…` (SF §5.1 G3), `a3c87500-…` (BTS Q1), HFP `0000111e-…`, Flow/Flow15 UUIDs (RB §E2).
HCI: L2CAP connection on PSM `0x0001`; SDP `ServiceSearchAttributeRequest/Response` (RB §E2 filter:
`tshark -Y btsdp`).
PASS: `5e8945b0…` present. FAIL: absent after 3 probes.

---

**Step 6 — RFCOMM connect.**
Action: OpenBridge → Connect (REAL transport): `createRfcommSocketToServiceRecord(RFCOMM_UUID)` (secure), with the
`RfcommConnectPolicy` defaults (§3.3). The phone is the client and the watch the server (BTS §1 #1; HS §2.1 step 1).

| Observable | Expected | Basis |
|---|---|---|
| HCI | SDP lookup for `5e8945b0…` (channel N); L2CAP connect on PSM `0x0003`; RFCOMM `SABM`/`UA` on DLCI 0; `PN`; `SABM`/`UA` on DLCI 2N(+d); `MSC` exchange | RB §E2 (DLCI = channel × 2 + direction bit) |
| App | `SessionState.Connecting(phase=LINK)` → `Connecting(phase=HANDSHAKE)`; log "Link open to …; sent Connect as node <NODE_ID>" | `SessionState.kt`; `SessionManager.kt` |

PASS: socket connected. Record channel N and DLCI.
FAIL: `RfcommConnectException` after `RFCOMM_ATTEMPTS`; record each attempt's message, and from HCI whether the
watch answered `DM` (refused), SDP had no record, or the ACL dropped. → §4 branch "pre-session".

---

**Step 7 — Hello / Connect handshake.**
Action: automatic once the link is open. The app sends our `Connect` (§3.4), waits ≤ `HANDSHAKE_TIMEOUT` for the
watch's `Connect`, then sends `SyncStart`. `tools/mark.sh "H2 S7 link open"`.

| Observable | Expected | Basis |
|---|---|---|
| App frame log | **TX #1**: our framed `Connect` (hex; decode matches §3.4). **RX**: the watch's `Connect` (record *every* field: `id`, `name`, `peerAndroidId`, `unknown4`, `peerVersion`, `peerMinimumVersion`, `networkId`). **TX**: our `SyncStart`. **RX**: the watch's `SyncStart` (if any; HS §2 step 8 UNKNOWN) | TR "Session behaviour"; HS §2 |
| App state | `Connected(peerNodeId=<watch id>)`; log "Handshake complete with node …" | `SessionManager.kt` |
| `onProtocolError` | none. Any `MALFORMED_PIECE`, `MALFORMED_MESSAGE`, `INCOMPLETE_MESSAGE`, `DIGEST_MISMATCH`, `OVERSIZED_FRAME`, or `FramingException` is a §4(a) signature | TR "Error policy" |
| HCI | RFCOMM UIH frames on the data DLCI in both directions; the first 4 payload bytes of each message are a BE length (RB §E2) | RB §E2–E3 (decode with the Wear dissector) |
| Watch logcat (PC-8) | lines under `Wear_Transport`, `WearableBluetooth`, `WearIoStream`, `Wear_TransportWriter`, `Wear_ConnectionMgr`, `WearableService`, `Wear_AccountMatching`, `Wear_PlaySetup` (exact strings UNKNOWN; capture all) | LOG |
| Watch screen | photograph at +5 s, +30 s | — |

PASS: the watch's `Connect` received and decoded, state `Connected`, no protocol errors.
FAIL: no watch `Connect` within `HANDSHAKE_TIMEOUT`; watch closes the link (RFCOMM `DISC`, HCI `Disconnection_Complete`
reason recorded); undecodable frames. → §4.

---

**Step 8 — Soak and observe what the watch asks for.**
Action: keep the session up for `T_SOAK` with no user action. Then post one test notification on the phone
(`adb shell cmd notification post -t 'OpenBridge H2' obh2 'H2-PING'`, RB §F scenario 04 style) only to see whether
any RPC appears. Feature behaviour is H3's job; no PASS criterion depends on it.

| Observable | Record |
|---|---|
| App: `onRpcRequest` / `onUnroutableRpc` | every path, source node, payload size and hex |
| App: `onChannelOpened` | every channel path |
| App: `onDataItem`, `onSetAsset`, `onUnknownMessage`, `onHeartbeat` | counts and timing |
| Link | time of any watch-initiated drop, measured from step 7 PASS |
| Watch screen | does it leave the transfer/"continue on phone" screen? Connected icon? |

PASS: link stays up ≥ `T_SOAK` with no watch-initiated drop.
FAIL: watch drops the link; record the timing and the last 10 frames before the drop. → §4.

---

**Step 9 — Teardown and retention check.**
Action: OpenBridge → Disconnect (sends CLOSE for open channels, then closes; `SessionManager` doc). Keep the bond
in place for H3. On the watch: compare apps, watch faces and settings against step 0. Stop logcat (Ctrl-C), then
`tools/pull-capture.sh h2-first-contact` (RB §D). Export the app frame log into the session dir. Fill §3.6.
PASS: capture complete (`capinfos` covers the session start, RB §D2). Retention is *recorded* (kept / partly / wiped),
not a pass criterion (SR-4).

---

**Global ABORT criteria** (stop, photograph, mark `H2 ABORT <reason>`, pull captures):

1. Advert DeviceMode 1 (SETUP), or SDP shows SAK present and `5e8945b0…` absent: the watch is reset/unprovisioned.
2. Any watch screen whose only way forward is Reset/erase (SR-3), or `msg_popup_response.category == 0`.
3. Any app code path about to write to `2fb6a5aa…` anything other than the step-2 frame (SR-2). The app must refuse;
   if it ever logs such a write attempt, abort and file a bug.
4. `N_SESSION_ATTEMPTS` consecutive failed data-layer attempts with one configuration (SR-7).
5. Watch battery < 30 %, or the watch reboots unexpectedly (record the time).
6. The tester is unsure what a watch prompt will do: Back/Cancel first, abort if it cannot be backed out.

### 3.6 Result sheet (copy into `notes.md` of the session)

```
H2 run: <date> r<NN>   watch SW: <ver>   app build: <git/apk hash>   PC-1 backup: yes/no
Config changes vs §3.4 defaults: <none | list>
S0 baseline          : done
S1 advert            : PASS/FAIL  mode=<n> cat=<n> devId=<hex> brAddr=<…>
S2 popup (opt)       : SKIP/PASS/FAIL  replyType=<2|12> result=<b> category=<n>  watch popup: <photo>
S3 transfer          : PASS/FAIL  mode5 after <s>  menu path: <as seen>
S4 bond              : PASS/FAIL  addr used=<…>  HFP auto=<y/n>
S5 SDP               : PASS/FAIL  UUIDs=<list>
S6 RFCOMM            : PASS/FAIL  channel=<N> dlci=<…> error=<…>
S7 handshake         : PASS/FAIL  watch Connect={id,name,androidId,unknown4,peerVersion,peerMinVersion,networkId}
                       watch SyncStart=<y/n, table>  protocolErrors=<kinds>
S8 soak              : PASS/FAIL  drop at <s>  RPC paths=<list>  channels=<list>
S9 retention         : kept/partly/wiped   screens: <photos>
§4 branch            : <id>   next experiment: <id>
```

### 3.7 Rollback

If H2 ends without a working session, return the watch to the stock phone: old phone Bluetooth on, Galaxy
Wearable → add the watch. A watch that advertises mode 5 is the standard "new phone" case on the stock path
(SF §7.3). **EVIDENCE** [VERIFIED stock phone side; INFERRED that a watch left mid-switch accepts it]. If the watch
instead demands a reset (S3.2 Q6 risk), that is the case PC-1 prepared for: reset, set up again with the stock phone,
restore the backup.

---

## 4. Reading the results

### 4.1 Decision tree

```
S7 PASS and S8 PASS (session held ≥ T_SOAK)
 └─► G1 = YES (provisional). Proceed to H3 feature tests on the same bond and identity.
     Before H3: freeze the §3.4 values that worked as the new defaults; S2.0 needs the S8 RPC paths.

S1–S3 FAIL (watch never reaches a bondable phone-switching state)
 └─► [pre-bond] Rerun with approach B (step 2 mandatory, SR-1 permitting). Still failing → H1-style capture of a
     stock *transfer* to learn the real watch-side trigger (S3.2 Q3/Q4). No bond attempt without mode 5.

S4 FAIL (bond refused)
 └─► [bond] Check address choice (BTS Q7): retry once with the other address. Then capture a stock transfer bond
     (H1) for comparison.

S5/S6 FAIL (no DATA_LAYER in SDP, or RFCOMM refused/DM)
 └─► [pre-session] Either the watch publishes the data layer only after phase G, or the UUID/role is wrong.
     Next: H2d — (i) repeat S5 after 2 min idle; (ii) role variant: phone listens as RFCOMM server on 5e8945b0 /
     a3c87500 while the watch reconnects (HS §2.1 step 1 lists both roles; BTS §1 #2). Needs a small app change.

Bond OK, RFCOMM open, session does not complete or does not hold (S7 or S8 FAIL)
 ├─► (a) PROTOCOL FIELD MISMATCH  — fixable by configuration  → H2b
 └─► (b) WATCH EXPECTS SERVICES WE DON'T PROVIDE              → H2c
          ├─ b1: services we can answer with our own data
          └─ b2: account-matched session setup (TC §5 phase G / §6)
```

### 4.2 Telling (a) from (b)

The watch-side behaviour is UNKNOWN, so these signatures are **hypotheses (DESIGN CHOICE)**. They are built from
how the phone side is known to behave (cited). Use them together; no single line decides.

| Signal | (a) Protocol field mismatch | (b) Watch expects services we don't provide | Basis |
|---|---|---|---|
| Watch's `Connect` received? | often **no**, or yes followed by an immediate drop | **yes**; handshake reaches `Connected` | TR "Session behaviour" |
| Time from our first TX to the watch's drop | short, ≤ `T_FAST_DROP`; identical across attempts | long and timer-like (≈10 s, ≈30 s), or the link stays open but idle; the stock SDK uses a 10 s phone-switching retry window and a 10 s / 30 s setup heartbeat | TC §5.2; SF §9 |
| `onProtocolError` kinds | `MALFORMED_PIECE` / `MALFORMED_MESSAGE` / `INCOMPLETE_MESSAGE` / `DIGEST_MISMATCH` / `FramingException`: the envelope or framing differs (`FRAME_ENVELOPE`) | none | TR "Error policy"; MC §3.1 F9 vs TR L1 |
| Inbound traffic before the drop | nothing, or only `Connect` | RPCs / channel opens / data items on paths we don't serve (`onUnroutableRpc`, `onChannelOpened`, `onUnknownMessage`), possibly repeated as retries. Candidate paths seen in Samsung code: `/wcs_extension/internal/connection`, `/w_module_sec_watch_setting/bluetooth`, `/w_module_sec_setupwizard/oobe_setup/*`; also the SDK "setup channel" | RF §4.4; SF §3.2 P4, §4 row 8, §9 |
| Watch's own `Connect` contents | `peerVersion` / `peerMinimumVersion` / `unknown4` differ from ours in a way that explains a rejection (e.g. its min version > our `peerVersion`) | nothing notable | `wearable.proto` fields 4–6; TR "Not yet verified" |
| Watch logcat (PC-8) | activity concentrated in `Wear_Transport`, `WearableBluetooth`, `WearIoStream` around the drop | activity in `Wear_AccountMatching`, `Wear_PlaySetup`, `Wear_ConnectionMgr`, `WearableService` (setup/account/phone-switching state) | LOG tag names (contents UNKNOWN) |
| Watch screen | unchanged ("connecting…") | stays on the transfer / "continue on your phone" screen, or shows an account/Google message | TC §6 (screens UNKNOWN) |
| Changing one §3.4 field changes the outcome | **yes**: that is the definition of (a) | no | — |
| HCI | watch sends RFCOMM `DISC` / HCI `Disconnection_Complete` (reason 0x13) right after our UIH frame | the same drop, but after a timer; or no drop, just idle | RB §E |

**Silent watch** (link open, the watch sends nothing, our `HANDSHAKE_TIMEOUT` fires): ambiguous. Rerun once with
`SEND_CONNECT_FIRST=false` and `HANDSHAKE_TIMEOUT=null` (`HandshakeConfig` allows both) and watch the logcat. If
still silent → (a) with envelope or role as the prime suspect.

### 4.3 Next experiments

**(a) → H2b, configuration sweep.** One variable per run, at most 2 runs per sitting (SR-7). Stop at the first PASS.
Order (DESIGN CHOICE, cheapest and most likely first):

1. Mirror the watch's own values: `CONNECT_PEER_VERSION`, `CONNECT_PEER_MIN_VERSION`, `CONNECT_UNKNOWN4` = the values
   in the watch's `Connect` from S7 (if one arrived), else from an H1 capture.
2. `SEND_CONNECT_FIRST=false` (wait for the watch to speak).
3. `NODE_ID` format from H1 (`NODE_ID_SOURCE=random_format_from_capture`, §2).
4. `CLOUD_SEQ_ID=null` (omit the `"cloud"` entry); `SEND_SYNC_START` timing.
5. `FRAME_ENVELOPE=bare RootMessage`: needs a core/transport change first (S1.2 follow-up), only if S7 logged
   framing errors.
6. `PEER_ANDROID_ID`, `NODE_NAME` (stock-like model name).

**(b) → H2c, service inventory.** Use the S8 log (paths, channels, timing) plus, if available, an H1 capture of a
*stock* transfer to the stock phone, to list what the watch asks for in phase G. Classify each item:

- **b1: answerable with our own data.** Examples: time/locale sync, capability or feature exchange, the Samsung
  connection messenger msgIds (`connection_feature_exchange`, `manufacturer_data`, …) (RF §4.4, R6; SF §3.2 P2).
  Next: implement minimal responders in `core/datalayer` against the fake watch first (new testserver scenario
  replaying the S8 frames via `--replay`, TS), then rerun H2.
- **b2: needs the account-matched session setup.** TC §5 phase G / §6: the stock `PhoneSwitchingSetupStep` runs
  through GMS (`putConfig`) and requires the watch's Google account to match the phone's (stream −2 ⇒
  `ACCOUNTS_MISMATCH`). That account check is the watch owner's protection against someone else taking over the
  watch. **OpenBridge will not emulate or answer it on GMS's behalf. DESIGN CHOICE.** Next experiment: (A′) —
  one-time provisioning from this phone with the stock stack present (§1.2; RF §6.1(a)), then H2 again over that
  bond. User decision. If declined or it fails the same way, **G1 = NO** and the project stops per PLAN.md.

---

## 5. Assumptions a capture could invalidate

| # | Assumption | Basis (label) | Invalidated by | Impact if false |
|---|---|---|---|---|
| A1 | A worn, provisioned watch advertises DeviceMode 2/3/4 (3/4 for the GATT step) | TC §5 phase A; RF §2.1 [VERIFIED parser / INFERRED watch] | S1 advert; H1 scan (BTS Q4) | Step 2 unusable (SR-1); A unaffected |
| A2 | The watch emits the SS-LE format with category 33 | BTS §3.2(a) [INFERRED]; `core/transport-bt/README.md` "Unverified" | S1 raw scan record | Parser change |
| A3 | The menu path is Settings → General → Transfer watch | TC §1 item 3 [INFERRED from GW string] | S3 screenshots (S3.2 Q3) | Wording only |
| A4 | After Transfer watch, the watch advertises mode 5 and accepts a plain `createBond()` from a new address | TC §5 E–F [createBond VERIFIED / watch INFERRED] | S3/S4 (S3.2 Q4) | A blocked → B, then A′ |
| A5 | A non-Samsung phone can enter the re-pair phase without the Samsung-path `msg_mode_change_response` | S32V §3(c) [INFERRED, not traced] | S3/S4 | Same as A4 |
| A6 | The watch publishes `5e8945b0…` in SDP once bonded in the transfer state | RF §2.2; SF §6.3 [INFERRED] | S5 | Data layer may wait for phase G → §4 pre-session |
| A7 | The watch is the RFCOMM server on `5e8945b0…`; the phone is the client | BTS §1 #1; HS §2.1 [INFERRED]; `a3c87500` conflict | S6, H1 SDP | Role/UUID variant H2d |
| A8 | Frames are `[u32 BE len][MessagePiece{RootMessage}]` | TR L1 (upstream code) vs MC §3.1 F9 | S7 RX bytes; H1 | Code change in core/transport |
| A9 | The phone may speak first and the watch answers with its own `Connect` | HS §2.1 steps 4–5 [UNKNOWN / RECALL] | S7 | `SEND_CONNECT_FIRST=false` |
| A10 | The watch accepts microG's 2015-era `peerVersion=1`, `unknown4=3`, unset `peerMinimumVersion` | `TransportConfig.microgConnect` comment [UNKNOWN] | S7 watch `Connect`; H1 | H2b sweep |
| A11 | The watch accepts a new 8-hex node ID | MC §5.4 [UNKNOWN] | S7/S8; H1 phone `Connect.id` | §2 Option 2 |
| A12 | `peerAndroidId=0` is accepted | `NodeIdentity` doc [UNKNOWN] | S7/S8; H1 | H2b item 6 |
| A13 | Sync table seqIds of 0 for a new node are accepted | MC §5.3 [UNKNOWN, "critical for G1"] | S7/S8 | seqId handling change |
| A14 | No authentication above the BT bond on the data layer | HS §2.2 [UNKNOWN for Watch6] | S7 | Possibly b2-class blocker |
| A15 | The watch serves a data-layer session without the GMS/account-matched phase G having completed | TC §5 phase G, §6 [VERIFIED stock needs it on the phone side / watch UNKNOWN] | S7/S8 | **Central risk** → b2 → A′ or G1 = NO |
| A16 | Transfer keeps watch data; a stalled phase G does not trigger a watch self-reset | TC §6 [VERIFIED phone / INFERRED watch]; TC §5.2 | S9 retention; S3.2 Q6 | PC-1 backup covers it |
| A17 | The watch replies to the popup request with TLV type 2 or 12, JSON `msg_popup_response` | S32V §6 item 2 [UNKNOWN type] | S2 | Parser accepts both already |
| A18 | The exact popup JSON bytes (key order, no whitespace) are accepted | TC §4.1 [VERIFIED fields / INFERRED bytes] | S2 | Byte-match a GW capture |
| A19 | The GATT session forms no LE bond | TC §2.1; S32V §3(a) [UNKNOWN watch side] | S2 | SR-5 handles it |
| A20 | Which address to bond (scanned vs advert BR address) is the BR/EDR identity | BTS Q7 [UNKNOWN] | S4 | Retry other address |
| A21 | HFP, the locale SDP record, CDM and Flow15 are not needed for the data-layer session | RF §2.3, §6 R7/R8; BTS Q2/Q6 [INFERRED] | S7/S8 | Add the missing piece, rerun |
| A22 | With no GW/plugin on the phone, nothing removes the bond | RF §6 R5 [VERIFIED stock behaviour] | S4–S8 bond list | Find the culprit |
| A23 | HCI snoop is retrievable from GrapheneOS via `adb bugreport` (AOSP path) | RB §D [VERIFIED procedure for AOSP] | PC-7 / S9 | Use the direct-pull fallback |
| A24 | Watch logcat with the Wear tags is available through stock ADB debugging, and the tags (GMS tags) are active on the watch | LOG; RB §B [INFERRED for the watch] | PC-8 | §4.2 relies on timing and frames only |
| A25 | The old phone, with Bluetooth off, does not interfere and can serve as the rollback host | DESIGN CHOICE; SF §7.3 | S3–S8; §3.7 | Rollback may need a reset (PC-1) |
