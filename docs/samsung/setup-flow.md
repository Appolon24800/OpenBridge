# Samsung companion setup / pairing flow — Galaxy Watch6 Classic (S0.2)

Reconstructed from the decompiled Galaxy Wearable app (`com.samsung.android.app.watchmanager`, "GW")
and the Galaxy Watch6 plugin (`com.samsung.wearable.watch6plugin`, "plugin"), which embeds
Google's Wear OS companion SDK (`com.google.android.libraries.wear.companion`, "SDK").

Companion doc: [`reconnect-flow.md`](reconnect-flow.md) (adopting an existing bond).

---

## 0. Sources, citation format, evidence labels

| Prefix | Location | Notes |
|---|---|---|
| `WM:` | `analysis/jadx-watchmanager/sources/` | Galaxy Wearable, complete jadx output |
| `WP:` | `analysis/jadx-watch6plugin/sources/` | plugin, **original output — incomplete** |
| `WP5+:` | supplemental jadx of plugin `classes5.dex` | Samsung `companionservice` code missing from `WP:` |
| `WP3+:` | supplemental jadx of plugin `classes3.dex` | Google Wear companion SDK internals missing from `WP:` |

**Why the supplement:** the existing `analysis/jadx-watch6plugin/` is a partial decompile. `classes5.dex`
references 6,626 `com/samsung/android/companionservice/*` classes, but only ~1,600 files from it are present.
Missing classes include `WRCompanionService`, `SetupWizardActivity`, every `Google*SetupStepManager`,
`ConnectionCompanion`, and almost all of the SDK's `gms/internal/wear_companion/*` implementation. I regenerated
those two dex files into my session scratchpad, read-only on the APK, so **`WP5+`/`WP3+` files are not in the
project tree**. Reproduce with (jadx 1.5.6):

```sh
unzip -o downloads/com.samsung.wearable.watch6plugin.apk classes3.dex classes5.dex -d <out>/dex
jadx -j 6 --no-res --show-bad-code -d <out>/jadx5 <out>/dex/classes5.dex   # -> WP5+  (4,203 files)
jadx -j 6 --no-res --show-bad-code -d <out>/jadx3 <out>/dex/classes3.dex   # -> WP3+  (9,621 files)
```
`WP5+`/`WP3+` paths below are relative to `<out>/jadxN/sources/`. Line numbers are 1-based lines in the jadx
output files (the files contain long `@Metadata` lines; counts include them).

**Evidence labels**
- **VERIFIED**: read directly in the cited code.
- **INFERRED**: reasoned from cited code, but not proven end-to-end. Examples: runtime values, behavior on the
  watch side, or behavior inside GMS.
- **UNKNOWN**: the code does not answer it, or the answer is in code we do not have (watch firmware, GMS Core).

---

## 1. Key findings (TL;DR)

1. **GW's minimum-GMS-version gate is skipped on a GMS-less phone.** `problemCheckBeforePairing` only compares
   GMS versions when the phone is *not* "China edition" **and** Play Store is enabled
   (`WM:com/samsung/android/app/watchmanager/setupwizard/pairing/PairingProblemChecker.java:175-179`). On a
   non-Samsung phone, "China edition" is defined as "GMS missing or disabled"
   (`WM:com/samsung/android/app/global/utils/GoogleRequirementUtils.java:21-29,40-45`). So a GrapheneOS phone with
   no GMS is classified as **China edition**, and the version gate never runs. **VERIFIED**
2. **The gate that *does* fire is a region XOR check after bonding.** `checkDeviceRegion = isChinaEdition(phone) XOR
   watchAdvertisesChinaUUID` (`WM:…/connectionmanager/util/BluetoothUuidUtil.java:39-49`). For a global watch and a
   GMS-less phone this returns true, so GW reports `WEAR_OS_NOT_SUPPORTED_PHONE` and **removes the fresh bond**
   (`PairingProblemChecker.java:156-158`, `PairingFragment.java:919-931`). **VERIFIED** (the watch-side UUID set is
   INFERRED; see Q in status).
3. **GMS-less also turns on China-only package requirements.** GW adds `com.google.android.wearable.app.cn` (the
   China Wear OS app) to the download set, and requires it to be *enabled* before it will launch the plugin
   (`DownloadPackageResolver.java:74-82`, `b7/k.java:156-166`, `PluginLauncher.java:134-154`). **VERIFIED**
4. **The SAK/GAK attestation channel is never used from a non-Samsung phone on Android 13+.**
   `VerificationManager.isSupportSAKVerify()` returns false when `!isSamsungDevice && SDK_INT >= 33`
   (`WM:…/twatchmanager/sak/VerificationManager.java:378-386`). The stock flow then calls a plain
   `BluetoothDevice.createBond()` (`PairingFragment.java:1141-1164`, `DevicePairingManager.java:33-49`). Neither
   SAK UUID needs to be touched for pairing from GrapheneOS. **VERIFIED**
5. **The hard dependency on GMS is in the plugin, not GW.** The SDK's `WatchConnectionSetupStep` implementation
   builds a `com.google.android.gms.wearable.ConnectionConfiguration` for the bonded watch and calls GMS
   `putConfig(...)` (`WP3+:com/google/android/gms/internal/wear_companion/C1430pC.java:728-787`). After that,
   **GMS opens and owns the data-layer link** and returns a `peerNodeId`. With no GMS this step fails with
   `Error.API_ERROR` / `GMS_API_CREATE_CONNECTION_CONFIG_ERROR` (`C1430pC.java:722-723,783-786`). **VERIFIED** for
   the phone side. The socket-level behavior inside GMS is **UNKNOWN** here (see S0.1/S0.3, microG PR).
6. **"Connect to new phone" is not a factory reset when it succeeds as a *transfer*.** GW runs a BLE-GATT JSON
   mode-change dialogue with the already-set-up watch (`RESET` / `NEW_PHONE` / `BOND_LOSS_RECOVERY`). The watch
   then re-advertises in phone-switching mode and is re-bonded. The plugin runs a reduced "reset/phone-switching"
   OOBE (`GoogleResetSetupStepManager`). For **non-Samsung phones** GW skips the crypto/account check entirely and
   only asks the watch to show a popup that depends on its own status (`WatchDataManager.java:369-372,519-527`).
   The user must then act on the watch (reset, or transfer). **VERIFIED** (phone side).

