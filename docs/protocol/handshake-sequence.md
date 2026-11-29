# Wear OS data layer — connection establishment, teardown, reconnect (S0.1)

Companion to [`message-catalog.md`](message-catalog.md). It uses the same evidence aliases (§0.2 there) and labels: **VERIFIED** (read in a workspace source), **INFERRED**, **UNKNOWN**, **RECALL** (upstream microG memory, not in the workspace, needs S0.4 check).

Roles: **P** = phone (OpenBridge / microG PR), **W** = watch (stock Galaxy Watch6 Classic).

---

## 1. Preconditions (before any data-layer byte)

| # | Step | Status | Evidence |
|---|---|---|---|
| P0 | P and W share a BR/EDR **bond** (needed for a secure RFCOMM socket) | INFERRED (Android API) | `BCT:219` uses `createRfcommSocketToServiceRecord` (secure) |
| P1 | W has finished setup. It then publishes the data-layer SDP record `5e8945b0…`; Samsung reads the presence of that record as "not in setup mode" | VERIFIED (Samsung logic) / INFERRED (setup ⇒ record) | `SMM:58-60`, `BUU:184-193`, `BTC:11-12` |
| P2 | Phone-local: Bluetooth on, wearable service running, consent accepted (PR shows a ToS dialog on first pairing) | VERIFIED (PR) | `DIFF:2541-2549`, `DIFF:165-196` |

First-time provisioning (the Samsung setup wizard, SAK channels `0aa62597…` / `0bb62597…`, GMS `Wear_PlaySetup`) is **out of scope here** (S0.2 / S3.x). This document covers the steady-state data-layer session on an already set-up watch.

---

## 2. Establishment sequence

```
   PHONE (P)                                                   WATCH (W)
   ─────────                                                   ─────────
                         ── L0: RFCOMM ──
 [1] SDP query W for 5e8945b0-…  ───────────────────────────▶  (W is RFCOMM server)        INFERRED  (BTC:12, BUU:188)
     PR instead: connect to a3c87500-…  or listen as server    (role/UUID conflict)        VERIFIED  (BCT:57-58, 127-236)
 [2] RFCOMM connect ───────────────────────────────────────▶  accept
     ◀──────────────────────────────────────────────── RFCOMM channel open
 [3] wrap socket → SocketWearableConnection; conn.run()                                     VERIFIED  (BCT:162-165, 222-225)
     (read loop: [u32 BE len][RootMessage]…)                                                VERIFIED  (BTC:18-20, DIS:20-32)

                         ── L2: hello ──
 [4] RootMessage{connect: Connect{<P nodeId>, …}}  ────────▶                                UNKNOWN in workspace (RECALL: P sends on connect)
     ◀──────────────────────────  RootMessage{connect: Connect{<W nodeId>, …}}  [5]         VERIFIED P handles it: onConnect(Connect) (DIFF:2234)
 [6] learn peerNodeId from W's Connect; register                                            INFERRED  (DIFF:2242 uses peerNodeId;
     activeConnections[peerNodeId] = conn                                                              DIFF:2425, 2461-2463)

                         ── L2: ack / sync start ──
 [7] RootMessage{<sync-start>: { version: 2,                                                VERIFIED  (DIFF:2235-2243)
        syncTable: [ {key:"cloud",      value:1},
                     {key:<P nodeId>,   value:seq(P)},
                     {key:<W nodeId>,   value:seq(W)} ] }}  ──▶
     ◀───────────────────────────────  W's own sync-start / syncTable  [8]                  UNKNOWN (expected by symmetry; INFERRED)

                         ── L3: catch-up ──
 [9] ◀──────────▶  SetDataItem / SetAsset / FilePiece for items newer than                   INFERRED  (types: DIFF:2416-2417, 2255;
                    the peer's advertised seqId                                                         semantics from DIFF:2240)

                         ── steady state ──
[10] ◀──────────▶  rpcRequest (messages), channelRequest (channels)                         VERIFIED  (DIFF:2246-2261, 2477-2483)
     after each inbound rpcRequest  ──▶  RootMessage{heartbeat:{}}                          VERIFIED  (DIFF:2253-2254)
[11] L4 bridges start pushing /wearable/{notification,media,phone} to every                 VERIFIED  (CB:273-278, MB:248-253,
     node in activeConnections, but only on the next local event                                       DIFF:389-405)
```

### 2.1 Step notes

