# Samsung companion behavior without GMS

Audit scope: Galaxy Wearable (`com.samsung.android.app.watchmanager`) and the
Galaxy Watch6 plugin (`com.samsung.wearable.watch6plugin`). Sources are the
complete Watch Manager decompile plus the supplemental `classes3.dex` and
`classes5.dex` decompiles of the plugin. A check is marked **VERIFIED** when the
branch and its local effect are visible in code. It is **INFERRED** when the
runtime result or watch-side effect depends on a package, firmware, or
decompiled code outside the cited method.

This audit counts checks of GMS presence, enabled state, version, the
`services_updater` feature, and the Play Store. It does not count ordinary
uses of the embedded GMS Wearable SDK as package checks. Those uses are
covered where they become failures on a GMS-less phone.

## 1. Checks

### 1.1 Galaxy Wearable checks

| ID | Check and evidence | What it gates | GMS-absent result | Status |
|---|---|---|---|---|
| WM-1 | `GoogleRequirementUtils.isGooglePlayServiceAvailable()` checks package existence and enabled state for `com.google.android.gms` (`analysis/jadx-watchmanager/sources/com/samsung/android/app/global/utils/GoogleRequirementUtils.java:40-45`). | The non-Samsung branch of the China-edition classifier. | Returns false when GMS is missing or disabled. | **VERIFIED** |
| WM-2 | `GoogleRequirementUtils.isChinaEdition()` checks `hasSystemFeature("com.google.android.feature.services_updater")` or the negation of WM-1 (`GoogleRequirementUtils.java:18-37`). Samsung phones use CSC logic instead (`:21-23`). | Region classification used by pairing, package resolution, dialog text, and update bookkeeping. | A non-Samsung GMS-less phone is classified as China edition. This is a classification, not a proof of the phone's physical region. | **VERIFIED** |
| WM-3 | `isGooglePlayStoreAvailable()` checks package existence and enabled state for `com.android.vending` (`GoogleRequirementUtils.java:47-51`). | The pre-pairing minimum-GMS check. | Returns false when Play Store is absent or disabled. | **VERIFIED** |
| WM-4 | `problemCheckBeforePairing()` runs the Watch6 minimum-GMS version comparison only when the device is Wear OS, the phone is not a tablet, the phone is not classified China, and Play Store is available (`PairingProblemChecker.java:169-180`). The comparison calls `isMinimumGMSVersion()`, which reads the GMS version code (`GoogleRequirementUtils.java:54-58`). | `WEAR_OS_NEED_TO_GMS_UPDATE`, followed by the GMS update dialog and Play Store deep link. Watch6's rule minimum is `231715000` (`b7/l.java:54-58`). | The comparison is skipped because WM-2 is true. The missing GMS is therefore not reported by this gate. | **VERIFIED** |
| WM-5 | `checkDeviceRegion()` computes `phoneChina XOR watchChina` (`twatchmanager/connectionmanager/util/BluetoothUuidUtil.java:39-49`). Phone China status comes from WM-2; watch China status comes from the China SDP UUID (`:27-28,39-48`). | Post-bond `WEAR_OS_NOT_SUPPORTED_PHONE`. | For a GMS-less phone and a global Watch6, the XOR is true. The watch-side UUID result is runtime-dependent, but the phone-side branch is exact. | **VERIFIED phone logic; INFERRED global-watch result** |
| WM-6 | `problemCheckAfterPairing()` returns `WEAR_OS_NOT_SUPPORTED_PHONE` when WM-5 fires (`setupwizard/pairing/PairingProblemChecker.java:151-166`). `PairingFragment.handleProblemAfterPaired()` shows the failure and calls `removeBond` (`setupwizard/pairing/PairingFragment.java:919-931`). | Keeps the stock wizard from continuing to download and launch the plugin. | A fresh bond is removed for the global-watch/GMS-less case. | **VERIFIED** |
| WM-7 | `DownloadPackageResolver.resolvePackages()` adds `com.google.android.wearable.app.cn` when the device is Wear OS and WM-2 is true (`setupwizard/downloadinstall/DownloadPackageResolver.java:52-83`). | The download or update set. | The China Wear OS package is added. If it is absent, it becomes a download request. | **VERIFIED** |
| WM-8 | The Watch6 rule supplies the enabled-checking component and the China package dependency (`b7/k.java:152-166`; rule construction in `b7/l.java:54-58`). `PluginLauncher.verifyPackagesEnabledForLaunch()` builds the plugin plus rule-dependent package list (`setupwizard/launch/domain/PluginLauncher.java:134-154`). | Whether the plugin can be launched, otherwise `INSTALL_REQUESTED` (`PluginLauncher.java:102-120`). | The China Wear OS package must be installed and enabled before the normal launch path can proceed. The decompiler's loop body is incomplete, so the exact false assignment is treated as an implementation inference. | **VERIFIED dependency; INFERRED final loop effect** |
| WM-9 | Play Store installer selection checks whether `com.android.vending` exists and whether Galaxy Wearable was installed by Play (`global/utils/PlatformUtils.java:337-350`; `setupwizard/downloadinstall/DownloadInstallCoordinator.java:250-266`). | Chooses Play Store installation versus Galaxy Store installation. | A GMS-less phone normally takes the non-Play/Galaxy Store path. A preinstalled plugin can bypass download work, but not the China-package dependency. | **VERIFIED branch; INFERRED store outcome** |
| WM-10 | `PluginInfoProvideService` adds the China Wear OS package to update-check requests for a Wear OS rule on a China-classified phone (`twatchmanager/plugininfoservice/PluginInfoProvideService.java:270-285`). `UpdateManager` also includes an installed China package in update checks (`twatchmanager/update/UpdateManager.java:367-370`). | Runtime update checks, not pairing itself. | These checks keep treating `com.google.android.wearable.app.cn` as a required/updateable companion. | **VERIFIED** |
| WM-11 | `PluginDataManager.setNewPhoneSwitchSupport()` immediately disables Wearable Smart Switch support when the phone is China-classified (`twatchmanager/plugininfoservice/PluginDataManager.java:253-277`). | Smart Switch/new-phone support metadata. | The feature is reported unsupported, even if the rest of the phone is usable. | **VERIFIED** |
| WM-12 | `PairingFailDialogFragment` uses China classification to avoid converting `WATCH_RESET_NEEDED` into the global "transfer or reset" wording (`setupwizard/pairing/PairingFailDialogFragment.java:37-40`). | Error wording only. | The dialog stays on the China/reset wording. | **VERIFIED** |