---

## 2. Actors

| Actor | Package / class | Role in setup |
|---|---|---|
| GW wizard | `WM:com/samsung/android/app/watchmanager/setupwizard/**` | discovery, problem checks, BR/EDR bonding, HFP/CDM, plugin download + enable + launch |
| GW connection manager | `WM:com/samsung/android/app/twatchmanager/connectionmanager/**` | LE scanning, manufacturer-data parsing, BLE GATT mode-change channel |
| GW SAK | `WM:com/samsung/android/app/twatchmanager/sak/**` | optional attestation before bonding (Samsung phones / old non-Samsung) |
| Plugin OOBE | `WP5+:com/samsung/android/companionservice/oobe/**` | wizard UI, chooses step manager per mode, adds Samsung custom steps |
| Google companion SDK | `WP3+:com/google/android/libraries/wear/companion/**` + `gms/internal/wear_companion/**` | `SetupEngine` step machine; talks to GMS Wearable |
| GMS Wearable | `com.google.android.gms` (not in our APKs) | owns the data-layer connection (`ConnectionConfiguration`) |

**Watch6 device rule** (the table entry that drives most GW decisions). `WM:b7/l.java:54-58`:
`new k("com.samsung.wearable.watch6plugin", "Galaxy Watch6 Manager", "Galaxy Watch6", "153", null, WEAR_OS_WATCH,
false, 29, 0,0,0, …, 231715000, "com.samsung.android.companionservice.service.WRCompanionService", 764625193L, …, 2522532)`.
"Galaxy Watch6 Classic" reuses it via `k.a(...)` (`b7/l.java:56`). The synthetic constructor
(`WM:b7/k.java:209-211`) and the flag word `2522532` map this to:
packageName=`com.samsung.wearable.watch6plugin`, defaultSizeMB=`153`, detailType=`WEAR_OS_WATCH` (`b7/i.java:63-64`),
**minSdk=29**, maxSdk sentinel `1000`, **minGMS=`231715000`** (field `f4152t`, printed as `minGMS=` in
`b7/k.java:201-202`), enabledCheckingComponentName=`…companionservice.service.WRCompanionService`, and
`f4155w=764625193` (min version of the China Wear OS app, used at `CNDownloadHelper.java:55`). **VERIFIED**
(the bit-flag decoding is mechanical, from `b7/k.java:209-211`).

---

## 3. Setup state machine

```
 [W0] SetupWizardWelcomeActivity / WelcomeFragment
       | registerUUIDLanguage() -> phone publishes RFCOMM SDP record "LocaleService"
       |   (non-Samsung phone -> DeviceListFragment; Samsung -> easy-pairing scan)
       v
 [W1] DeviceListFragment  (LE scan, Samsung mfr-id 0x0075, WatchMFFormat parse)
       | user taps device -> WearableDeviceController.processPairing()
       +-- isBonded ------------------------------------------------> [W7] (launch plugin, no pairing)
       +-- WearOS && !setupMode && !bonded && !switchingMode -------> [T0] WatchTransferFragment  (sec. 7)
       +-- otherwise (setup-mode watch) ----------------------------> [W2]
 [W2] WearOSWatchPairingFragment (extends PairingFragment)
       | problemCheckBeforePairing()   --problem--> PairingFailDialog / GMS-update dialog -> back to [W1]
       v
 [W3] startCreateBond()
       +-- isSupportSAKVerify()  (Samsung phone, or non-Samsung SDK<33)
       |      SAK/GAK exchange on RFCOMM 0bb62597 (insecure) -> connect RFCOMM 0aa62597 (secure) => BR/EDR bonding
       +-- else: BluetoothDevice.createBond()  (GrapheneOS path)
       |   ACTION_PAIRING_REQUEST: Samsung phone shows its own passkey UI; non-Samsung -> system dialog
       v
 [W4] BOND_BONDED -> wait for SDP UUIDs (<=3 s) -> problemCheckAfterPairing()
       |   region XOR check  --mismatch--> WEAR_OS_NOT_SUPPORTED_PHONE + removeBond -> [W1]
       v
 [W5] (WearOS) connectHFP(); optional CDM association; non-Samsung may show "download details"
       v   animation end
 [W6] HMConnectFragment: resolve packages -> download/install (Play / Galaxy Store) -> providers
       -> ConnectionCoordinator: enable plugin (disable other plugins if needed)
       v
 [W7] PluginActivityStarter: launch plugin activity with extras (device_address, phone_switching, is_bond_loss_recovery, ...)
       v
 [P0] plugin SetupWizardActivity: checkMode() -> NORMAL / B2B / PHONE_SWITCHING / PHONE_SWITCHING_BG / KIDS
       | PreSteps: (family) / Samsung account / Samsung TnC or China TnC
       v
 [P1] GoogleSetupStepManager -> SetupEngine (Google SDK) built for the already-bonded BluetoothDevice
       | ... CDM association, BT permission ...
       v
 [P2] WATCH_CONNECTION: GMS putConfig(ConnectionConfiguration) -> GMS data-layer link -> peerNodeId
       | time sync, locale sync, tether config, watch ready, capability exchange (Samsung)
       v
 [P3] FACTORY_RESET_PROTECTION, accounts, restore, app install, Samsung custom steps, ...
       v
 [P4] ExitSetupStep -> OOBE finished
```

### 3.1 GW states with code anchors