| Step | Detail | Status | Evidence |
|---|---|---|---|
| 1 | **Which UUID and who connects.** The PR offers `bluetooth-server` (P listens on `a3c87500…`, SDP name `WearOS`) or `bluetooth-client:<MAC>` (P connects to `a3c87500…` on W). Field research and Samsung code put the data layer on `5e8945b0…` with **W as server**. Recommended first experiment for H2: P = client → W `5e8945b0…` | VERIFIED (both sides) / recommendation INFERRED | `BCT:57-61`, `DIFF:2540-2565`; `BTC:11-13`; `BUU:32,188`; `SMM:30,58` |
| 2 | One RFCOMM connection carries everything (messages, data items, channels) | INFERRED | `BTC:13` "primary communication channel"; PR uses one socket per node |
| 3 | `conn.run()` blocks for the whole session. In server mode no second peer can connect until it returns | VERIFIED | `BCT:152-169` |
| 4–5 | Exact order of the two Connects, and Connect fields (protocol version, min version, Android ID, SDK level …) | UNKNOWN. RECALL: upstream microG sends its Connect from `onConnected` and handles the peer's in `onConnect` | `DIFF:2234` |
| 6 | Registration key is the **node ID** (map key is returned as "connected node IDs") | VERIFIED (map semantics) / where it is inserted UNKNOWN (code not in diff) | `DIFF:2425`, `DIFF:2461-2463` |
| 7 | Reply message type/field name not visible. `version` = 2. Three sync entries. Write errors only logged | VERIFIED | `DIFF:2234-2245` |
| 8 | Whether W sends its own sync table, and what P does with it | UNKNOWN | — |
| 9 | Catch-up is driven by seqIds per node | INFERRED | `DIFF:2240` (comment) |
| 10 | Inbound RPC routing: drop if target is the peer itself; drop if target is a third node | VERIFIED | `DIFF:2246-2252` |
| 11 | MediaBridge/CallBridge are started once in the `WearableImpl` constructor, **not** per connection. A newly connected W gets no current media/call state until something changes. Notifications already showing are not replayed either | VERIFIED | `DIFF:2449-2450`; `MB:240`; `DIFF:359-368` |

### 2.2 What the watch must accept for gate G1 (unknowns to settle with H1/H2)

- the P node ID (same as the original stock phone's? new one accepted?)
- the P `Connect` fields (does the watch check a GMS version or package identity?)
- seqIds that don't match what it last synced with the original phone
- any challenge or auth above the BT bond (feasibility report `:71` says none was observed; UNKNOWN for Watch6)

---

## 3. Teardown

```
   PHONE (P)                                                   WATCH (W)
 [T1] disableConnection(name):
        activeConnections.values().remove(conn)                                             VERIFIED (DIFF:2581-2585)
        bct.close()  → BluetoothSocket/ServerSocket.close()                                 VERIFIED (DIFF:2586; BCT:133-143, 202-212)
        bct.interrupt(); bct = null                                                         VERIFIED (DIFF:2587-2588)
      ── RFCOMM DISC ─────────────────────────────────────────▶  (link drop)               INFERRED
 [T2] closeConnection(nodeId): close conn (IOException logged)                              VERIFIED (DIFF:2609-2617)
 [T3] service stop (WearableImpl.stop): CallBridge.stop, MediaBridge.stop,                  VERIFIED (DIFF:2621-2624)
      ChannelManager.closeAll()  → local pipes only, NO CLOSE frames to W                   VERIFIED (CM:365-372)
 [T4] peer drop / IOException: SocketWearableConnection.run() returns;                       VERIFIED (BCT:165-168, 225-233)
      server: loop back to accept(); client: thread ends, socket closed
```

| Fact | Status | Evidence |
|---|---|---|
| No "goodbye" or disconnect message is visible in the PR | VERIFIED (absence in diff) / whether the protocol has one UNKNOWN | `DIFF:2569-2617` |
| Open channels are not closed on the wire at shutdown, and their state is not cleared on link loss | VERIFIED | `CM:365-372`; no disconnect hook in `CM` |
| On link loss, the registry entry is only removed by `disableConnection` / `closeConnection` | VERIFIED for those paths; automatic removal on EOF UNKNOWN (in `SocketWearableConnection`/`MessageHandler`, not in workspace) | `DIFF:2574-2577`, `DIFF:2582-2585` |
| L4 bridges keep sending to whatever is in `activeConnections`; failures are only logged | VERIFIED | `CB:275-277`, `MB:250-252`, `DIFF:401-403` |

---

## 4. Reconnect

### 4.1 What the PR does (VERIFIED)

- **Server mode:** after a session ends, the thread loops back to `accept()` on the same server socket (`BCT:152-169`). W can reconnect at any time.
- **Client mode:** **no retry.** The thread exits after the session (`BCT:216-234`). `bct` is not set back to `null` when the thread exits, so `enableConnection("bluetooth-client:…")` is guarded by `bct == null` and does nothing (`DIFF:2550`) until `disableConnection` clears it (`DIFF:2581-2589`).
- On reconnect the full handshake (§2 steps 2–8) runs again. The sync table carries the current seqIds (`DIFF:2241-2242`).

### 4.2 What OpenBridge should do (INFERRED design guidance for S1.4, not protocol fact)

```
on link loss:
  remove node from activeConnections; fail/close all channels for that node locally
  backoff: 1s, 2s, 4s … cap 60s (plus ACL-connected broadcast as an immediate trigger)
  reconnect as client → W 5e8945b0-…  (fallback a3c87500-… only if capture shows it)
on session established (after step 7):
  replay current state: media snapshot, call state, active notifications
  resume channels? → UNKNOWN; treat as closed
persist: local node ID, per-node seqId table (must survive app restarts)
```

Open questions for reconnect (also in `status/S0.1.md`): who normally reconnects on Wear OS (W or P)? Does W expect the seqIds to persist? Is there a heartbeat timeout that forces reconnect?
