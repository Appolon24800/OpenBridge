# PLAN — "OpenBridge": Galaxy Watch 6 Classic on GrapheneOS, zero GMS on phone

**Executor policy (user-set, Nov 21): remaining steps run on GLM sub agents** — `glm-5.3` (thought_level max) for exacting work, `glm-5.3-flash` for cheap/bulk tasks, via `acpRegistry_glm_agent`. History: Opus 5.5 (13 steps incl. audits), GPT-6.2-Sol (S4.2/S4.3/S2.1+S2.2/S3.3), GLM-5.3 (S1.4).

**Project:** Standalone Android companion app that drives a stock Samsung Galaxy Watch 6 Classic
(Wear OS, no OEM unlock, watch stays 100% stock incl. its own Google Play) from a GrapheneOS phone
with no Google Play Services installed. Features: notifications, media control, volume,
Bluetooth internet sharing (tethering).

**Nature of work:** interoperability engineering on the user's own devices — protocol
documentation from decompiled apps and reference code, a companion app, and validation captures.
Nothing here involves exploits, attacks, or third-party systems.

**Workspace:** `/home/appolon/.t3/scratch/2026-11-19-hello-do-you-think-with-7282a2b1`
Existing assets: `downloads/` (2 Samsung APKs), `analysis/` (jadx output + microG PR #3473 extracted
sources), `repos/wearos-research/`, feasibility report `galaxy-watch6-grapheneos-feasibility.md`.

**Executor:** every step is delegated to Claude Opus 5.5 (`claudeAgent`/`claude-opus-5-5`) unless
marked USER (requires hands on hardware: watch + phones). Steps with unmet dependencies are
dispatched when their inputs land.

---

## Workspace layout (created by this plan)

```
docs/protocol/     wire-protocol documentation (S0.1, S0.3)
docs/samsung/      Samsung app internals: setup flow, gates (S0.2, S3.x)
docs/porting/      code-port inventories (S0.4)
docs/tethering/    network sharing research (S0.6, S4.x)
tools/             capture runbook + scripts (S0.5)
app/               standalone companion app (S1.x, S2.x)
testserver/        fake-watch loopback server (S1.3)
captures/          user-supplied HCI/logcat captures (H1+)
status/            per-step completion notes (each agent writes one)
```

## Decision gates

- **G1 (after S1.4 + H2):** does the already-set-up watch accept a data-layer session from our app
  as bonded host? If yes → continue. If no → project stops without watch-side changes (excluded).
- **G2 (after S4.1 + H4):** is tethering viable over our channels? If no → ship MVP without it.

---

## Phase 0 — Foundations (parallel, no interdependencies)