| State | Screen | Code (GW) | What happens | Evidence |
|---|---|---|---|---|
| W0 | Welcome | `SetupWizardWelcomeActivity.java:652,715`; `welcome/WelcomeFragment.java:772,836-844`; `activity/BasePluginStartActivity.java:358-361` | registers the locale SDP record; non-Samsung phones go to `DeviceListFragment` (`WelcomeFragment.java:837-839`) | VERIFIED |
| W1 | Device list | `searching/DeviceListFragment.java:119,290,293`; `connectionmanager/manager/DiscoveryManager.java:449-452`; `scanner/BluetoothLEScanner.java:28-46` | non-SEP phones use `ScannerMode.DEVICE_LIST_DEVICE_ID`: LE scan with manufacturer-data filter IDs `117` and `29952` (0x0075 / 0x7500), `SCAN_MODE_LOW_LATENCY`. Mfr data parsed by `DeviceManager.getWearableDevice` → `WatchMFFormat` | VERIFIED |
| W1→ | (routing) | `searching/WearableDeviceController.java:248-262,177-196` | bonded → `startPluginWithPairedDevice`; WearOS needing reset → `WatchTransferFragment`; else → `WearOSWatchPairingFragment` | VERIFIED |
| W2 | Pairing / "Connecting" | `pairing/PairingFragment.java:1229-1240,1012-1021,530-544` | pre-pairing problem check; `NO_PROBLEM` → `startCreateBond()` | VERIFIED |
| W3 | Pairing (passkey) | `PairingFragment.java:1126-1165,161-207`; `twatchmanager/manager/DevicePairingManager.java:33-91` | SAK verify or `createBond()`; on Samsung phones the app intercepts `PAIRING_REQUEST` (variant 2 → own passkey UI). On non-Samsung phones the receiver does nothing (`PairingFragment.java:170`), so the system pairing dialog is used | VERIFIED |
| W4 | (bonded) | `PairingFragment.java:140-158,708-718,441-455` | `BOND_BONDED` with UUIDs → `handleAfterPaired`; no UUIDs → wait `ACTION_UUID` up to 3 s, then proceed anyway | VERIFIED |
| W5 | post-pair | `pairing/WearOSWatchPairingFragment.java:229-247`; `PairingFragment.java:880-911` | `BluetoothApiUtil.connectHFP` for WearOS; CDM unified-permission association if supported; non-Samsung phones may show `SHOW_DOWNLOAD_DETAILS` | VERIFIED |
| W6 | Download / install / "Connecting" | `downloadinstall/HMConnectFragment.java:322-418,484-489`; `DownloadInstallCoordinator.java:250-316`; `ConnectionCoordinator.java:116-181,223-230` | section 8 | VERIFIED |
| W7 | (launch) | `HMConnectFragment.java:118-130`; `launch/domain/PluginLauncher.java:95-131`; `twatchmanager/update/PluginActivityStarter.java:33-45,88-124` | launches plugin with extras | VERIFIED |

(All `WM:` paths above are under `com/samsung/android/app/watchmanager/setupwizard/` unless they start with `twatchmanager/` or `connectionmanager/`. Those two are under `com/samsung/android/app/twatchmanager/`.)

### 3.2 Plugin states with code anchors

| State | Code | What happens | Evidence |
|---|---|---|---|
| P0 | `WP5+:com/samsung/android/companionservice/oobe/SetupWizardActivity.java:1586-1594` | reads `device_address`, `phone_switching`, watch SDK version from the launch intent | VERIFIED |
| P0 | `SetupWizardActivity.java:519-549` (`checkMode`) | B2B model → `B2B_MODE`; `phone_switching` → `PHONE_SWITCHING_MODE`; kids → `KIDS_MODE` (watch SDK > 33); else `NORMAL_MODE` | VERIFIED |
| P0 | `SetupWizardActivity.java:715-735` (`init`) | `checkPlayServices()` (log only, sec. 5); if a previous OOBE for this address was started and not finished → `ERROR_RESET` dialog | VERIFIED |
| P0 | `SetupWizardActivity.java:759-778` | PreSteps: family-watch pages (kids), Samsung account + verification, then TnC: **China TnC if `isChinaPhoneByGoogleLogic`**, else Samsung TnC | VERIFIED |
| P1 | `WP5+:…/oobe/GoogleSetupStepManager.java:75-103` | picks `GoogleB2CSetupStepManager` / `GoogleFamilyB2CSetupStepManager` / `GoogleB2BSetupStepManager` / `GoogleResetSetupStepManager` (phone switching) / `GoogleResetBGSetupStepManager` / `GoogleKidsModeSetupStepManager` | VERIFIED |
| P1 | `WP5+:…/oobe/GoogleB2CSetupStepManager.java:127-139` | `CompanionSdk…getSetupApi().createSetupEngineBuilder(remoteDevice)`, then inserts Samsung steps: after `COMPANION_DEVICE_MANAGER_ASSOCIATION` → BatteryOptimize; after `WATCH_CONNECTION` → ChinaDelta TnC, `FACTORY_RESET_PROTECTION`, Accessibility; after `APP_INSTALL` → BNR/SmartSwitch restore, action button, wrist, font, health steps, wallet, suggested reply, SOS, China services notice, watch-app permissions, eSIM, DataSync | VERIFIED |
| P1 | `GoogleB2CSetupStepManager.java:80-118` | step → handler: UI-navigated steps (`BluetoothPermission`, `WatchConnection`, `FactoryResetProtection`, `AppInstall`, Samsung custom); auto-handled (`TermsOfService`, `CompanionDeviceManager`, `GoogleAccounts`, `Permission`, `LockScreen`, `CdmPermissionSyncConsent`, `Exit`); ignored (`DisableBatteryOptimization`, `NotificationAccess`, `Restore`) | VERIFIED |
| P1 | SDK step list `WP:com/google/android/libraries/wear/companion/setup/StepType.java:24-57` | `CHINA_PERSISTENT_SERVICE, TERMS_OF_SERVICE, …, DISCOVERY, PAIRING, COMPANION_DEVICE_MANAGER_ASSOCIATION, ESIM_SETUP, CDM_DISCOVERY, EMULATOR_CONNECTION, WATCH_CONNECTION, PHONE_SWITCHING, RESTORE, RESUME_SETUP_INITIALIZATION, GMS_CHECK_IN, FACTORY_RESET_PROTECTION, WIFI_CONNECTION, GOOGLE_ACCOUNTS, PARENTAL_CONTROLS, WATCH_ORIENTATION, APP_INSTALL, GOOGLE_PAY, GOOGLE_ASSISTANT, CDM_PERMISSION_SYNC_CONSENT, LOCK_SCREEN, DISABLE_BATTERY_OPTIMIZATION, NOTIFICATION_ACCESS, CALENDAR/CONTACTS/PHONE/SMS_PERMISSION, DAY_ZERO_OTA_UPDATE, DONE` | VERIFIED (enum). Which of these are active for a given engine is **INFERRED** |
| P1 | — | `DISCOVERY`/`PAIRING` are presumably skipped because the engine is built *for an already-bonded device* (`createSetupEngineBuilder(BluetoothDevice)`, `WP:…/setup/SetupApi.java:12-16`) | INFERRED |
| P2 | `WP3+:com/google/android/gms/internal/wear_companion/C1430pC.java` (impl of `WatchConnectionSetupStep`) | `checkOldConnectionConfig` / `removeOldConnectionConfig` (`:240-252,282-335`), `createConnectionConfig` + `putConfig` (`:728-787`), `waitForWatchReady` (`:853-960`), then `syncTimeOnWatch`, `syncLanguageOnWatch`, `setTetherConfigOnWatch`, `getSetupCapabilities`, `recordWatchSpecificOptins`, `refreshWatchApi` (trace names via `U9.a("WatchConnectionStep::…")`) | VERIFIED (names and order of calls); semantics INFERRED |
| P2 | `WP5+:…/oobe/steps/google/GoogleWatchConnectSetupFragment.java:212-228` | on `Status.Success(peerId)` → Samsung `requestCapabilityExchange()`; on `Failed` → `sendTimer(0)` (error path) | VERIFIED |
| P4 | `WP:com/samsung/android/companionservice/oobe/datalayer/SetupWizardExchangeConst.java:11-14` | data-layer paths `/w_module_sec_setupwizard/oobe_setup/complete` and `/w_module_sec_setupwizard/oobe_setup/frp` | VERIFIED (constants). Who sends them, and when, is INFERRED |

