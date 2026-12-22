# Watch-transfer BLE channel — "move watch to new phone" (S3.2)

The BLE-GATT mode-change channel Galaxy Wearable ("GW") uses to adopt an **already-set-up** Galaxy
Watch6 Classic onto a phone **without a factory reset**. This is the primary candidate for our app to
take over the user's stock watch from their old phone.

Scope: the **phone (GATT client) side**, reconstructed from the decompiled GW app
(`com.samsung.android.app.watchmanager`) and, for the post-rebond OOBE, the Watch6 plugin
(`com.samsung.wearable.watch6plugin`). The **watch firmware side** (GATT server, what each JSON field
means to the watch, the on-screen prompts) is not in any APK we have and is marked INFERRED/UNKNOWN.

Companion docs: [`setup-flow.md`](setup-flow.md) §7 (summary of this flow), [`reconnect-flow.md`](reconnect-flow.md)
(auto-connection/BLR), [`../protocol/bt-surfaces.md`](../protocol/bt-surfaces.md) (S0.3 UUID census, surfaces #7/#8/#10).

---

## 0. Sources, citation format, evidence labels

| Prefix | Location | Notes |
|---|---|---|
| `WM:` | `analysis/jadx-watchmanager/sources/` | Galaxy Wearable, complete jadx output. Package root `com/samsung/android/app/` elided below. |
| `WMres:` | `analysis/jadx-watchmanager/resources/` and `analysis/s3.2/wm-resources-dump.txt` | GW `AndroidManifest.xml` + `aapt2 dump resources` |
| `WP5+:` | supplemental jadx of plugin `classes5.dex` → `analysis/s3.2/plugin/jadx5/sources/` | Samsung `companionservice` (OOBE step managers). **Regenerated this session**, see recipe below. |
| `WP3+:` | supplemental jadx of plugin `classes3.dex` → `analysis/s3.2/plugin/jadx3/sources/` | Google Wear companion SDK internals + `gms/internal/wear_companion/*`. **Regenerated this session.** |
| `WPstr:` | `analysis/s3.2/plugin-default-strings.txt` | `aapt2 dump resources` of the plugin APK, default-locale strings only |

**Re-decompile recipe** (jadx 1.5.6, done one dex at a time, ~3–4 GB heap, torn down between runs):
```sh
O=analysis/s3.2/plugin; mkdir -p $O/dex
unzip -o downloads/com.samsung.wearable.watch6plugin.apk classes5.dex classes3.dex -d $O/dex
JAVA_OPTS="-Xmx3g" jadx -j 4 --no-res --show-bad-code -d $O/jadx5 $O/dex/classes5.dex   # WP5+ (4,203 files)
JAVA_OPTS="-Xmx4g" jadx -j 4 --no-res --show-bad-code -d $O/jadx3 $O/dex/classes3.dex   # WP3+ (9,621 files)
```
`WP5+`/`WP3+` paths are relative to `<O>/jadxN/sources/`. jadx returns rc=3 (non-fatal decompile warnings on
some coroutine state machines); the classes cited below decompiled cleanly except where noted "method dump skipped".

**Evidence labels**
- **VERIFIED** — read directly in the cited code.
- **INFERRED** — reasoned from cited code; not proven end-to-end (watch-side behaviour, runtime values, GMS internals).
- **UNKNOWN** — not answerable from code we have.

---

## 1. Key findings (TL;DR)

1. **The channel is a plain GATT client → server pipe with a TLV/JSON application layer, and on a
   non-Samsung phone the payloads are unencrypted JSON.** GW connects as GATT **client** to the watch's
   primary service `eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6`, enables notifications on characteristic
   `2fb6a5aa-1219-4129-bc97-dd4df70613cd`, and exchanges length-prefixed messages. On a Samsung phone the
   exchange starts with an ECDH+certificate handshake and everything is AES-encrypted; **on a non-Samsung
   phone (our case) that handshake is skipped and GW sends a single plaintext `TYPE_NON_SAMSUNG_JSON`
   (type 12) message.** (`WM:…/communication/BLEDataManager.java:406-450`, `WatchDataManager.java:369-372,519-528`). **VERIFIED**

2. **The non-Samsung path is deliberately dumbed down: the phone cannot drive transfer/reset itself — it
   only asks the watch to show a popup, and the user must act on the watch.** GW sends
   `msg_popup_request{category=DEPEND_ON_WATCH_STATUS}`; the watch answers `msg_popup_response{result,category}`;
   GW turns that into either "reset only" or "transfer-or-reset needed" and shows an **error dialog telling
   the user to go to the watch** (`WatchDataManager.java:321-327,369-372`; `WatchTransferRequesterImpl.java:114-141`;
   `WatchTransferFragment.java:172-196`; dialog string `transfer_or_reset_watch_description`). The rich
   account-verification / one-tap-transfer branch (`msg_feature_exchange` → `msg_status_request` →
   account names → `msg_mode_change_request`) is **Samsung-phone-only**. **VERIFIED (phone side).**

3. **What makes the watch advertise/accept this service: the watch must be in an auto-connection mode that
   supports phone-switching.** GW only runs the TLV/JSON dialogue when the scanned watch advertises
   `DeviceMode` 3 (`AC_SUPPORT_PHONE_SWITCHING_MODE`) or 4 (`AC_AUTO_SWITCHING_MODE`)
   (`WearableDevice.isSupportFeatureBasedScenario()`, `define/WearableDevice.java:275-278`;
   `WatchTransferRequesterImpl.java:195-204`). **Correction (audited 2026-11-20):** for any other mode GW
   still opens GATT — `startModeChangeProcess` calls `bleDeviceManager.start()` unconditionally
   (`WatchTransferRequesterImpl.java:205-210`) — and the default `LegacyWatchDataManager`
   (`BLEDeviceManager.java:85`) writes one **raw, un-framed byte `0x01` (`RESET_VALUE`)** to the same
   characteristic (`LegacyWatchDataManager.java:10,18-20`); the write ack counts as success
   (`BLEDeviceManager.java:146-149`). Our client must never send this byte by accident. A normally-worn, provisioned Watch6 is in one of these
   modes, so **no special menu action is needed on the watch to make the GATT service reachable** — the
   watch is simply picked from GW's device list. The user-facing **"Transfer watch"** action
   (watch **Settings → General → Transfer watch**, per GW string `transfer_or_reset_watch_description`
   `WMres:…string/transfer_or_reset_watch_description`) is the *watch-initiated* variant that puts the watch
   into `PHONE_SWITCHING_MODE` (purpose 5) directly. **VERIFIED (string + mode gate); INFERRED (exact watch menu label/path).**

4. **Yes — our app can drive the phone side with only public `BluetoothGatt` client APIs.** The whole GW
   client is ordinary SDK Bluetooth: `device.connectGatt(TRANSPORT_LE)`, `requestMtu(512)`,
   `discoverServices()`, `setCharacteristicNotification`, `writeDescriptor(CCCD=01 00)`,
   `writeCharacteristic(WRITE_TYPE_NO_RESPONSE)`, `onCharacteristicChanged`
   (`WM:…/service/BluetoothLeService.java`). No Samsung SEP / privileged call is on this path (the SEP and
   SAK code is gated out on non-Samsung phones). Required runtime permission: **`BLUETOOTH_CONNECT`**
   (connect + GATT). Scanning the watch first also needs **`BLUETOOTH_SCAN`**. **VERIFIED.**

5. **What state the watch ends in (the decisive open question).** On the **non-Samsung** path GW never
   completes a transfer over this channel. It only learns "reset / transfer-or-reset" and sends the user to
   the watch. The watch, driven by the user, then re-advertises in `PHONE_SWITCHING_MODE`(5); GW re-bonds
   (plain `createBond`), and the plugin runs a reduced OOBE whose decisive step is Google's
   **`PhoneSwitchingSetupStep`**, which requires the **same Google account on watch and phone** and is run
   **through GMS** (it calls GMS `putConfig` with a `ConnectionConfiguration` and consumes a GMS connection-
   state stream, `WP3+:…/GB.java:298-351`, `…/FB.java`). **With no GMS and (likely) no matching Google
   account, this final step is where adoption breaks** — the BLE channel of this doc gets the watch *ready*
   to switch, but does not itself complete the switch. **VERIFIED (phone/plugin code); watch-side result UNKNOWN (H-series).**

---

## 2. GATT transport

GATT **client = phone**, **server = watch**. All from `WM:…/connectionmanager/service/BluetoothLeService.java`
(the Android `BluetoothGattCallback`) and `…/manager/BLEDeviceManager.java` (the state machine). **VERIFIED.**

| Property | Value | Evidence |
|---|---|---|
| Role | Phone is GATT **client** (`connectGatt`); watch is server | `BluetoothLeService.java:161-164` |
| Transport | LE. `connectGatt(this, autoConnect, cb, TRANSPORT_LE=2)`; `autoConnect=false` for transfer | `BluetoothLeService.java:162`; `WatchTransferRequesterModule.java:22` (`isAutoConnect=false`) |
| MTU | request **512** right after connect; services discovered only in `onMtuChanged` | `BluetoothLeService.java:28,75,112-117` |
| Primary service | `eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6` (`WEAROS_WATCH_UUID`; ring variant `79d34772-…` ignored) | `BLEDeviceManager.java:64-66,404-430` |
| Data characteristic | `2fb6a5aa-1219-4129-bc97-dd4df70613cd` (`WRITE_CHARACTERISTIC_UUID`) | `BLEDeviceManager.java:70-72,245-263` |
| CCCD | standard `00002902-…`, written `ENABLE_NOTIFICATION_VALUE` = `01 00`. **Notify, not indicate.** | `BLEDeviceManager.java:73,249-258` |
| Phone→watch writes | `setWriteType(WRITE_TYPE_NO_RESPONSE=1)` then `writeCharacteristic` | `BLEDataManager.java:413-423` |
| Watch→phone | `onCharacteristicChanged` notifications (two overloads: pre-/post-API-33) | `BluetoothLeService.java:40-50,134-143` |
| Connection params | **not set** by GW (no `requestConnectionPriority`). Default CI. | VERIFIED (absence in `BluetoothLeService`/`BLEDeviceManager`) |
| Connect retries | up to **2** GATT reconnect attempts before failing | `BluetoothLeService.java:29,79-90` |
| Timeouts | **10 s** to connect, **10 s** per exchange (ring: 60 s) | `WatchTransferRequesterModule.java:15-16`; `BLEDeviceManager.java:39,205,319`; ring 60 s is `RingRePairingGuideFragment.java:57-58` (audited 2026-11-20) |

### 2.1 Connect state machine (phone side). VERIFIED

```
start(address)                                   BLEDeviceManager.start():469-476 / 493-501
  prepare(): cancelDiscovery, getRemoteDevice     :272-281
  bindService(BluetoothLeService) ────► onServiceConnected: initialize(gattListener)  :86-105
  connectViaBLE ─► requestBLEConnect ─► connectGatt(TRANSPORT_LE)                      :194-223 ; BluetoothLeService:251-267
  [10s connect watchdog armed]                                                        :205
onConnectionStateChange(STATE_CONNECTED)
  requestMtu(512)                                 BluetoothLeService:63-77
onMtuChanged  ─► discoverServices()               :112-117
onServicesDiscovered ─► onGattServiceDiscovered ─► findWearableServiceUUID()          :119-131 ; BLEDeviceManager:176-178,404-430
  match service eed6d5cc… ─► findWriteCharacteristic(2fb6a5aa…):                       :245-263
     setCharacteristicNotification(true); writeDescriptor(CCCD=01 00)
  [10s comm watchdog armed]                        :319
onDescriptorWrite(GATT_SUCCESS) ─► onCCCSet ─► sendInitialData()                       BluetoothLeService:99-109 ; BLEDeviceManager:117-120
  ... application dialogue (§3/§4) ...
onComplete(success,reason) ─► disconnectBLEDevice()                                    :478-491
  WatchTransferRequesterImpl.bleListener ALWAYS calls removeBond(watch) afterward      WatchTransferRequesterImpl.java:43
```

Note the last line: whatever the outcome, GW **removes any bond** it may have formed with the watch at the
end of the mode-change session (`BluetoothApiUtil.removeBond(...)`, `WatchTransferRequesterImpl.java:43`).
The mode-change session is bond-less; the real bonding happens later in the re-pair step (§5). **VERIFIED.**

---

## 3. Application framing (TLV)

`WM:…/communication/BLEDataManager.java`. A message is a type-length-value frame, fragmented onto the air
in ≤500-byte GATT writes; the receiver concatenates until it has `length` bytes. **VERIFIED.**

```
frame  := type:u8 | length:u32 (big-endian, value length only) | value[length]
on air := frame split into BUFFER_SIZE=500-byte chunks (BLEDataManager.java:25,241-280)
          each chunk is one WRITE_NO_RESPONSE; next chunk sent from onCharacteristicWrite/onGattDataSent
reader := parser() reads type=raw[0], length=raw[1..5] BE, strips 5-byte header, buffers until complete
          (BLEDataManager.java:181-214, 300-311 byteArray2Int via BigEndianConvertor)
```

Type byte (`BLEDataManager.java:30-34`, dispatch `:160-178`):

| type | name | direction | meaning |
|---|---|---|---|
| 0 | `TYPE_PUBLIC_KEY` | phone→watch (init, **Samsung only**) | ECDH public key; triggers watch to send its cert (`handleDataTLVType` type 0 → `sendCertificateChain`) |
| 1 | `TYPE_CERTIFICATE` | watch→phone | cert chain; phone verifies, then `onVerifyCertificationOnPhone` |
| 2 | `TYPE_JSON` | both | the JSON messages of §4 (Samsung path; AES-encrypted once verify succeeds) |
| 3 | `TYPE_BYTE_ARRAY` | — | unused on watch path |
| 12 | `TYPE_NON_SAMSUNG_JSON` | phone→watch (init, **non-Samsung**) | the single plaintext popup request — **our path** |

Encryption: once the Samsung cert handshake succeeds, `CryptoManager.getVerifySuccess()` flips and every
`sendRawData`/`onReceivedData` is `encrypt`/`decrypt`ed (`BLEDataManager.java:260-275,372-385`). On the
**non-Samsung path `initCryptoManager` runs but no key exchange happens, so `verifySuccess` stays false and
traffic is plaintext** (`WatchDataManager.sendInitialData():519-528` sends type 12 directly, never
`sendPublicKey`). **VERIFIED.**

### 3.1 Initial message chosen by platform. VERIFIED

`WatchDataManager.sendInitialData()` (`:519-528`), called from `onCCCSet`:
```
if (PlatformUtils.isSamsungDevice())  sendPublicKey();              // type 0 → full crypto+account flow
else                                  sendNonSamsungPopupRequest(); // type 12, plaintext
```
`sendNonSamsungPopupRequest()` (`:369-372`): `sendDataTLV(buildRequestPopUpData(DEPEND_ON_WATCH_STATUS), 12)`.

---

## 4. JSON message catalogue

Every message is a JSON object `{"msgId": <id>, "sender": "phone"|..., "data": { … }}`. Field/key constants
from `WatchDataManager.java:30-59`; builders `:116-217`; parser `handleDataJsonType()` `:393-504`. Senders:
messages GW **sends** carry `"sender":"phone"` — except `msg_verification_success`, which GW sends without a
`sender` field (`sendVerifyResultToWatch():374-386`, audited 2026-11-20); messages the **watch sends** have no `sender` written by GW's
builders (GW only reads their `data`). **VERIFIED (phone side). Watch-side field semantics INFERRED.**

Receive-side note (audited 2026-11-20): `handleDataTLVType()` (`BLEDataManager.java:160-178`) only dispatches
types 0/1/2/3; an incoming type-12 frame is silently ignored (returns `true`, so the 10 s watchdog eventually
fires). GW therefore only acts on a watch reply sent as **type 2 (`TYPE_JSON`)** — including on the
non-Samsung path. Which type the watch actually uses is INFERRED (capture needed).

### 4.1 Messages on the **non-Samsung (our) path** — the only two that matter for us

| msgId | Dir | `data` fields | Field meaning | Evidence |
|---|---|---|---|---|
| `msg_popup_request` | phone→watch (type 12) | `category:int` = `DEPEND_ON_WATCH_STATUS` (ordinal **2** of `PopUp{RESET_ONLY=0, RESET_AND_NEW_PHONE=1, DEPEND_ON_WATCH_STATUS=2}`) | "decide what to show based on your own state" | `buildRequestPopUpData():192-205`; enum `:97-107`; send `:369-372` |
| `msg_popup_response` | watch→phone | `result:bool`, `category:int` | `result`=watch acknowledged/showed popup; `category`: `RESET_ONLY`(0) ordinal ⇒ reset-only, else ⇒ transfer-or-reset possible | parse `:488-497`; handled `onWatchPopUpComplete():321-327` → `onPopUpResult(result, isResetOnly=(category==0), isKidsMode)` |

GW's interpretation of `msg_popup_response` (`WatchTransferRequesterImpl.onPopUpResult():114-141`):
- `result==false` → `failure(POPUP_FAIL)`.
- `result==true, isResetOnly==false` → `callback.resetOrTransferNeeded()` → presenter status
  `WATCH_TRANSFER_OR_RESET_POPUP_NEEDED` → **error dialog** `transfer_or_reset_watch_title/description`
  ("On your watch, go to Settings > General and tap Transfer watch … or Reset …").
- `result==true, isResetOnly==true` (and not kids) → `callback.resetOnlyNeeded()` → status
  `WATCH_RESET_POPUP_NEEDED` → dialog `reset_your_watch_then_try_again`.
- kids-mode variant → `resetOnlyNeededForKidsMode()`.

So on our platform **the channel's entire job is a single request/response that classifies the watch and
then tells the user to finish on the watch.** `isKidsMode` is only known on the Samsung path (from
`msg_status_response`); on the non-Samsung path it defaults false. **VERIFIED.**

### 4.2 Messages on the **Samsung-phone path** (documented for completeness; NOT used from GrapheneOS)

Flow: `TYPE_PUBLIC_KEY`→(watch cert)→`msg_verification_success{result:bool}`→phone
`msg_feature_exchange{new_phone:true}`→phone `msg_status_request`→watch
`msg_status_response`→phone sends account names→watch `msg_account_verify`→phone `msg_mode_change_request`→watch `msg_mode_change_response`.

| msgId | Dir | `data` fields | Meaning | Evidence |
|---|---|---|---|---|
| `msg_verification_success` | **both** (audited 2026-11-20) | `result:bool` | phone→watch: phone's cert-verify result (`onVerifyCertificationOnPhone` → `sendVerifyResultToWatch`, no `sender`); watch→phone: on receipt phone `setCryptoVerifySuccess()` + sends feature-exchange | `:374-386`, `:506-510` build / `:412-418` parse |
| `msg_feature_exchange` | phone→watch | `new_phone:bool=true` | announces new-phone capability | `buildFeatureExchangeData():157-170`; on echo, phone sends `msg_status_request` `:407-411` |
| `msg_status_request` | phone→watch | (none) | ask watch for its status | `buildStatusRequestData():207-217` |
| `msg_status_response` | watch→phone | `lock_activation:bool`, `new_phone_activation:bool`, `account_login:bool`, `is_china:bool`, `is_kids_mode:bool` | watch lock/new-phone-feature/login/region/kids state | parse `:461-486`; logic `onWatchStatusResp():329-367` |
| `msg_account_info` | phone→watch | `account:[string]` (names from `AccountManager`), `account_type:"com.osp.app.signin"\|"com.google"` | phone's Samsung-then-Google account names, for the watch to match | `buildAccountData():116-155` |
| `msg_account_verify` | watch→phone | `status:int` (`AccountMode{WATCH_NOT_LOGIN=0,NOT_VERIFIED=1,VERIFIED=2}`), `account_type:string`, `stored_address:string`, `address:string` | watch's account-match verdict + the phone BT address it remembers (`stored_address`) and its own BR addr (`address`) | parse `:433-458`; logic `onWatchAccountVerification():304-311` |
| `msg_mode_change_request` | phone→watch | `category:int` = `ModeChange{RESET=0, NEW_PHONE=1, BOND_LOSS_RECOVERY=2}` ordinal, `address:string` = phone adapter BT address | command the watch to reset / prepare for new phone / allow bond recovery | `buildRequestActionData():172-190`; `requestToDevice():512-517` |
| `msg_mode_change_response` | watch→phone | `result:bool`, `address:string`, `category:int` | watch confirms the mode change; `category` echoes which | parse `:420-431`; `onWatchModeChangeComplete():313-319` |

Samsung-path decision logic (`onWatchStatusResp`/`handleAccountVerified`, `:253-367`): china/kids/
new-phone-feature-off/not-logged-in → `RESET_ONLY`; locked → `RESET_AND_NEW_PHONE`; `VERIFIED` &
`stored_address != this phone` → `onUserVerified()` (user may pick **transfer**, sending
`msg_mode_change_request{NEW_PHONE}`); `VERIFIED` & same address & watch BR addr in GW's bond-loss DB →
`onBondLessRecoveryPossible()`. **This entire branch is unreachable from a non-Samsung phone** because
`sendInitialData` never sends the public key. **VERIFIED.**

---

## 5. Full state machine: advertisement → completion

Phase A–D are the mode-change channel (this doc). Phase E–G are the re-bond + OOBE that actually move the
watch, covered here because "what state the watch ends in" depends on them.

```
A. DISCOVERY (no connection)
   GW BLE scan, ScanFilter manufacturer-id {117 (0x0075), 29952 (0x7500)}, SCAN_MODE_LOW_LATENCY
     (WM:…/scanner/BluetoothLEScanner.java:28-45)
   parse mfr data → DeviceMode. Route to transfer iff WearOS & !setupMode & !bonded & !phoneSwitching
     (WearableDevice.isNeedWearOSReset(), define/WearableDevice.java:209-212;
      WearableDeviceController routes to WatchTransferFragment — see setup-flow §7.1)        VERIFIED
   A provisioned, worn Watch6 advertises DeviceMode 2/3/4 (AC modes).                        VERIFIED(parser)/INFERRED(watch)

B. GATT CONNECT  (§2.1)
   only if device.isSupportFeatureBasedScenario() == (mode==3 || mode==4)                    VERIFIED
     (WatchTransferRequesterImpl.startModeChangeProcess():195-204 picks WatchDataManager;
      else callback.resetOnlyNeeded() AND GATT still opens with LegacyWatchDataManager, which
      writes a raw 0x01 RESET_VALUE byte — see §1 item 3 correction; audited 2026-11-20)
   connectGatt→MTU512→discover→find eed6d5cc…/2fb6a5aa…→enable CCCD                          VERIFIED

C. INITIAL MESSAGE
   non-Samsung: msg_popup_request{DEPEND_ON_WATCH_STATUS} as TYPE_NON_SAMSUNG_JSON (12)      VERIFIED

D. CLASSIFY + HANDOFF  (non-Samsung)
   watch → msg_popup_response{result,category}
   GW → "reset only" OR "transfer-or-reset needed" error dialog; session ends; removeBond    VERIFIED
   *** On our platform the automated flow STOPS here. The user must act on the watch. ***

   (Samsung path instead continues C→D with crypto+account exchange and can emit
    msg_mode_change_request{NEW_PHONE}; on msg_mode_change_response{result=true} GW sets the
    device isSetupMode=true, mode=AC_SUPPORT_PHONE_SWITCHING_MODE and jumps to E.
    WatchTransferPresenter.transferModeChangeSuccess():200-208)                              VERIFIED(phone)

E. WATCH ENTERS PHONE-SWITCHING  (user-driven on our platform)
   User: watch Settings → General → Transfer watch (string transfer_or_reset_watch_description) VERIFIED(string)/INFERRED(path)
   Watch begins advertising purpose 5 = PHONE_SWITCHING_MODE                                  INFERRED(watch)

F. RE-PAIR (bonding)  — WearOSWatchPairingFragment, needToStartModeChangeDiscovery=true
   (audited 2026-11-20: GW reaches this entry only via status WATCH_IS_TRANSFER_MODE, i.e. the
    Samsung-path msg_mode_change_response — WatchTransferFragment.java:164-165. On the non-Samsung
    path GW ends at the error dialog; how a later attempt re-enters pairing with a mode-5 watch
    is INFERRED, not traced in code)
   setUserVerifiedFromWatch(true); scan 50s for THIS address in PHONE_SWITCHING_MODE          VERIFIED
     (WearOSWatchPairingFragment.java:272-291; PairingFragment.startDiscoveryWithMode→
      DiscoveryManager.findSpecificModeDeviceWithAddress(addr, PHONE_SWITCHING_MODE):1167-1200;
      MODE_CHANGE scan timeout 50s, DiscoveryManager.java:251,257)
   non-Samsung: DevicePairingManager.requestPairing → plain createBond()                      VERIFIED
     (PairingFragment$startDiscoveryWithMode$discoveryCallback$1 onDeviceFound; bt-surfaces §4 Bonding)
   (Samsung passkey auto-confirmed because userVerifiedFromWatch; non-Samsung: normal SSP)     VERIFIED

G. DATA-LAYER OOBE (plugin, reduced "reset/phone-switching" wizard)
   Plugin OOBEMode.PHONE_SWITCHING_MODE → GoogleResetSetupStepManager                         VERIFIED
     (WP5+:…/oobe/GoogleResetSetupStepManager.java:77-89)
   createSetupEngineBuilder(device, isPhoneSwitching=true).moveTosStepAfterAccountTransfer()
     .addAfter(APP_INSTALL): ESIMSetupStep, DataSyncSetupStep; plus Google PhoneSwitchingSetupStep
   PhoneSwitchingSetupStep (WP3+:…/GB.java) tasks, driven by a GMS connection-state stream (FB.java):
     CREATE_CONNECTION_CONFIG → new ConnectionConfiguration(name,5,addr,enabled=true,role=1),
         GMS putConfig  (GB.java:298-324 → C0488Xe.c(), "putConfig(...)" at C0488Xe.java:117-118) VERIFIED
         (audited 2026-11-20: config creation is triggered by stream value 0 = connect success,
          FB.java:30-38, i.e. after the GMS connection stream starts)
     watch account must MATCH phone Google account: stream value -2 ⇒ Error.ACCOUNTS_MISMATCH,
         +5 ⇒ account match success  (FB.java:67-95)                                           VERIFIED
     then SYNC_TIME_ON_WATCH, REFRESH_WATCH_API, record opt-ins → Status.Success(peerNodeId)   VERIFIED
   OOBE finished broadcast ACTION_OOBE_FINISHED(byPhoneSwitching=true)                         VERIFIED
     (SettingsCompanion OobeFinishedReceiver:774-790)
```

### 5.0 What ends the watch's phone-switching step (watch-side evidence, added 2026-11-28)

The plugin is not what tells the wizard it is done. The watch's WearableService does, when it completes a
migration. From the watch log of the stock transfer (`captures/2026-11-27_stock-transfer/watch-wear.log`,
18:43:01 to 18:43:04):

1. The phone's connection is handled by the configuration `migrating_server` (`Migrating=true`), and the
   watch logs "Handling phone switching connection" and "Migrating from previous phone: <old node>".
2. Account matching runs (section 4's GMS control messages: `GET_ACCOUNTS`, `ACCOUNTS_RESPONSE`,
   `REMOVE_ACCOUNTS` with an empty list, `REMOVE_ACCOUNTS_CONFIRM`).
3. Both sides send `SyncStart`. The watch logs `onMigrationSucceeded`, then
   `terminateAssociation(oldNode=<old node>, reason=Migration Complete)`.
4. The watch removes its `phone_switching` capability 1.85 s after the sync and the wizard exits.

In that state the watch answers a `Connect` with `isMigrating=true`, whatever the phone sent. The system
app `com.google.wear.services` (`WearServices`, module `ConnectionSetup`) is what asks GMS for the
configuration: `putConfig: isIosPaired=false, isMigrating=<flag>`. It follows the Samsung setting
`phone_switching_status` (0 idle, 5 in the wizard's transfer step, 11 migration in progress). At boot on
2026-11-28 it put `isMigrating=false`.

OpenBridge implements steps 2 and 3 and sends `isMigrating=true` itself ("Phone switching" button, build of
23:56). Open: which phone action moves the watch from status 5 to 11, so that the configuration becomes
`migrating_server`. The wizard started from watch Settings used a stored classic address for the phone and
ignored the Pixel's Bluetooth events, which carry its separate LE identity address.

#### What the wizard itself waits for (added 2026-12-22)

The migration in WearableService does not end the wizard's screen "Check your phone to complete setup"
(`SecPhoneSwitchMigrationActivity`). The watch's setting `phone_switching_status` does, and only the value 2.
From the decompiled SetupWizard and WearServices of the watch:

| Status | Set when |
| --- | --- |
| 6, then 8 | The wizard saw a pairing. GMS gets `migrating_server`. The screen appears. |
| 12 | GMS reports "Accounts Matched". The cancel button goes away. |
| 11 | GMS reports "Connected". The data layer is done, the screen stays. |
| 2 | `/end_of_setup/rpc/companion_setup_complete` arrives in status 11. The wizard shows its end and exits. |

The same message in status 8 gives 7, and "Connected" then gives 2. In any other status, 12 included, it is
ignored (`CompanionSetupCompleteListener`). The stock plugin sends it with an empty body when its own setup
exits, three times, ten seconds apart (`zzgya`, called from `C1138kA`). The capture of 2026-11-27 stops four
seconds before that. WearableService routes it by its prefix `end_of_setup`, like the plugin's other messages.

On 2026-11-29 the user had cancelled the screen by hand a minute before the migration, so this step was not
seen to be missing. A cancel (after two minutes without a connection) and a restart of the watch both close
the screen and also remove the bond with the new phone (`removeNewCompanion`, `removeBondNewPhone`).

A `Connect` whose `isMigrating` differs from the watch's is an error for the wizard: WearableService reports
state -6, WearServices sets status 9, and the wizard removes the bond and shows "Connection failed". A link that
closes before the phone's `Connect` gives -4, with the same result. The watch writes its own `Connect` before it
reads the phone's (`depx.java`, `deqd.i` then `deqd.k`), so a phone can wait for it and answer in its mode.

Outside a transfer the watch closes the link after both greetings when the phone's node id is not the stored
`client_node_id` ("Mismatched node is attempting to connect"), and before any greeting when the address is in none
of its configurations. A finished transfer stores the new id. A new installation of OpenBridge has a new id.

When only the phone forgot the pairing, the watch still shows the phone as connected and is not visible. Android 16
refuses the phone's first pairing request ("already bonded") and sends `KEY_MISSING` on the watch. There
`KeyMissingReceiver` of WearServices removes the bond with the companion, and the next request succeeds.

### 5.1 Error / timeout handling (phase A–D). VERIFIED

`WearableBLEListener.Reason` outcomes (`BLEDeviceManager` + `WatchTransferRequesterImpl`):
- `BLE_CONNECTION_FAIL` / `BLE_DISCONNECTION` — GATT never connected / dropped after connect
  (`BLEDeviceManager.java:156-173`).
- `UUID_NOT_FOUND` — service `eed6d5cc…` absent in discovered services (`:429`). Would fire if the watch is
  not in an AC/switching mode that exposes the service.
- `SERVICE_BINDING_FAIL`, `NULL_POINTER` — local service/bind errors.
- `MODE_CHANGE_FAIL`, `POPUP_FAIL` — watch replied `result=false` (`WatchTransferRequesterImpl.java:80-82,117-119`).
- 10 s connect / 10 s per-exchange watchdog → `disconnectRunnable` → `failure(NULL_POINTER)`
  (`BLEDeviceManager.java:238-243,266-270`).
- Any failure → `callback.fail(reason)` → presenter `Status.FAIL` → reset error dialog; and the listener
  **always** `removeBond`s the watch (`WatchTransferRequesterImpl.java:40-44`).

### 5.2 Phase G error handling (abort/reset). VERIFIED (phone/plugin)

- `PhoneSwitchingSetupStep.Error ∈ {API_ERROR, ACCOUNTS_MISMATCH, CONNECTION_ERROR, CANCELLED}`
  (`WP3+:…/steps/phoneswitching/PhoneSwitchingSetupStep.java` enum; raised in `GB.java:344`, `FB.java:27,55,64,77`).
  `GMS_API_CREATE_CONNECTION_CONFIG_ERROR` is logged when `putConfig` fails for any reason (`GB.java:344-349`); that a
  GMS-less phone hits exactly this branch is INFERRED (audited 2026-11-20).
- Connect-retry window default **10 s** (`ConnectConfiguration.phoneSwitchingConnectRetryWindow`,
  `WP3+:…/init/configuration/ConnectConfiguration.java:158-168`; `GB.java:71`); while the GMS stream reports
  "no connect received" (`-4`) before the window expires it retries, after it fails `CONNECTION_ERROR`.
- SDK `SetupEngine.abort()` defaults `resetWatch=true`; a half-finished OOBE on next attempt forces
  `ERROR_RESET` (see `setup-flow.md` §7.4). Whether the watch actually wipes is **INFERRED** (watch firmware).

---

## 6. Final watch state — explicit answers

| Question | Answer | Confidence |
|---|---|---|
| After the §4 non-Samsung popup exchange, is the watch bonded to our phone? | **No.** The mode-change session is bond-less and GW `removeBond`s at the end (`WatchTransferRequesterImpl.java:43`). | VERIFIED |
| After the user taps **Transfer watch** on the watch and we re-pair (phase F), is the watch bonded to our phone? | **Yes** — a fresh BR/EDR bond via `createBond()` once the watch advertises `PHONE_SWITCHING_MODE` and is re-discovered. | VERIFIED (phone) |
| Is the data layer online after bonding, before OOBE? | **No.** The data-layer `ConnectionConfiguration` is created and owned by **GMS** in `PhoneSwitchingSetupStep` (`GB.java:298-324`, `putConfig`). Without GMS this is exactly where the phone side fails (`GMS_API_CREATE_CONNECTION_CONFIG_ERROR`). | VERIFIED (phone); watch-side UNKNOWN |
| Does the transfer keep the watch's data (no factory reset)? | **Yes, by design** — `isPhoneSwitching=true` engine adds only eSIM + DataSync, no wipe; strings promise "keep your apps, watch faces" (`WPstr tips_and_user_manual_transfer_watch_without_reset_desc`). | VERIFIED(phone)/INFERRED(watch retention) |
| What user confirmation happens on the watch screen? | At least: the watch shows a popup in response to `msg_popup_request` (content UNKNOWN); and the user manually invokes **Settings → General → Transfer watch**. Account-match and any on-watch "transfer to this phone?" confirmation are handled on the watch. Exact screens UNKNOWN. | INFERRED |
| Does transfer require a matching **Google account** on watch and new phone? | **Yes** on the completing OOBE step: `PhoneSwitchingAvailability{AVAILABLE, NO_GOOGLE_ACCOUNT, UNAVAILABLE, UNSUPPORTED_PHONE}`, `EnablePhoneSwitchingError{… NO_GOOGLE_ACCOUNT, WATCH_LOCKED, WATCH_FRP_LOCKED}`, stream `-2 ⇒ ACCOUNTS_MISMATCH`; plugin string "A Google Account is needed to transfer your watch to a new phone." (`WP3+ phoneswitching/*`; `FB.java:67-78`; `WPstr a_google_account_is_needed`, `transfer_watch_to_new_phone_description1`). | VERIFIED (requirement exists); whether a Samsung-account-only / account-less transfer is accepted by the **watch** is UNKNOWN |

**Bottom line for S3.x:** this BLE channel is cheap to re-implement with public APIs and lets our app *reach*
and *classify* an already-set-up watch and nudge it into phone-switching mode. But on a GMS-less GrapheneOS
phone it **cannot complete adoption by itself** — completion depends on (a) the user driving "Transfer watch"
on the watch, (b) a plain re-bond we *can* do, and (c) a Google-account-gated, GMS-owned data-layer handshake
we *cannot* currently satisfy. The decisive unknowns are watch-side and must be settled by capture (§ status).

---

## 7. Can our app drive it? — API & permission checklist

All phone-side operations in phases A–F use **public Android APIs**:

| Operation | Public API | Permission (runtime) |
|---|---|---|
| Scan for the watch + read mfr data/DeviceMode | `BluetoothLeScanner.startScan(ScanFilter{manufacturerData 0x0075}, SCAN_MODE_LOW_LATENCY)` | `BLUETOOTH_SCAN` (GW uses `neverForLocation`, so no location needed on Android 12+) |
| Connect GATT, MTU, discover, notify, write | `BluetoothDevice.connectGatt(TRANSPORT_LE)`, `requestMtu(512)`, `discoverServices`, `setCharacteristicNotification`, `writeDescriptor`, `writeCharacteristic(WRITE_TYPE_NO_RESPONSE)` | `BLUETOOTH_CONNECT` |
| Bond in phase F | `BluetoothDevice.createBond()` (`createBond(TRANSPORT_BREDR)` only if SDK≥37 **and** `useSemCreateBondDevice`; that branch then returns `false` — `DevicePairingManager.java:39-49`, audited 2026-11-20) | `BLUETOOTH_CONNECT` |
| (optional) background start / presence | CompanionDeviceManager `AssociationRequest` profile `COMPANION_DEVICE_WATCH` | `REQUEST_COMPANION_PROFILE_WATCH` (normal, manifest) |

GW's own manifest declares, among others: `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN` (`neverForLocation`),
`BLUETOOTH` / `BLUETOOTH_ADMIN` (legacy), and privileged extras we do **not** need
(`BLUETOOTH_PRIVILEGED`, `LOCAL_MAC_ADDRESS`, `BLUETOOTH_STACK`, `GET_ACCOUNTS_PRIVILEGED`) used by other
code paths (`WMres:AndroidManifest.xml:81-102,114,139`). **Our GATT client needs only `BLUETOOTH_CONNECT`
(+`BLUETOOTH_SCAN` for discovery).** The `BluetoothLeService` is just a local bound `Service`; we can inline
its logic. **VERIFIED.**

Gotcha worth carrying forward: GW always writes `WRITE_TYPE_NO_RESPONSE` and relies on
`onCharacteristicWrite`/`onGattDataSent` to pace the next 500-byte chunk (`BLEDataManager.java:387-395,413-423`).
A reimplementation must serialize writes the same way (one in flight) or risk dropped fragments.

---

## 8. Caveats & deltas vs. prior docs

- **Characteristic UUID correction.** The S3.2 brief header cited the data characteristic as
  `2fb6a5aa-28fa-441d-a470-55a75a52553a`. That value does **not** appear in the GW code. The real write/notify
  characteristic in the transfer service `eed6d5cc…` is **`2fb6a5aa-1219-4129-bc97-dd4df70613cd`**
  (`BLEDeviceManager.java:70-72`), matching `bt-surfaces.md` surface #8. The `…-28fa-441d-a470-55a75a52553a`
  form is the tail of GMS BLE char `ABDD3056-28FA-441D-A470-55A75A52553A` (bt-surfaces #17, unrelated, a GMS
  surface). Treat the brief's value as a transcription slip.
- The AES/ECDH handshake (types 0/1) and the whole account-verification JSON set are **documented but
  inert on our platform**; don't implement them.
- Everything past phase D that touches GMS (`putConfig`, the connection-state stream, account match) is the
  Samsung/Google side we cannot currently reproduce; see `setup-flow.md` §5/§7.4 and S0.1.