The SAK/GAK check is not a GMS check, but it matters to the audit. On a
non-Samsung phone with Android 13 or later, `VerificationManager.isSupportSAKVerify()`
returns false (`twatchmanager/sak/VerificationManager.java:378-385`), so the
stock flow uses plain `BluetoothDevice.createBond()` rather than a GMS-backed
operation. This is **VERIFIED** and is not a GMS absence failure.

### 1.2 Watch6 plugin checks

| ID | Check and evidence | What it gates | GMS-absent result | Status |
|---|---|---|---|---|
| WP-1 | The plugin's `GoogleRequirementUtils.isChinaPhoneByGoogleLogic()` uses the same `services_updater` feature plus GMS existence/enabled state (`analysis/s3.2/plugin/jadx3/sources/com/samsung/android/plugin/sharedlib/utils/GoogleRequirementUtils.java:14-49`). | China versus global plugin policy. | A non-Samsung phone without GMS is classified China. | **VERIFIED** |
| WP-2 | `SetupWizardActivity.init()` calls `checkPlayServices()`, which invokes `GoogleApiAvailability.isGooglePlayServicesAvailable()` and only logs the result (`analysis/s3.2/plugin/jadx5/sources/com/samsung/android/companionservice/oobe/SetupWizardActivity.java:551-559`; call at `:715-735`). | Diagnostics only. | The exception or non-success result is logged. The plugin does not stop here. | **VERIFIED** |
| WP-3 | The plugin chooses China Terms and Conditions when WP-1 is true (`SetupWizardActivity.java:759-778`, especially `:769-773` and `:1358`). Privacy text also selects China content (`oobe/util/PrivacyNoticeUtil.java:67`). | Pre-step content and legal/privacy text. | China TnC/privacy content is selected. | **VERIFIED** |
| WP-4 | The embedded SDK reads the GMS version code with `getPackageInfo("com.google.android.gms")` and compares it with a supplied threshold (`analysis/s3.2/plugin/jadx3/sources/com/google/android/gms/internal/wear_companion/AbstractC0383Se.java:14-46`). `C1430pC` supplies `251500000` (`:752-758`). | Whether a newer connection-config field is included. | Missing GMS throws `NameNotFoundException`, returns false, and causes the `removeConnectionWhenBondRemovedByUser` field to be included. This does not make GMS optional. | **VERIFIED** |
| WP-5 | `WatchConnectionSetupStep` constructs a `ConnectionConfiguration` and calls the GMS Wearable client's `putConfig()` (`analysis/s3.2/plugin/jadx3/sources/com/google/android/gms/internal/wear_companion/C1430pC.java:728-770`). Failure maps to `Status.Failed(API_ERROR)` and `GMS_API_CREATE_CONNECTION_CONFIG_ERROR` (`:720-725,781-787`). | The phone-side data-layer connection and the rest of plugin OOBE. | With no GMS service to receive the client call, the step cannot create the connection configuration and enters the plugin error path. The precise exception on a particular Android build is not shown by these APKs. | **VERIFIED dependency; INFERRED GMS-less runtime failure** |
| WP-6 | `isGMSExistOnPhone()` checks only whether `getPackageInfo("com.google.android.gms")` succeeds (`analysis/s3.2/plugin/jadx5/sources/com/samsung/android/companionservice/notifications/utils/PackageUtilsKt.java:156-164`). `NotiPackageUtil` uses it to include the hidden GMS app in a notification exception list (`.../notifications/model/apps/utils/NotiPackageUtil.java:61-76`). | Notification settings list construction. | The GMS entry is omitted. This is local notification UI/bookkeeping, not pairing or the data layer. | **VERIFIED** |