---

## 4. Wizard step ↔ Bluetooth / protocol phase

The prompt's assumed order was "SDP discovery → bonding → SAK handshake → data layer". The code shows a
different order. **SAK, when used, runs *before* bonding**: the insecure RFCOMM exchange comes first, and the
secure RFCOMM connect is what *triggers* bonding. The data layer comes only after the plugin is installed and
launched.

| # | Wizard screen (state) | BT / protocol phase | Transport & identifiers | Evidence |
|---|---|---|---|---|
| 0 | Welcome (W0) | phone **publishes an SDP record** carrying its locale | RFCOMM server `listenUsingRfcommWithServiceRecord("LocaleService", 0075ab21-4a48-4b42-4841-<hex(lang_COUNTRY)>)` (`WM:…/connectionmanager/util/BluetoothUuidUtil.java:22,261-278`) | VERIFIED (phone side). That the watch reads it is INFERRED |
| 1 | Device list (W1) | **LE advertisement scan** | mfr ID 0x0075; payload byte map in `WatchMFFormat.java:29-99` (sec. 4.1) | VERIFIED |
| 2 | Pairing start (W2→W3) | (optional) **SDP lookup + SAK/GAK attestation** | RFCOMM insecure `0bb62597-f040-42ef-82e4-0314fdfb7478` (`WM:…/sak/BluetoothInsecureManager.java:28,46`), framing `[u16 len+4][u8 type][u8 more][≤986 B]` (`:349-381`) | VERIFIED. **Not executed from GrapheneOS** (finding 4) |
| 3 | Pairing (passkey) (W3) | **BR/EDR SSP bonding** | SAK path: secure RFCOMM connect to `0aa62597-…` forces authentication (`BluetoothSecureManager.java:29-39,50-70`). Non-SAK path: `createBond()` / `createBond(TRANSPORT_BREDR)` on SDK ≥ 37 (`DevicePairingManager.java:39-48`) | VERIFIED |
| 4 | Pairing done (W4) | **SDP service discovery** of the watch (cached UUIDs) | `ACTION_UUID`; `BluetoothDevice.getUuids()` read by the region check (`BluetoothUuidUtil.java:202-211`) | VERIFIED |
| 5 | Post-pair (W5) | **HFP** profile connect; **CDM** association | `BluetoothApiUtil.connectHFP` (`WearOSWatchPairingFragment.java:236-239`); `CDMUnifiedPermissionHelper.requestCDMUnifiedPermissions` (`:244-246`) | VERIFIED |
| 6 | Download/install (W6) | none (package management only) | — | VERIFIED |
| 7 | Plugin "Connecting to watch" (P2) | **data-layer connection established by GMS** | `ConnectionConfiguration{name, address, type=5, role=1, enabled=true, dataItemSync=!x, restrictions?, maxSupportedRemoteAndroidSdkVersion=35, skipConnectingIfDeviceNotBonded, removeConnectionWhenBondRemovedByUser?}` → `putConfig` (`C1430pC.java:731-767`; field names from `WP3+:com/google/android/gms/wearable/O.java:29-70`, `ConnectionConfiguration.java:122-160`). Watch advertises `5e8945b0-9525-11e3-a5e2-0800200c9a66` ("DATA_LAYER") in SDP once set up (sec. 6.3) | VERIFIED (config). The RFCOMM UUID and role GMS actually uses are **UNKNOWN** here (see S0.3; microG PR uses `a3c87500-…`) |
| 8 | Plugin OOBE remainder (P2–P4) | **data-layer messages / channels** | e.g. SDK "setup channel" (`setupChannelController`, `C1430pC.java:65,936-940`); Samsung paths `/wcs_extension/internal/connection`, `/w_module_sec_watch_setting/bluetooth` (`WP:com/samsung/android/companionservice/connection/bluetooth/define/Constants.java:21-22`); OOBE paths above | VERIFIED (constants). Payloads UNKNOWN (S0.1) |

### 4.1 LE advertisement payload (`WatchMFFormat`)

`WM:com/samsung/android/app/twatchmanager/connectionmanager/util/WatchMFFormat.java`. The input is normalized
with the AD header `[len, 0xFF, 0x75, 0x00]` (`ManufacturerUtil.java:16-31`), so the offsets below count that
header:

| Offset | Meaning | Code |
|---|---|---|
| 4 | format version, must be `1` | `:64` |
| 5–6 | `0x00`, serviceId | `:65-67` |
| 7–8 | `0x00`, pluginId; plugin device iff serviceId==2 && pluginId==1 | `:68-73` |
| 9 | **purpose**: 1 SETUP, 2/3 AUTOCONNECTION, 4 WEARING, 5 SWITCHING (also 17 repairing, 21 transferring via `DeviceMode`) | `:41-47,75`; `DeviceMode.java:12-20,35-59` |
| 10 | type flags: `0x02` supports HFP; `0xFF` → device ID present | `:23-26,77,118-120,138-140` |
| 13–14 | device ID | `:80-82` |
| 15 | device category (if >30 treated as OS version) | `:83-89` |
| 16 | OS version | `:90-92` |