- [ ] **S0.1 Protocol message catalog** → `docs/protocol/message-catalog.md`,
      `docs/protocol/handshake-sequence.md`. From `analysis/pr_*.java` (Apache-2.0 microG PR
      #3473 sources) + `repos/wearos-research/`: framing (u32 length + protobuf), handshake,
      SyncTableEntry/seqId, channel open/data/close, every known path
      (`/wearable/notification`, `/wearable/media`, `/wearable/media/command`, `/wearable/phone`,
      `/wearable/phone/command`), payload shapes, open questions.
- [ ] **S0.2 Samsung setup state machine** → `docs/samsung/setup-flow.md`. From
      `analysis/jadx-watchmanager` + `analysis/jadx-watch6plugin`: setup wizard steps,
      PairingProblemChecker GMS gates (file:line), BluetoothSecureManager + SAK UUIDs,
      "connect to new phone" behavior, plugin install flow, exactly which protocol phase each
      wizard step maps to.
- [ ] **S0.3 Bluetooth surface census** → `docs/protocol/bt-surfaces.md`. All RFCOMM UUIDs
      (data layer `5e8945b0…`, `a3c87500…`, SAK `0aa62597…`/`0bb62597…`, Flow/Flow15), BLE
      service/characteristic (`C9C92447…`/`ABDD3056…`), roles, advertisement/scan-filter details,
      each with code references.
- [ ] **S0.4 Port inventory** → `docs/porting/port-inventory.md`. Clone microG GmsCore; locate
      `org.microg.wearable` (SocketWearableConnection, WearableConnection, protos, MessageHandler);
      enumerate files to port into a standalone app, dependency graph, license check (Apache-2.0),
      gaps vs `analysis/pr_*.java`, proposed app module layout.
- [ ] **S0.5 Capture runbook (USER-operated)** → `tools/runbook.md` + `tools/*.sh`. HCI snoop
      capture procedure on a stock phone, Wireshark + `repos/wearos-research/tools/wear_dissector.lua`
      install, adb logcat tag list (from `repos/wearos-research/docs/logging.md`), capture
      checklist (setup, reconnect, notification, media, volume, tethering), file naming into
      `captures/`.
- [ ] **S0.6 Tethering dossier** → `docs/tethering/dossier.md`. How Wear OS proxies watch traffic
      over the companion link (evidence-based, verified vs hypothesized clearly separated),
      official Android companion networking APIs, 2–3 implementation options for our app,
      instrumentation plan for H4.

## Phase 1 — Core app (S1.1, S1.2, S1.3 in parallel; S1.4 after S1.1+S1.2)

- [ ] **S1.1 App skeleton** → root Gradle project + `app/` + placeholder core modules
      (`core/transport-bt`, `core/datalayer`, `core/bridges` per S0.4 layout; `core/transport`
      is owned by S1.2 — create a placeholder there ONLY if the directory is absent/empty).
      Android manifest: BT/BLE perms, watch companion-device association (CDM request,
      `COMPANION_DEVICE_WATCH` profile), NotificationListenerService, foreground service,
      debug UI (log viewer, connect button, node status). Must build.
- [ ] **S1.2 Transport port** → `core/transport` as a standalone-includable Gradle project
      (own `settings.gradle.kts`; the root project includes it later): regenerate proto classes
      from `repos/Wearable/.../wearable.proto` with Wire 6.x (the published lib is Wire 1.6.1-era
      and incompatible with GmsCore's Wire 6.4.6), port the 5 connection classes (~420 lines)
      with S0.4's bug fixes: single-writer thread safety, thread-safe connection list,
      channel-data acks, channel-ID hygiene. Unit tests: framing round-trip, handshake walk,
      malformed frames.
- [ ] **S1.3 Fake-watch test server** → `testserver/`. JVM Kotlin server: speaks the data-layer framing from S0.1, simulates watch node — lets us
      test the phone app end-to-end without hardware.
- [ ] **S1.4 Node & handshake manager** → `app/`. Node ID persistence, connection lifecycle,
      sync-table handling, reconnect backoff; integration test vs testserver.

## Phase 2 — Features (parallel after S1.4)

- [ ] **S2.1 Notification bridge**: NotificationListenerService → `/wearable/notification`,
      incl. dismissal + actions. Tests vs testserver.
- [ ] **S2.2 Media & volume bridge**: MediaSession state → `/wearable/media`; commands from
      `/wearable/media/command` (incl. volume up/down) → dispatch to active session. Tests.
- [ ] **S2.3 Call bridge (bonus)**: `/wearable/phone(+command)` state + answer/end/silence.
- [ ] **S2.4 Channels API port**: stream/file channels per S0.1 — needed for tethering + assets.

## Phase 3 — Pairing strategy (S3.1 after S0.2 + S1.4; S3.2/S3.3 parallel after S0.2)

- [ ] **S3.1 Host-adoption design doc** → `docs/samsung/host-adoption.md`. Two paths: (a) watch
      already set up on stock phone → our app adopts the bond; (b) full first-provisioning
      emulation. Decide per S0.2 + S3.2 evidence; specify exact HCI expectations for H2.
      **Lead from S0.3:** the BLE transfer channel (`eed6d5cc…`/`2fb6a5aa…`, plain JSON on
      non-Samsung phones) implements "move to new phone" / reset / bond-loss recovery — primary
      candidate for adopting an already-set-up watch without factory reset.
- [ ] **S3.2 Transfer-channel protocol** (repurposed; SAK dropped — `isSupportSAKVerify()` is
      false on non-Samsung Android 13+, so SAK channels never run on our phone) →
      `docs/samsung/transfer-channel.md`. Full JSON message set, sequencing, GATT ops, error
      cases, and how a transfer ends (new bond accepted? data-layer reconnect?).
- [ ] **S3.3 GMS-absence audit** → `docs/samsung/gms-absence.md`. Every behavior in Samsung
      plugin / GMS client code that changes when `com.google.android.gms` is absent; optional
      patch list for Galaxy Wearable (phone-side only) if path (b) needs it.

## Phase 4 — Tethering (pivot per S0.6: stock-proxy reimplementation, "Option A′")

The watch's internet rides a dedicated proxy protocol (Samsung "Flow15", service UUID
`e9dc66d5-e94f-4ba5-809d-cc5595eefa71`; phone is RFCOMM server, watch dials in; TCP+UDP,
IPv4-only, DNS on watch; message format recovered in `docs/tethering/dossier.md` §2.3).
NOT the data layer, NOT the Channels API. Bluetooth PAN: dropped (system-only perms, no
evidence the watch supports it). Channels tunnel (A): fallback only.

- [ ] **S4.0 Proxy dissector + reference decoder** → `tools/flow15-dissector.lua` (Wireshark),
      `tools/flow15_decode.py` + self-tests with synthetic frames. Needed before H4 captures.
- [ ] **S4.1 Availability signaling analysis**: what makes the watch dial Flow15 (from dossier
      §5 checklist + H4a capture); handshake body contents.
- [ ] **S4.2 Proxy prototype (A′)**: RFCOMM server in our app implementing the recovered
      format (~1,000–1,500 LOC), testable against fake watch + captures. In `core/bridges`
      or a `core/proxy` module.
- [ ] **S4.3 Hardening**: MTU/throughput, reconnect, power.

## Phase 5 — Hardware validation (USER-operated; scripts prepped by agents)

- [ ] **H1** Full capture session on a stock phone per S0.5 runbook → `captures/` (setup,
      steady state, all four features).
- [ ] **H2** First contact: our app vs already-set-up watch → **GATE G1**.
- [ ] **H3** Feature matrix: notifications (receive/dismiss/action), media (play/pause/next),
      volume up/down, calls.
- [ ] **H4** Tethering trials (a: passive capture while stock tethering active; b: our proxy) → **GATE G2**.
- [ ] **H5** Watch firmware update resilience check.

## Phase 6 — Release

- [ ] **S6.1** README + protocol reference (from docs/).
- [ ] **S6.2** Risk register & maintenance plan (firmware churn tracking).
- [ ] **S6.3** Final report vs feasibility study; lessons.

---

## Wave-1 findings (2026-11-19, from S0.1 + coordinator follow-up)

1. **PR #3473's `/wearable/*` paths are its own invention**, not the stock watch's format (its tests only self-check). ⇒ new step **S2.0**: real notification/media/call formats must be reconstructed from H1 captures before S2.1–S2.3 can target the real watch. The PR paths remain our loopback/test format.
2. **PR #3473 does not compile**: it imports `org.microg.wearable.SocketWearableConnection`, which exists in neither microG master nor the fork branches. ⇒ S1.2 ports from **`repos/Wearable` (microg/Wearable, Apache-2.0)** — the pure-Java Wear protocol library — plus the PR's `BluetoothConnectionThread` (BT socket → java.net.Socket proxy) as transport glue.
3. **Codec fully recovered**: `repos/Wearable/wearable/src/main/protos-repo/wearable.proto` (159 lines, field numbers incl. `Connect{id,name,peerAndroidId,unknown4,peerVersion,peerMinimumVersion,networkId}`) + hand-written Java protos incl. `ChannelDataAckRequest` (channel flow control the PR lacked). S0.1 open questions #4/#5 are answered from source.
4. **UUID guidance for H2/G1**: first-contact test should connect on `5e8945b0-9525-11e3-a5e2-0800200c9a66` (Samsung + teccheck both put the data layer there; PR's `a3c87500…` is suspect).
5. **PR fix-list to fold into our implementation** (S1.2/S1.4/S2.x): channel-data acks, CLOSE frames on shutdown, state replay after reconnect, client-mode retry, reverse path for notification dismiss/action.
6. PR short-name extract files that were 0-byte were removed; use `analysis/pr_play-services-wearable_*` names.

## Dispatch log

| Step | Executor | Status | Notes |
|---|---|---|---|
| S0.1 protocol catalog | Opus 5.5 | **DONE** | `docs/protocol/`; 17 open questions |
| S0.2 setup state machine | Opus 5.5 (xhigh) | **DONE** | deliverables completed before agent died on rate limit; gold: GMS-less phone → "China edition" path (skips min-GMS gate, fails region XOR → `removeBond`); transfer = PHONE_SWITCHING OOBE, NOT factory reset |
| S0.3 BT surface census | Opus 5.5 | **DONE** | `docs/protocol/bt-surfaces.md`; 17 UUID rows; SAK droppable; transfer-channel lead |
| S0.4 port inventory | Opus 5.5 | **DONE** | `docs/porting/`; module layout; Wire regen required; ~3.6k ported + ~1.5k new LOC |
| S0.5 capture runbook | Opus 5.5 | **DONE** | `tools/runbook.md` + 4 scripts + Lua register fix; 10 scenarios; H1 ready to schedule |
| S0.6 tethering dossier | Opus 5.5 | **DONE** | `docs/tethering/dossier.md`; Flow15 proxy format recovered; pivot to Option A′ |
| S1.1 app skeleton | Opus 5.5 (effort high) | **DONE (retry #1)** | Root build green (Gradle 9.9.2/AGP 9.5.1/Kotlin 2.4.21): :app Compose debug UI (BLE scanner + Samsung advert parser, device picker, frame log), :core:transport-bt real code (RfcommSocketAdapter, RfcommClient w/ retry+backoff, SamsungAdvertisement parser cross-checked vs decompiled code), CDM watch-profile request, 27 tests, 0 lint errors, app-debug.apk built. Deviation: compileSdk 36 → older androidx pins (documented in libs.versions.toml). Hardware unknowns flagged (pairing dialog, FGS on A14+, advert address/OS-version byte ambiguity) |
| S1.2 transport port | Opus 5.5 (effort high) | **DONE (retry #2)** | core/transport green: 34 tests, Wire 6.4.7 codegen (21 messages), 5 classes ported (StreamFrameLink, WearableConnection, TransportListener, TcpConnectionServer/Connector), 4 bug fixes applied, malformed-input robustness confirmed. Framing follows upstream (MessagePiece wraps RootMessage) — same open question as S1.3; H1 capture decides. Open protocol unknowns (heartbeat interval, Connect.unknown4, versions, ack semantics) logged in status/S1.2.md for H1 |
| S1.3 fake-watch server | Opus 5.5 (effort high) | **DONE (retry #1)** | testserver/ complete: 34 green tests, 7 scenarios, CLI verified vs live peer; vendored lib byte-identical to microg/Wearable 137a0991. Findings: (a) vendored-lib bug — Wire throws unchecked on truncated message, reader dies without onDisconnected/socket close (S1.2 brief already mandates robustness tests; also relevant to phone app), (b) library wraps messages in MessagePiece before length prefix vs catalog §3.1 "bare protobuf" — capture must decide (flagged for H1/S2.0), (c) two byte-count errors in catalog §10.2 fixed in place (hex was correct) |
| S3.2 transfer-channel protocol | Opus 5.5 (audit) / opus-4-8 (draft) | **DONE + AUDITED** | Draft executed on 4.8 (disclosed); audit on verified 5.5: UPHOLD WITH CORRECTIONS — 29/33 sampled claims upheld, 4 fixed in place. Critical correction: GW ALWAYS opens GATT; default handler writes raw unframed 0x01 RESET byte when watch not in mode 3/4 — our client must never send it. Corrected char UUID confirmed (…1219-4129…, used once, BLEDeviceManager.java:70). Residual risks (0x01 byte, watch reply frame type, non-Samsung re-pair route, GMS UUID attribution) mapped to H-series. See status/S3.2-verify.md |
| S3.1 host-adoption design | Opus 5.5 (effort high) | **DONE (attempt #2)** | 625-line host-adoption.md completed before the agent died on the rate limit (status file by coordinator). Recommendation: H2 runs approach (A) — user's standard Transfer-watch flow + plain bond + our data-layer handshake; (B) popup exchange optional/diagnostic; (A′) temporary-GMS fallback is a USER decision; (C) off path. Full H2 script with safety rules, named variables, observables, result sheet, rollback; assumptions A1–A25 |
| S4.0 proxy dissector | Opus 5.5 (effort medium) | **DONE (retry #1)** | flow15-dissector.lua (3 registration routes, opcodes 0x01–0x12, cross-frame reassembly) + flow15_decode.py (26 tests / 255 subtests) + Wireshark-API mock test (202 checks). Not yet loaded in a real Wireshark (none installed) — first H4 session validates. Runbook §E2 UUID gap fixed by coordinator. Unverified opcodes marked "(unverified)" in output |
| S1.4 integration + session manager | **GLM-5.3** (thought_level max) | **DONE (retry #3)** | Both builds green (root BUILD SUCCESSFUL, :core:datalayer 20 tests incl. true-interop round trip vs spawned S1.3 testserver; core/transport standalone still green). All host-adoption §3.4 handshake vars + §2.3 identity vars overridable in Settings (H2 precondition PC-5 met); defaults pinned by HandshakeDefaultsTest. Fresh app-debug.apk (41 MB, Nov 20 19:57). One non-reproducible flake noted in status/S1.4.md. **ALL AGENT STEPS COMPLETE — project handed to USER for H-series** |
| S2.0 capture format reconstruction | Opus 5.5 | pending | needs H1 captures |
| S4.2 Flow15 proxy | gpt-6.2-sol | **DONE** | codec (18 opcodes), TCP/UDP relay, RFCOMM listener, 7/7 tests incl. Python cross-check; root build green; awaiting H4 validation |
| S3.3 GMS-absence audit | gpt-6.2-sol | **DONE** | 152 lines, 19 citations; Samsung-only GMS failures cannot affect OpenBridge while Samsung apps stay absent |
| S2.1/S2.2 bridges (loopback format) | gpt-6.2-sol | **DONE, verified** | NotificationBridge (dedup + 50ms limiter, skips ongoing/no-clear, removal sync, no replay on reconnect) + MediaBridge (active session tracking, 250ms debounce, commands 1–6 incl. volume media keys) + BridgeCodec boundary (LoopbackCodec now, RealWatchCodec slot). 6/6 bridge tests, 128 total green, lint clean. Fresh APK 22:40 — same tailnet URL serves it |
| S2.0 capture format reconstruction, S4.1 | — | pending | needs H1/H4 captures (real stock formats) |
| S4.3 proxy wiring | gpt-6.2-sol | **DONE, verified** | ProxyHost in ConnectionService (independent of data-layer state), REAL-mode toggle (default on, DEV-TCP forced off), listener/sessions/bytes UI, Flow15Proxy logging; 4 new tests, 132 total green. APK rebuilt 00:39. **Phone-side feature set is now COMPLETE pending hardware validation (H2/H1/H4)** |
| On-device loopback validation | USER + agents' stack | **PASSED (Nov 21, 14:15)** | Real phone over adb-reverse ↔ media-fixture: full handshake ESTABLISHED; 13/13 media fixtures delivered incl. volume cmds; phone's REAL media state (active YouTube session) sent by MediaBridge; notification self-filter verified in logcat. EOFException was the one-shot scenario exiting by design, not a bug. Echo server restarted for open play |
| H1–H5 | USER | pending | runbooks from S0.5 etc. |