Other plugin code imports GMS Wearable classes to send data-layer messages,
FCM messages, or feature data. Those are consumers of the GMS service, not
additional presence/version tests. They fail or become inert only when their
feature is invoked. The audit found no plugin branch that replaces the GMS
Wearable data layer with a non-GMS transport.

## 2. Consequences

### 2.1 Behavior tree for a GMS-less GrapheneOS phone

```text
Start Galaxy Wearable pairing with a global Watch6
  |
  +-- pre-pair vendor/OS/tablet checks
  |       |
  |       +-- ordinary checks pass
  |
  +-- isChinaEdition()
  |       |
  |       +-- GMS absent or disabled -> true
  |
  +-- minimum-GMS version check?
  |       |
  |       +-- no: China classification and no Play Store skip WM-4
  |
  +-- bond succeeds with plain createBond() on non-Samsung Android 13+
  |
  +-- post-bond region XOR
  |       |
  |       +-- global watch UUID + China-classified phone -> mismatch
  |               -> WEAR_OS_NOT_SUPPORTED_PHONE
  |               -> show failure
  |               -> removeBond()
  |
  +-- if the region check is bypassed, or the watch is a China model
          |
          +-- add/require com.google.android.wearable.app.cn
          |       -> install/update/enable path
          |
          +-- launch Watch6 plugin
                  |
                  +-- plugin selects China TnC/privacy policy
                  |
                  +-- GMS availability is logged, not accepted as a fallback
                  |
                  +-- SDK calls GMS Wearable putConfig()
                          -> API_ERROR / connection-config error
                          -> plugin OOBE cannot complete
```

The stock stack therefore has an early hard block for the expected global
Watch6 and a later hard block in the plugin even if the early block is patched.
The China Wear OS package is a separate demand, not a substitute for the GMS
Wearable service. Its package name is `com.google.android.wearable.app.cn`;
the plugin's GMS client remains `com.google.android.gms.wearable`.

### 2.2 What can affect OpenBridge

OpenBridge does not declare, start, bind to, or send intents to Galaxy
Wearable, the Watch6 plugin, `com.google.android.gms`, or
`com.google.android.wearable.app.cn`. It opens public Bluetooth APIs and its
own transport. On that design:

| Samsung behavior | Can affect OpenBridge? | Reason |
|---|---|---|
| China classification and skipped minimum-GMS gate | No, directly. | The code runs only in Galaxy Wearable/plugin. |
| Region XOR and `removeBond()` | No, if Samsung apps are absent and no other host acts on the watch. | The caller is Samsung's pairing wizard. OpenBridge does not call it. |
| China Wear OS package download/enable demand | No. | It is package resolution and plugin launch policy inside Galaxy Wearable. |
| Plugin China TnC/privacy selection | No. | It is plugin UI. |
| GMS `putConfig()` failure | No, directly. | OpenBridge does not use the GMS client. It must implement or test the watch-side data-layer protocol itself. |
| GMS-dependent stock features such as notification, CMC, eSIM, Smart Switch, and FCM | No, directly. | They are Samsung/plugin services. |
| The watch's own reaction to a new bond, node identity, or data-layer handshake | Yes, potentially. | These are watch-side protocol requirements, independent of Samsung's phone-side classifier. This remains the H2/H-series question. |

This is why the primary host-adoption plan keeps Samsung's apps off the test
phone. The audit explains why the stock route fails, but it does not add a
Samsung dependency to OpenBridge.

## 3. Optional patch list

This appendix is conditional. It applies only if a future fallback requires
Galaxy Wearable and the Watch6 plugin themselves to run on a GMS-less phone.
It is not needed for the primary OpenBridge path.

| Priority | Class/method | Hypothetical change | Expected effect and remaining limit |
|---|---|---|---|
| 1 | `GoogleRequirementUtils.isChinaEdition()` in Galaxy Wearable | Replace the "missing/disabled GMS means China" rule with an explicit region source, or add an explicit `GMS_LESS_GLOBAL` state. Do not reuse China as the absence fallback. | Stops the false China classification. A real China device must still use China policy. |
| 2 | `PairingProblemChecker.problemCheckBeforePairing()` | Make the minimum-GMS check an explicit capability check, and return a non-blocking "GMS unavailable" state for a supported fallback instead of silently skipping it. | Makes the policy visible and avoids treating GMS absence as China. |
| 3 | `BluetoothUuidUtil.checkDeviceRegion()` and `PairingProblemChecker.problemCheckAfterPairing()` | Do not apply the China/global XOR to a declared GMS-less-global fallback. Keep the check for actual China/global mismatches. | Prevents `WEAR_OS_NOT_SUPPORTED_PHONE` and the immediate `removeBond()`. |
| 4 | `DownloadPackageResolver.resolvePackages()`, `CNDownloadHelper`, and `b7.k.b(context)` | Stop adding or requiring `com.google.android.wearable.app.cn` solely because GMS is absent. Add it only for an actual China watch/region. | Removes the false China package demand. |
| 5 | `PluginLauncher.verifyPackagesEnabledForLaunch()` and the Watch6 rule | Remove the conditional China package from the required launch set for the fallback, or replace it with a real non-GMS provider. | Allows the plugin to launch without the China Wear OS package. |
| 6 | `SetupWizardActivity.checkPlayServices()` and plugin pre-steps | Change the log-only GMS check into a capability result that selects a non-GMS setup manager. Do not merely catch the exception and continue into the Google manager. | Gives the plugin a deliberate fallback branch rather than a later crash/failure. |
| 7 | `GoogleSetupStepManager` / `GoogleResetSetupStepManager` and `WatchConnectionSetupStep` | Replace the GMS Wearable `ConnectionConfiguration`/`putConfig()` step with an implementation of the phone-side data-layer transport, connection state, node identity, and setup messages. | Removes the hard GMS dependency. This is the largest change and needs watch captures and firmware validation. |
| 8 | `AbstractC0383Se` and `C1430pC` | Remove the GMS version probe from config construction, or move it behind the selected transport provider. | Avoids a misleading version branch. It does not solve the missing transport by itself. |
| 9 | Plugin feature modules using GMS Wearable, including notification, CMC, eSIM, storage, and watch-status senders | Gate each feature on the selected transport and provide a non-GMS implementation, or disable the feature with an explicit result. | Prevents background feature calls from failing after setup. |
| 10 | `PluginDataManager.setNewPhoneSwitchSupport()` and update/package bookkeeping | Stop forcing Smart Switch/new-phone support false solely for the China classification. Update package checks should use the new region/capability state. | Restores metadata and update behavior after the classifier change. |

Patching only items 1-5 would get the stock wizard past its early phone-side
failure. It would not complete Watch6 setup. Items 6-8 are required to
replace GMS in the plugin, and item 9 is required for post-setup features.
The patch list does not claim that the watch will accept a direct non-GMS
session; that remains a watch-side compatibility question.