`isSetupMode` = plugin device && purpose==1; `isAutoConnectionMode` = plugin device && purpose != 1
(`:126-136`). Easy pairing only accepts setup-mode, unbonded devices with RSSI ≥ −70
(`DiscoveryManager.java:376-408`). **VERIFIED**

---

## 5. Every GMS (and GMS-adjacent) gate

### 5.1 Galaxy Wearable

| # | Gate | Code | Condition → effect | On GrapheneOS, no GMS, no Play Store | Evidence |
|---|---|---|---|---|---|
| G1 | **min GMS version** | `WM:…/setupwizard/pairing/PairingProblemChecker.java:175-179`; `WM:…/global/utils/GoogleRequirementUtils.java:54-58` | WearOS && !tablet && !isChinaEdition && PlayStoreAvailable && `versionCode(com.google.android.gms) < rule.minGMS(=231715000)` → `WEAR_OS_NEED_TO_GMS_UPDATE` → "Update GMS" dialog that opens Play (`WearOSWatchPairingFragment.java:108-114,129-188,219-227`; deeplink `GoogleRequirementUtils.java:9`) | **skipped** (isChinaEdition = true; Play Store also absent) | VERIFIED |
| G2 | **GMS existence/enabled → "China edition"** | `GoogleRequirementUtils.java:18-45` | non-Samsung: China iff `hasSystemFeature("com.google.android.feature.services_updater")` **or** !(`com.google.android.gms` exists **and** enabled). Samsung: CSC-based (`PlatformUtils.isSamsungChinaModel`) | **true** | VERIFIED |
| G3 | **region XOR** (post-bond) | `WM:…/connectionmanager/util/BluetoothUuidUtil.java:27-28,39-49,202-211`; `PairingProblemChecker.java:156-158` | `isChinaEdition(phone) XOR watch SDP UUIDs contain 1E4D4A34-70A0-0708-6AAC-2343A45596ED` (non-Samsung also checks the byte-reversed form) → `WEAR_OS_NOT_SUPPORTED_PHONE`; `PairingFragment.handleProblemAfterPaired` shows the dialog **and `removeBond`** (`PairingFragment.java:919-931`) | **fires for a global watch** → bond removed | VERIFIED (phone logic). That a global Watch6 lacks the China UUID is INFERRED |
| G4 | China Wear OS app download | `WM:…/setupwizard/downloadinstall/DownloadPackageResolver.java:74-82`; `utils/CNDownloadHelper.java:44-60` | WearOS && isChinaEdition → add `com.google.android.wearable.app.cn` to download (or update) set; min version from rule `f4155w` | **fires** | VERIFIED |
| G5 | China Wear OS app must be enabled to launch plugin | `WM:b7/k.java:156-166`; `WM:…/setupwizard/launch/domain/PluginLauncher.java:134-154` | required packages = plugin + (WearOS && isChinaEdition ? `com.google.android.wearable.app.cn`) and all must be enabled, else `INSTALL_REQUESTED` | **fires** (unless that app is installed and enabled) | VERIFIED |
| G6 | Play Store as installer | `WM:…/global/utils/PlatformUtils.java:337-350`; `DownloadInstallCoordinator.java:250-266` | non-Samsung && `com.android.vending` exists && GW was installed by Play → plugin download via Play; else Galaxy Store path (`checkDownloadViaGalaxyStore`) | Galaxy Store path (INFERRED to fail without Samsung store). **Bypassed if the plugin is already installed** (empty download set → providers only, `DownloadInstallCoordinator.java:255-258`) | VERIFIED / INFERRED |
| G7 | vendor deny-list | `PairingProblemChecker.java:172`; `PlatformUtils.java:55,305-315` | manufacturer `HUAWEI` → not supported (not GMS-related) | n/a | VERIFIED |
| G8 | dialog wording | `pairing/PairingFailDialogFragment.java:37-40` | `WATCH_RESET_NEEDED` becomes "transfer or reset" only if !isChinaEdition | cosmetic | VERIFIED |
| G9 | misc China/GMS checks | `twatchmanager/plugininfoservice/PluginInfoProvideService.java:281-284`, `PluginDataManager.java:267`, `twatchmanager/update/UpdateManager.java:368-369`, `UpdateInstallData.java:58`, `UpdateInstallManager.java:61`, `downloadinstall/HMConnectFragmentUIHelper.java:226`, `twatchmanager/util/InstallationUtils.java:36,383` | update/installer bookkeeping around the China GMS core and Play Store | secondary | VERIFIED (presence); impact not analyzed |

### 5.2 Watch6 plugin / embedded Google SDK

| # | Gate | Code | Condition → effect | Evidence |
|---|---|---|---|---|
| P1 | `isGooglePlayServicesAvailable` | `WP5+:…/oobe/SetupWizardActivity.java:551-557` (called from `init`, `:721`) | result only logged; **not a gate** | VERIFIED |
| P2 | China phone by GMS presence | `WP3+:com/samsung/android/plugin/sharedlib/utils/GoogleRequirementUtils.java:29-49`; used `SetupWizardActivity.java:769-773,1358` | non-Samsung && (services_updater feature or GMS missing/disabled) → China TnC pre-step (`SetupWizardChinaTncFragment`) | VERIFIED |
| P3 | **GMS Wearable API for the data layer** | `WP3+:…/gms/internal/wear_companion/C1430pC.java:728-787`; client `WP3+:com/google/android/gms/wearable/internal/J.java:18-82` (`g`=enableConnection, `h`=getConfigs, `i`=putConfig, `j`=removeConfig, …) | `putConfig` fails without GMS → `Status.Failed(API_ERROR)` → plugin error path (`GoogleWatchConnectSetupFragment.java:221-223`). **Hard blocker for the stock stack** | VERIFIED (phone side) |
| P4 | GMS version check | `WP3+:…/wear_companion/AbstractC0383Se.java:14-18` (`[GmsVersionCheck]`, reads `com.google.android.gms` versionCode); used at `C1430pC.java:755-758` | if GMS < `251500000` the config omits `removeConnectionWhenBondRemovedByUser` | VERIFIED |
| P5 | SDK `CHINA_PERSISTENT_SERVICE`, `GMS_CHECK_IN`, `GOOGLE_ACCOUNTS`, `FACTORY_RESET_PROTECTION` steps | `StepType.java:24,39-42`; handlers `GoogleB2CSetupStepManager.java:84-95` | all ride on GMS / the data layer | INFERRED |

