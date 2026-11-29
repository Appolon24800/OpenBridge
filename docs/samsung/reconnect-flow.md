# Reconnecting an already-paired Galaxy Watch6 (S0.2, part 2)

What the Samsung + Google companion code shows about **reconnecting** a watch that has already completed
setup, and what our standalone app must reproduce to *adopt* an existing bond without re-running OOBE.

Citation prefixes (`WM:`, `WP:`, `WP5+:`, `WP3+:`), evidence labels and the reproduction recipe for the
supplemental decompiles are defined in [`setup-flow.md` §0](setup-flow.md#0-sources-citation-format-evidence-labels).

---

## 1. Summary

1. **In the stock stack, reconnection means "re-enable the GMS connection config".** Setup leaves a persistent
   `ConnectionConfiguration` inside GMS (`putConfig`, `WP3+:com/google/android/gms/internal/wear_companion/C1430pC.java:728-767`).
   Afterwards the plugin only toggles it: `Watch.enableConnection()` / `disableConnection()` →
   GMS `enableConnection(configName)` (`WP3+:…/wear_companion/C0488Xe.java:181-182`, `WP3+:com/google/android/gms/wearable/internal/J.java:18-25`).
   The actual BT/RFCOMM (re)connect loop runs **inside GMS** and is **UNKNOWN** from these APKs. **VERIFIED** (phone-side calls)
2. **The watch's state is judged from its SDP UUID list.** Provisioned / auto-connection = `DATA_LAYER
   5e8945b0-9525-11e3-a5e2-0800200c9a66` present and SAK UUIDs absent. Reset / setup mode = a SAK UUID present and
   `DATA_LAYER` absent (`WP5+:com/samsung/android/companionservice/connection/bluetooth/util/ConnectionUtil.java:320-334`;
   `WM:…/connectionmanager/util/BluetoothUuidUtil.java:184-194`). The plugin uses this to decide between
   "reconnect" and "watch was reset → unpair/re-setup". **VERIFIED**
3. **GW does nothing Bluetooth-related for a bonded watch.** It skips pairing and every problem check, and only
   launches the plugin (`WM:…/setupwizard/searching/WearableDeviceController.java:248-254,211-222`;
   `DeviceListFragment.java:360-377`). On non-Samsung phones it first does a 2 s LE scan to see whether the watch
   is advertising **setup mode**. If it is, GW removes the bond (the watch was reset)
   (`WearableDeviceController.java:100-142,157-167`). **VERIFIED**
4. **A bond belongs to one phone BT address, and the watch remembers that address.** The new-phone dialogue
   compares the watch's `stored_address` with the phone's adapter address (`WM:…/connectionmanager/communication/WatchDataManager.java:253-262`).
   Bond-loss recovery (re-bonding the *same* phone) is only reachable through the Samsung-phone account
   verification path. Non-Samsung phones never send account data (`WatchDataManager.java:369-372,519-527`).
   **VERIFIED** (phone side)
5. Consequence for us (**INFERRED**): to adopt a bond without OOBE, the GrapheneOS phone must already hold *the*
   bond the watch was provisioned with (same adapter address, same link key), and our app must then pass the
   watch's data-layer handshake in place of GMS. Whether the watch also pins the phone's **data-layer node ID**
   or other GMS identity is the decisive unknown (status Q1).

---

## 2. Watch-state signals available to a companion app

### 2.1 BLE advertisement (no connection needed)

Samsung manufacturer data (company ID 0x0075), parsed by `WM:…/connectionmanager/util/WatchMFFormat.java`:

| `purpose` byte | Meaning | `DeviceMode` | Code |
|---|---|---|---|
| 1 | SETUP_MODE (unprovisioned) | SETUP_MODE(1) | `WatchMFFormat.java:44,134-136` |
| 2 | AUTOCONNECTION_MODE | AC_MODE(2) | `:42` ; `DeviceMode.java:14` |
| 3 | AUTOCONNECTION_MODE2 | AC_SUPPORT_PHONE_SWITCHING_MODE(3) | `:43` ; `DeviceMode.java:15` |
| 4 | WEARING_MODE | AC_AUTO_SWITCHING_MODE(4) | `:47` ; `DeviceMode.java:16` |
| 5 | SWITCHING_MODE (ready for a new phone) | PHONE_SWITCHING_MODE(5) | `:45` ; `DeviceMode.java:17` |
| 17 / 21 | repairing / transferring | DEVICE_REPAIRING_MODE / DEVICE_TRANSFERRING_MODE | `DeviceMode.java:19-20,36-41` |

- `isAutoConnectionMode()` = plugin device && purpose != 1 (`WatchMFFormat.java:126-128`). `isSupportHFP()` =
  auto-connection && type bit 0x02 (`:138-140`). **VERIFIED**
- The purpose → `DeviceMode` mapping goes through `DeviceMode.getDeviceMode(purpose)` (`WatchMFFormat.java:109-112`).
  The 2/3/4 ↔ AC_* labels above are a straight numeric identity. The *semantic* match between the
  `WatchMFFormat.Purpose` names and the `DeviceMode` names is **INFERRED**.
- GW lists **unbonded** watches that advertise a non-setup purpose as "AC devices" (`DiscoveryManager.java:337-360`).
  A provisioned watch therefore keeps advertising with Samsung manufacturer data. **VERIFIED** (phone parser); the
  advertising cadence while connected is **UNKNOWN**.

### 2.2 SDP record (needs ACL; works on a bonded device)

| Predicate | Condition | Code | Used for |
|---|---|---|---|
| `BluetoothUuidUtil.isAutoConnectionMode` | `SAK_SECURE 0aa62597…` **absent** (result `FALSE`, not `NULL`) **and** `DATA_LAYER 5e8945b0…` present | `WM:…/util/BluetoothUuidUtil.java:184-194` (retries `getUuids()` up to 10×100 ms, `:104-142`) | called only at `PairingProblemChecker.java:160-162` for SmartSwitch-restored devices; **return value ignored** |
| `SetupModeManager.isSetupModeUUIDStatus` | `DATA_LAYER` absent **and** `SAK_INSECURE 0bb62597…` present | `WM:…/manager/SetupModeManager.java:46-67`; triggered by `fetchUuidsWithSdp()` + 10 s timeout (`:94-101`) | **dead code in GW** (never constructed) |
| plugin `ConnectionUtil.isSetupModeUUIDStatus` | (`SAK_INSECURE` or `SAK_SECURE` present) **and** `DATA_LAYER` absent; LG phones always false | `WP5+:…/connection/bluetooth/util/ConnectionUtil.java:320-334` | **live**: reconnect / reset detection (§4) |
| `BluetoothUuidUtil.checkDeviceRegion` | China UUID `1E4D4A34-…` present XOR phone is "China edition" | `BluetoothUuidUtil.java:39-49` | post-pairing gate (setup only) |

**VERIFIED** (all predicates). The claim that a provisioned Watch6 advertises exactly `{…, 5e8945b0…}` without
SAK UUIDs is **INFERRED** from these predicates and must be confirmed with an SDP dump of the user's watch (H1).

### 2.3 Locale record the phone publishes

GW registers an RFCOMM SDP record named "LocaleService" with UUID
`0075ab21-4a48-4b42-4841-<hex(lang_COUNTRY)>` whenever its wizard is shown
(`BluetoothUuidUtil.java:261-278`; `BasePluginStartActivity.java:358-361`). Nothing shows it is needed for
reconnection. It is a setup-time hint (INFERRED). Low priority to replicate.

---

## 3. Galaxy Wearable: what happens when a bonded watch is selected / launched

```
DeviceListFragment tap / app launch
  -> WearableDeviceController.processPairingWithLEScan(dev)               WearableDeviceController.java:264-279
       if (!Samsung phone || fromStub) && dev.isBonded && dev.isWatch
          && HostManager DB connectionStatus != 2:                        :157-167 ; HostManagerUtilsDBOperations.getConnectionStatus
            LE scan FIND_DEVICE for this address, mode SETUP_MODE, 2 s    :100-142, :37 (SCAN_UPDATE_TIMEOUT=2000)
              found && isSetupMode   -> register unpair receiver, isBonded=false, removeBond()  -> re-pair (setup)
              found && !isSetupMode  -> processPairing(found)
              not found              -> processPairing(dev)
  -> processPairing(dev): isBonded -> startPluginWithPairedDevice -> onPaired()   :248-254, :211-222
  -> DeviceListFragment.handleAfterPairedCheck -> PluginLauncher.launchPluginProcess  DeviceListFragment.java:360-377
       verifyPackagesEnabledForLaunch (plugin + China Wear OS app if "China edition")  PluginLauncher.java:134-154
       LAUNCHED -> plugin activity ;  else -> HMConnectFragment (download/install)
```

- No `PairingProblemChecker`, no SAK, no `createBond` on this path. **VERIFIED**
- The `is_bond_loss_recovery` and `phone_switching` extras are false here unless set by a transfer/BLR flow
  (`PluginActivityStarter.java:100-102`). **VERIFIED**
- GW does not open any socket to the watch for normal reconnection; it delegates to the plugin. **VERIFIED**
  (no connect call on this path)

---

## 4. Watch6 plugin: reconnection logic

`WP5+:com/samsung/android/companionservice/service/ConnectionCompanion.java` and
`WP5+:com/samsung/android/companionservice/connection/bluetooth/{ConnectionManager,ConnectionHandler,work/ConnectionWork}.java`

### 4.1 `ConnectionCompanion.connect(btAddress)` (`ConnectionCompanion.java:583-635`)

1. Clear the error-protection mode and mark `btAddress` as the activated device (`:588-594`).
2. Already `ConnectionState.BLUETOOTH` → return (and remember it for SDK restart) (`:595-604`).
3. `disableConnectionAll(btAddress)`: disable every *other* paired watch's GMS connection and drop CMC
   (`:424-445,605`). Then `restartAutoSwitch()` (`:606-608`).
4. Branch on the SDK's paired-watch map (`getPairedWatch()` ≈ `CompanionSdk…getWatchApi().getPairedWatches()`, `:540,610`):
   - **in SDK map** → `connectAfterWatchReset(addr, false)` (`:612-615`);
   - **not bonded at all** → `connectDeviceAtGalaxyWearable` → launches GW to set the watch up again
     (`:616-619`; `ConnectionManager.java:212-216`);
   - **bonded but unknown to the SDK** (e.g. "GMS data is empty") → if the SDK is not initialized,
     `recoveryConnection` (wait for SDK, `:525-537`); else `connectAfterWatchReset(addr, true)` (`:620-633`).

### 4.2 `connectAfterWatchReset` → SDP probe → enable (`ConnectionManager.java:154-168,198-210`)

- If the watch is ACL-connected **or** unknown to the SDK → `discoveryUUID()` = `fetchUuidsWithSdp()`.
- Otherwise → `ConnectionHandler.connectDevice` → `ConnectionWork.connectDevice` → `ConnectionCompanionLinker.enableConnection`
  (`WP5+:…/connection/bluetooth/work/ConnectionWork.java:43-46,84-90`) → `ConnectionCompanion.enableConnection`
  → SDK `Watch.enableConnection()` (`ConnectionCompanion.java:699-708`; interface `WP3+:com/google/android/libraries/wear/companion/watch/Watch.java:41-43`)
  → GMS `enableConnection(configName)` (`C0488Xe.java:181-182` → `J.g`, `J.java:18-25`). **VERIFIED**

### 4.3 `ConnectionHandler.onBluetoothDeviceUUIDUpdated` (`ConnectionHandler.java:460-514`)

| SDP result | manual connect requested? | Action | Code |
|---|---|---|---|
| setup-mode UUIDs | yes | `unpairWork.onSetupModeDeviceFound(device)` (unpair → re-setup) | `:485-490` |
| setup-mode UUIDs | no | drop "auto connection mode" flag, `disableConnection` | `:491-496` |
| provisioned UUIDs | yes | `connectionWork.connectDevice()` → GMS `enableConnection` | `:497-505` |

**VERIFIED.** A factory-reset watch is detected **purely from SDP**: it publishes SAK UUIDs and no
`DATA_LAYER`.

### 4.4 Everything else the plugin does once connected (not required for the link itself)

- `initializeAfterConnected(watch)`: Wi-Fi Direct client and Samsung data-layer messenger (`ConnectionCompanion.java:514-523`).
  The messenger uses `/wcs_extension/internal/connection` and `/w_module_sec_watch_setting/bluetooth` with JSON
  `{msgId, msgType(0 GET,1 SET,3 RESPONSE,4 NOTIFY), sender(mobile|watch), data}` and msgIds
  `connection_feature_exchange`, `manufacturer_data`, `set_device_activation`, `set_disconnect_bluetooth_profiles_all`,
  `set_mobile_network_suspended`, `cloud_sync_alive_status`, `set_cloud_sync_setting`, `package_update_message`
  (`WP:com/samsung/android/companionservice/connection/bluetooth/define/Constants.java:17-66`;
  `WP5+:…/connection/bluetooth/datalayer/ConnectionMessenger.java:296,341,448,550,573,586,605`). **VERIFIED**
  (constants and call sites). Whether the watch *requires* any of them before treating the phone as connected
  is **UNKNOWN** (S0.1 / H2).
- HFP connection management (`ConnectionHandler.requestConnectHFP`, `HandsFreeProfileWork`), auto-switch, CMC,
  cloud sync. Not part of data-layer adoption. VERIFIED (presence).

---

## 5. GMS's role, i.e. what we must replace

The `ConnectionConfiguration` created at setup (`C1430pC.java:731-759`; field names in `WP3+:com/google/android/gms/wearable/O.java:29-70`):

| Field | Value set by SDK | Meaning (from field name) |
|---|---|---|
| name (`a`) | paired device name | — |
| address (`b`) | watch BT address | — |
| type (`c`) | `5` | transport type; numeric semantics **UNKNOWN** |
| role (`d`) | `1` | phone role; **UNKNOWN** whether client or server |
| connectionEnabled (`e`) | `true` | — |
| dataItemSyncEnabled (`n`) | `!setupState.o` | INFERRED: off for some restricted modes |
| connectionRestrictions (`o`) | from `ConnectionParams` when the connection-type model applies | `C1430pC.java:745-749` |
| maxSupportedRemoteAndroidSdkVersion (`r`) | `35` | — |
| skipConnectingIfDeviceNotBonded (`t`) | `ConnectConfiguration.getSkipConnectIfNotBonded()` | — |
| removeConnectionWhenBondRemovedByUser (`p`) | only if GMS ≥ 25.15.00 | `C1430pC.java:755-758`; `AbstractC0383Se.java:14-18` |

Our app has to do what GMS does with this config: keep (re)connecting the RFCOMM data-layer link to the bonded
watch, run the data-layer handshake as the phone node, and serve the paths the watch uses. The wire protocol is
S0.1's scope. The RFCOMM UUID/role GMS uses is S0.3's scope (microG PR #3473 uses `a3c87500-8ed3-4bdf-8a39-a01bebede295`,
`analysis/pr_play-services-wearable_core_src_main_java_org_microg_gms_wearable_BluetoothConnectionThread.java:58`).
The watch-side SDP UUID that the Samsung code uses as the "data layer present" marker is `5e8945b0-9525-11e3-a5e2-0800200c9a66`.
Which of the two UUIDs the watch actually *listens* on, and in which role, is **UNKNOWN** (status Q2).

---

## 6. Adopting an existing bond: requirements checklist for our app

| # | Requirement | Basis | Label |
|---|---|---|---|
| R1 | The phone must hold the BR/EDR bond the watch was provisioned with. A different phone (new BT address) can only get a new bond via watch-side "connect to new phone" (purpose 5) or a factory reset. | `WatchDataManager.java:253-262` (watch stores `stored_address`); transfer flow `setup-flow.md` §7 | VERIFIED (phone code) / INFERRED (watch policy) |
| R2 | Before connecting, probe the watch: `fetchUuidsWithSdp()`. If a SAK UUID is present and `5e8945b0…` absent → the watch was reset → adoption impossible, a full setup is needed. | `ConnectionUtil.java:320-334`; `ConnectionHandler.java:460-514` | VERIFIED |
| R3 | Optionally use LE advertising as a cheap pre-check: purpose 1 = reset; 2/3/4 = provisioned; 5 = waiting for a new phone. | `WatchMFFormat.java:41-47,126-136` | VERIFIED (parser); watch behavior INFERRED |
| R4 | Replace GMS: open/accept the data-layer RFCOMM, then perform the data-layer handshake with the identity the watch expects. | `C1430pC.java:728-787` (GMS owns the link); peer node ID is returned by GMS on success (`WP3+:com/google/android/libraries/wear/companion/setup/WatchConnectionSetupStep.java:177-221` → `Status.Success(peerId)`) | VERIFIED (that GMS owns it) / **UNKNOWN** (identity pinning) |
| R5 | No Samsung/GMS component on the phone should be left to act on the same watch. The plugin may `removeBond` on reset detection or OOBE errors (`SetupWizardActivity.java:1221-1260`), and GW removes the bond on region mismatch or a setup-mode rescan. | cited | VERIFIED |
| R6 | (Optional, Samsung features) answer `/wcs_extension/internal/connection` messages (`connection_feature_exchange`, `manufacturer_data`, …). | §4.4 | VERIFIED (exists) / UNKNOWN (required?) |
| R7 | (Optional) connect HFP for calls, as GW does after pairing (`WearOSWatchPairingFragment.java:236-239`) and the plugin does on reconnect (`ConnectionManager.connectHFP`, `ConnectionManager.java:218-221`). | cited | VERIFIED |
| R8 | (Optional) CDM association, for background-start privileges, mirroring GW (`WearOSWatchPairingFragment.java:240-247`) and the SDK `COMPANION_DEVICE_MANAGER_ASSOCIATION` step. | cited | VERIFIED (stock does it) |

### 6.1 Practical bond-acquisition options (for S3.1, not decided here)

- **(a) Same-phone, temporary-GMS provisioning (INFERRED, untested).** Android BT bonds are adapter-wide, not
  per app. If the watch is provisioned once from *this* phone by the stock GW + plugin + GMS, then the bond
  (R1) survives removing those apps. Only R4 remains. On GrapheneOS that could mean a temporary sandboxed-Play
  setup, and the project's "zero GMS" goal would apply from then on. Whether bonds made while another profile
  is active stay usable from the owner profile is **UNKNOWN**. This option also conflicts with GW gates G3–G5
  unless GMS is genuinely present during setup.
- **(b) Watch-initiated "connect to new phone" from a stock phone**, then pairing our app as a plain BT device
  while the watch advertises purpose 5. The watch then expects the phone-switching OOBE (Google
  `PHONE_SWITCHING` step over the data layer) to complete (`GoogleResetSetupStepManager.java:78-89`). Without it,
  the watch may stay in switching mode or abort and reset (`SetupEngine.abort` default `resetWatch=true`,
  `WP:…/setup/SetupEngine.java:461-485`). **INFERRED**; this is effectively path (b) of the plan, a full
  provisioning emulation.
- **(c) Bond-loss recovery** is reachable only through Samsung-phone account verification (`WatchDataManager.java:263-302`).
  It is unavailable to a non-Samsung phone (`:519-527`). **VERIFIED**

---

## 7. Timers and constants relevant to reconnection

| Item | Value | Code |
|---|---|---|
| GW rescan of a bonded watch for setup mode | 2 s | `WearableDeviceController.java:37,142` |
| `haveUUID` retry | 10 × 100 ms | `BluetoothUuidUtil.java:24,26,111-127` |
| `SetupModeManager` SDP timeout (dead code) | 10 s | `SetupModeManager.java:94-101` |
| plugin restart-loop protection | ≥5 restarts/min → error-protection mode | `WP5+:…/connection/bluetooth/ConnectionManager.java:179-187` |
| SDK setup heartbeat | 10 s interval / 30 s timeout (setup only) | `WP:…/setup/SetupEngine.java:24-26` |
| LE discovery timeouts | FIND_DEVICE 5 s, BACKGROUND_FIND 50 s, MODE_CHANGE 50 s, list 30 s | `DiscoveryManager.java:40-46,239-261` |