**Bottom line:** GW will not finish setup on a GMS-less GrapheneOS phone with a global watch. It removes the
bond at G3, then demands the China Wear OS app at G4/G5. Even if those were bypassed, the plugin cannot create
the data-layer link without GMS (P3). Our standalone app therefore has to replace **both** the GW+plugin flow
and GMS's role as data-layer endpoint. See status Q1–Q3.

---

## 6. BluetoothSecureManager and the SAK channels

### 6.1 UUIDs and where they appear

| UUID | Name in code | Where | Evidence |
|---|---|---|---|
| `0aa62597-f040-42ef-82e4-0314fdfb7478` | `SAK_SECURE` / `UUID_SECURE` | `WM:…/sak/BluetoothSecureManager.java:19`; `WM:…/util/BluetoothUuidUtil.java:31`; `WP5+:…/connection/bluetooth/util/ConnectionUtil.java:52` | VERIFIED |
| `0bb62597-f040-42ef-82e4-0314fdfb7478` | `SAK_INSECURE` / `UUID_INSECURE` | `WM:…/sak/BluetoothInsecureManager.java:28`; `BluetoothUuidUtil.java:30`; `WM:…/manager/SetupModeManager.java:31`; `ConnectionUtil.java:53` | VERIFIED |

### 6.2 What the exchange does (`VerificationManager`)

`WM:com/samsung/android/app/twatchmanager/sak/VerificationManager.java`

1. `requestSAKVerify(device)` (`:426-431`): registers bond/ACL receivers and starts a 10 s timer, then
   `BluetoothInsecureManager.connect` → `createInsecureRfcommSocketToServiceRecord(0bb62597…)`
   (`BluetoothInsecureManager.java:46`).
2. `onInsecureConnected` (`:94-113`): generate local key pair, send **public key** (type 1 SAK / 4 GAK).
3. `onPublicKeyReceived` (`:115-120`): store the watch key, send the **certificate chain** (type 2 / 5).
4. `onCertificateChainReceived` (`:58-62,363-370`): verify the watch chain (`SAKVerifier` or `GAKVerifier`;
   Google root certificate embedded in `sak/Constants.java:19`), then send the **verify result** byte (type 3 / 6)
   (`:313-317`).
5. `onVerificationFinished` (`:127-131`): receive the watch's result, then `connectSecure()` (`:194-199`). This
   opens a **secure** RFCOMM to `0aa62597…` (`BluetoothSecureManager.java:29-39,151-170`). That forces an
   authenticated link, i.e. **BR/EDR bonding**. The secure `ConnectedThread` only reads and logs bytes
   (`:109-123`), so no application data is exchanged on the secure socket.
6. Fallbacks:
   - a 10 s timeout during the insecure exchange still proceeds to the secure connect (`:236-241`);
   - insecure-channel error type 1 (`ERROR_CONNECTION_SOCKET_TIMEOUT`) → plain `createBond()`; types 2/3
     (connection / transmission failure) → secure connect anyway (`:69-92`);
   - secure-socket failure while a SAK pairing is pending → plain `createBond()`, deferred until ACL disconnect
     if an ACL came up meanwhile (`:43-56,161-174,267-283`).

Data-type constants: `WM:…/sak/Constants.java:6-13`. Frame format: `[u16 BE (payloadLen+4)][u8 type][u8 hasMore]
[payload ≤ 986]` (`BluetoothInsecureManager.java:349-381`). **VERIFIED**

**What it protects (INFERRED):** mutual hardware attestation before bonding. The phone proves it is a genuine
Samsung device (SAK = Samsung Attestation Key, keystore type `sak`) or an Android device with key attestation
(GAK). It also verifies the watch's chain against the embedded Google root. On the watch, success most likely
allows the following bond with reduced or no user confirmation, or unlocks Samsung-only features. Watch-side
behavior is **UNKNOWN**.

**When it runs:** only when `isSupportSAKVerify()` is true (`VerificationManager.java:378-420`):
- Samsung phone with `ro.product.first_api_level ≥ 27` and keystore keytype containing `sak` (→ SAK) or `gak` (→ GAK);
- non-Samsung phone with `SDK_INT < 33` and first API ≥ 26 (→ GAK);
- **non-Samsung with SDK ≥ 33 → false** ("not support for Android T/U OS issue", `:383-385`).

So **GrapheneOS never runs it**, and pairing is a plain `createBond()` (`PairingFragment.java:1158-1164`). **VERIFIED**

### 6.3 Second use of the same UUIDs: an SDP "mode beacon"

Independently of the sockets, GW and the plugin infer the watch's state from which UUIDs its **SDP record**
advertises:
- `SetupModeManager.isSetupModeUUIDStatus`: setup mode ⇔ `SAK_INSECURE` present && `DATA_LAYER` absent
  (`WM:…/manager/SetupModeManager.java:46-67`). GW never instantiates this class; only a timeout lambda references
  it (`WM:androidx/activity/d.java:395`). **VERIFIED, dead code in GW.**
- Plugin's live version: setup mode ⇔ (`SAK_INSECURE` or `SAK_SECURE` present) && `DATA_LAYER` absent
  (`WP5+:…/connection/bluetooth/util/ConnectionUtil.java:320-334`), used on reconnect (see reconnect-flow).
- `BluetoothUuidUtil.isAutoConnectionMode`: auto-connection ⇔ `SAK_SECURE` definitely absent && `DATA_LAYER`
  present (`BluetoothUuidUtil.java:184-194`). Its only caller discards the result
  (`PairingProblemChecker.java:160-162`). **VERIFIED no-op.**

INFERRED from these predicates: an unprovisioned watch publishes the SAK UUIDs and not `5e8945b0…`. After OOBE
it publishes `5e8945b0…` and drops the SAK records. **Confirm with an SDP dump (H1).**

The SAK verifier is also reused to bootstrap encryption on the BLE GATT mode-change channel for Samsung phones
(`WM:…/connectionmanager/crypto/CryptoManager.java:16`; `WatchDataManager.sendInitialData`,
`WatchDataManager.java:519-527`). Non-Samsung phones skip this and send an unencrypted popup request (sec. 7).

---

## 7. "Connect to new phone" (watch already set up elsewhere)

### 7.1 Entry

A watch found in the list that is WearOS, **not** in setup mode, **not** bonded to this phone and **not** in
phone-switching mode (`WearableDevice.isNeedWearOSReset`, `WM:…/connectionmanager/define/WearableDevice.java:209-212`)
is routed to `WatchTransferFragment` (`WearableDeviceController.java:186-190`). **VERIFIED**

### 7.2 BLE GATT mode-change dialogue

- Transport: GATT client to service `eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6` (`WEAROS_WATCH_UUID`), write
  characteristic `2fb6a5aa-1219-4129-bc97-dd4df70613cd`, CCCD `0x2902`, MTU 512
  (`WM:…/connectionmanager/manager/BLEDeviceManager.java:63-74`; `…/service/BluetoothLeService.java:28,75,112-116,161-163`).
  The same UUID is declared as `AUTO_CONNECTION_MODE_UUID` in `BluetoothUuidUtil.java:29` (unused there).
  **VERIFIED**
- Only attempted if the advertised mode is `AC_SUPPORT_PHONE_SWITCHING_MODE`(3) or `AC_AUTO_SWITCHING_MODE`(4).
  Otherwise the result is "reset only" (`WatchTransferRequesterImpl.java:191-211`, `WearableDevice.java:275-278`).
  **VERIFIED**
- Messages are JSON over a TLV layer (`WatchDataManager.java:30-59` for keys and ids):
  - Samsung phone: SAK-based crypto setup → `msg_verification_success` → phone `msg_feature_exchange{new_phone:true}`
    → `msg_status_request` → watch `msg_status_response{lock_activation,new_phone_activation,account_login,is_china,is_kids_mode}`
    → phone sends **account names** from `AccountManager` (Samsung `com.osp.app.signin`, else Google `com.google`)
    → watch `msg_account_verify{status, account_type, stored_address, address}`
    (`:116-155,329-367,395-503`).
    - verified && `stored_address != this phone's BT address` → `onUserVerified` → user chooses
      **transfer** (`msg_mode_change_request{category=NEW_PHONE, address=<phone BT addr>}`) or reset
      (`:253-262,172-190`; `WatchTransferRequesterImpl.java:213-216,175-178`);
    - verified && same address && watch reports its BR address && address in GW's bond-loss DB →
      **bond-loss recovery** possible (`:263-289,291-302`);
    - China / kids / new-phone feature off / not logged in → `RESET_ONLY` popup; locked → `RESET_AND_NEW_PHONE`
      (`:329-353`).
  - **Non-Samsung phone:** no crypto, no account exchange. `sendNonSamsungPopupRequest()` sends
    `msg_popup_request{category=DEPEND_ON_WATCH_STATUS}` with TLV type 12 (`:369-372,519-527`). The watch replies
    `msg_popup_response{result, category}`. GW turns this into "reset only" or "**transfer or reset needed**"
    (`WatchTransferRequesterImpl.java:114-141`). Both end in an error dialog that tells the user to act on the
    watch (`WatchTransferFragment.java:172-196`). **VERIFIED (phone side)**
- `msg_mode_change_response{result, address, category}` → `transferModeChangeSuccess(address)` sets the device to
  `isSetupMode=true, mode=AC_SUPPORT_PHONE_SWITCHING_MODE` (`WatchTransferPresenter.java:203-211`) and opens
  `WearOSWatchPairingFragment(needToStartModeChangeDiscovery=true)` (`WatchTransferFragment.java:164-166`).
  Bond-loss recovery instead sets `mode=PHONE_SWITCHING_MODE, isBondLossRecoveryDevice=true` (`:146-155`) and
  opens the pairing fragment with `needToAutoPairingByBLR=true` (`:168-170`). **VERIFIED**

### 7.3 Re-pairing in switching mode

`WearOSWatchPairingFragment.startPairingProcess` (`:272-291`): transfer → `setUserVerifiedFromWatch(true)` + LE scan
for this address in `PHONE_SWITCHING_MODE` (purpose 5) for up to 50 s (`PairingFragment.java:1189-1199`;
`DiscoveryManager.java:45,256-258`). BLR → wait for ACL disconnect, or 3 s, then normal pairing. Because the user
was "verified from watch", the Samsung-phone passkey prompt is auto-confirmed (`PairingFragment.java:186-206`).
After bonding, the plugin is launched with `phone_switching=true` and `is_bond_loss_recovery=…`
(`PluginActivityStarter.java:100-102`). **VERIFIED**

### 7.4 Is it a factory reset? Re-provisioning?

- **Transfer path:** **not a factory reset (INFERRED from phone code).** The plugin selects
  `OOBEMode.PHONE_SWITCHING_MODE` (`SetupWizardActivity.java:535-536`) and `GoogleResetSetupStepManager`, which
  builds `createSetupEngineBuilder(device, isPhoneSwitching=true)` and adds only eSIM + DataSync
  (`WP5+:…/oobe/GoogleResetSetupStepManager.java:78-89`). The SDK has a dedicated `PHONE_SWITCHING` step and
  `phoneswitching/*` models (`PhoneSwitchingStatus`, `PhoneSwitchingDataSyncError`). So this is a
  **re-provisioning to the new phone that keeps the watch's data**. VERIFIED (phone side); watch-side data
  retention UNKNOWN.
- **Reset path:** `ModeChange.RESET` (`BLEDataManager.java:46-49`, `WatchTransferRequesterImpl.java:175-178`) is
  a **factory reset** of the watch, followed by normal first-time setup (`WATCH_IS_RESET_MODE` → back to the
  device list, `WatchTransferFragment.java:160-162`). The reset itself happens on the watch (UNKNOWN details).
- **Failure during OOBE:** the SDK's `SetupEngine.abort()` defaults to **`resetWatch=true`**, and
  `LifecycleEvent.Interrupted` carries `requiresFactoryReset` (`WP:com/google/android/libraries/wear/companion/setup/SetupEngine.java:149-195,461-485`).
  Plugin cleanup does `removeBond` + `GoogleSetupStepManager.abort()` + clear registry + send GW to "new device"
  (`SetupWizardActivity.java:1221-1260`). A half-finished OOBE is detected on the next attempt and forces
  `ERROR_RESET` (`:730-733`). **VERIFIED.** Whether the watch actually wipes itself is INFERRED.
- **For non-Samsung phones** GW cannot start the transfer itself; the user has to start "connect to new phone"
  or reset on the watch. When the watch then advertises purpose 5 / mode 3 or 4, the flow continues as above.
  INFERRED from `WatchTransferRequesterImpl.java:114-141` and the absence of any other non-Samsung branch.

---

## 8. Plugin download / install flow (W6)

`WM:com/samsung/android/app/watchmanager/setupwizard/downloadinstall/`

1. `HMConnectFragment.init()` (`HMConnectFragment.java:322-418`): `DownloadPackageResolver.resolvePackages()`
   (`DownloadPackageResolver.java:52-86`). The candidate set comes from `UpdatePackageSet` = {rule package
   (`com.samsung.wearable.watch6plugin`)} (+ Samsung Accessory for Tizen/RTOS devices only) +
   (`com.google.android.wearable.app.cn` if China edition). Each package goes to `toDownloadSet` (not installed)
   or `toUpdateSet` (installed). **VERIFIED** (`twatchmanager/update/UpdatePackageSet.java:25-44`)
2. `DownloadInstallCoordinator.startDownloadFlow()` (`:297-310`): on **Samsung phones only**, a new device with
   installed candidates runs a server update check first (`isUpdateCheckNeeded`, `DownloadPackageResolver.java:42-50`).
3. `startDownloadProcess()` (`:250-266`):
   - nothing to download → `confirmAllProviderInstallations()` → `ProviderInstaller` (`:161-166`) → `INSTALL_FINISH`;
   - fake-server test mode → simulator;
   - **Play Store available** (non-Samsung, Play installed, GW installed by Play, `PlatformUtils.java:337-350`) →
     dialog "install plugin from Play Store" (`HMConnectFragment.java:146-165`) → `StoreAppDownloadManager(galaxyStoreMode=false)` (`:106-115`, `DownloadInstallCoordinator.java:312-316`);
   - otherwise → (Samsung: ASAA parental-consent check) → `checkDownloadViaGalaxyStore` / Galaxy Store mode (`:90-122,154-159`).
4. After install: `ConnectionCoordinator.startConnection()` (`ConnectionCoordinator.java:223-225`) turns BT on, then
   `ConnectionTargetInfo.init()`, then `processConnect()` (`:146-181`). That checks device validity / reboot need,
   then `PluginChangeManager` **enables the plugin package/components** and disables other plugins when
   multi-connection is not supported (`WM:…/setupwizard/PluginChangeManager.java:86-178,353-362`). No Bluetooth
   activity happens in this phase. **VERIFIED**
5. `fullInstallationComplete()` → `callPluginActivity()` → `PluginLauncher.launchVerifiedPlugin`
   (`HMConnectFragment.java:118-130,259-270`). The intent carries `pairedByTUHM`, `device_address`/`deviceid`/BT
   addr, `device_name`, OS version, `uhm_version`, `target_page`, launch mode, switching flags, `phone_switching`,
   `is_bond_loss_recovery`, smart-switch map, auto-switch (`PluginActivityStarter.java:33-45,88-124`). GW also
   broadcasts `ACTION_START_DEVICE_PLUGIN` with permission `com.samsung.android.hostmanager.permission.ACCESS_UNIFIED_HOST_MANAGER` (`:67-86`). **VERIFIED**

**Implications:** if the plugin is side-loaded beforehand, steps 1–3 download nothing (VERIFIED). G4/G5 (China
Wear OS app) still apply on a GMS-less phone (VERIFIED). Cancelling or failing in this phase calls
`removeBond` (`HMConnectFragment.java:190-217`). **VERIFIED**

---

## 9. Constants worth carrying forward

| Item | Value | Source |
|---|---|---|
| min Android SDK for Watch6 plugin | 29 | `WM:b7/l.java:54` |
| min GMS (GW gate) | 231715000 | `WM:b7/l.java:54` |
| GMS version threshold in SDK | 251500000 | `WP3+:…/C1430pC.java:755` |
| `maxSupportedRemoteAndroidSdkVersion` sent to GMS | 35 | `C1430pC.java:750` |
| SDK setup heartbeat interval / timeout | 10 s / 30 s | `WP:…/setup/SetupEngine.java:24-26,40-46` |
| SAK insecure / verification timeouts | 10 s / 10 s; pairing watchdog 20 s (SAK) or 10 s | `VerificationManager.java:27-29`; `PairingFragment.java:1147,1164` |
| LE easy-pairing RSSI floor | −70 dBm | `DiscoveryManager.java:48,400` |
| Locale SDP UUID prefix | `0075ab21-4a48-4b42-4841-` + hex(`lang_COUNTRY`) | `BluetoothUuidUtil.java:22,261-278` |
| Device-ID UUID prefix (buds) | `d908aab5-7a90-4cbe-8641-86a553db` + 4 hex | `BluetoothUuidUtil.java:21,51-73` |
| China region UUID | `1E4D4A34-70A0-0708-6AAC-2343A45596ED` (+ byte-reversed) | `BluetoothUuidUtil.java:27-28` |
| OOBE data-layer paths | `/w_module_sec_setupwizard/oobe_setup/complete`, `/…/frp` | `WP:…/oobe/datalayer/SetupWizardExchangeConst.java:11-14` |
| Samsung connection paths | `/wcs_extension/internal/connection`, `/w_module_sec_watch_setting/bluetooth` | `WP:…/connection/bluetooth/define/Constants.java:21-22` |
| OOBE-finished broadcast | `com.samsung.android.wearable.action.ACTION_OOBE_FINISHED` | `WP:…/connection/bluetooth/define/IntentName.java:12` |
