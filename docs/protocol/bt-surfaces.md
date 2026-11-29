# S0.3 — Bluetooth surface census (BR/EDR + BLE)

Scope: every Bluetooth surface the Samsung companion stack touches when talking to a Galaxy Watch 6
Classic, as seen in `analysis/jadx-watchmanager` (Galaxy Wearable / "ThinUnifiedHostManager") and
`analysis/jadx-watch6plugin` (Watch6 plugin), cross-checked against
`repos/wearos-research/docs/btcomm.md` (field captures) and the microG PR #3473 sources (`analysis/pr_*`).

Date: 2026-11-19. Author step: S0.3.

## 0. Conventions

**Evidence labels**

- **VERIFIED**: read directly in decompiled code at the cited line.
- **INFERRED**: follows from verified code plus a reasoning step (stated), or from one external source.
- **UNKNOWN**: no code evidence in our trees. Needs a capture (H1) or another APK.

**Path prefixes used in citations**

| Prefix | Expands to |
|---|---|
| `WM/` | `analysis/jadx-watchmanager/sources/com/samsung/android/app/` |
| `WP/` | `analysis/jadx-watch6plugin/sources/` |
| `MG/` | `analysis/pr_play-services-wearable_core_src_main_java_org_microg_gms_wearable_` |
| `BTC` | `repos/wearos-research/docs/btcomm.md` |

**Method (reproducible)**

1. Every string matching a UUID shape (`"[0-9a-f]{8}-…"`, case-insensitive, including truncated prefixes) in both
   source trees. Result: 21 hits, all in watchmanager and all listed below. The plugin tree has **zero** UUID literals.
2. Every anchor UUID also searched as a pair of Java `long` literals (signed decimal and hex of MSB/LSB), in case
   `new UUID(msb, lsb)` was used. Result: no hits in either tree.
3. API sweep in both trees, excluding `androidx|kotlin|okhttp3|okio|org|dagger|javax|io|retrofit2|android`:
   `createRfcommSocket*`, `createInsecureRfcomm*`, `listenUsing*Rfcomm*`, `*L2cap*`, `connectGatt`,
   `BluetoothGattCallback`, `BluetoothGattServer*`, `openGattServer`, `ScanFilter`, `setManufacturerData`,
   `setServiceData`, `setServiceUuid`, `getServiceData`, `BluetoothLeAdvertiser`, `startAdvertising`, `startScan`,
   `startDiscovery`, `fetchUuidsWithSdp`, `ACTION_UUID`, `ParcelUuid`, `write/readCharacteristic`, `writeDescriptor`,
   `setCharacteristicNotification`, `requestMtu`, `createBond`, `getProfileProxy`, `CompanionDeviceManager`,
   `AssociationRequest`, `BluetoothDeviceFilter`, `.accept()`.
4. Read each hit's class and traced its callers.

**Negative results (VERIFIED by sweep)**

- No GATT server, no BLE advertising, no L2CAP CoC and no RFCOMM `accept()` anywhere in either tree. The phone side
  of the Samsung apps only scans, connects as a GATT client, connects as an RFCOMM client, and registers one
  SDP-only RFCOMM listener.
- `fafbdd20…` (Flow), `6a1eafb1…` (Flow15), `C9C92447…`, `ABDD3056…` and `a3c87500…` appear in **neither**
  Samsung tree. The Flow, Flow15 and BLE anchors come only from `BTC`. `a3c87500…` comes only from the microG PR.
- **The plugin has no socket or GATT code.** It talks to the watch through the GMS Wearable API
  (`com.google.android.gms.wearable.*` in 176 files). It also uses bond helpers (§5) and Samsung Accessory SDK
  remnants (§5). So the **data-layer RFCOMM link on the phone is owned by Google Play services, not by any Samsung
  APK**. This is the code-level reason why the watch needs GMS.

## 1. Master table: every UUID

Role column: **W** = watch, **P** = phone. "Server" means the side that holds the SDP record or the GATT database.

| # | UUID | Name in code | Transport | Server | Used by (file:line) | Purpose | Lifecycle | Evidence | OpenBridge |
|---|---|---|---|---|---|---|---|---|---|
| 1 | `5e8945b0-9525-11e3-a5e2-0800200c9a66` | `DATA_LAYER` | RFCOMM (SDP record) | **W** | `WM/twatchmanager/connectionmanager/util/BluetoothUuidUtil.java:32,184-194`; `WM/twatchmanager/connectionmanager/manager/SetupModeManager.java:30,58-60` | Wear OS data layer (u32 length + protobuf, per `BTC`). Samsung code only *checks whether it is in the watch's SDP list*. It never connects to it. | Present in the watch's SDP after OOBE / auto-connection mode, absent in setup mode (§3.3) | Presence check VERIFIED. W=server INFERRED (only the SDP presence is checked, and `BTC` says "Wearable is server"). Phone-side client is GMS: INFERRED (no connector in either Samsung tree) | **MUST**: RFCOMM *client* to the watch |
| 2 | `a3c87500-8ed3-4bdf-8a39-a01bebede295` | `WEAR_BT_UUID`, SDP name `"WearOS"` | RFCOMM | P or W (microG supports both) | `MG/BluetoothConnectionThread.java:57-61,149-155,219-221`; `MG/WearableImpl.java:80-104` | microG PR's choice for the data layer. Its test calls it "official", with no source given | n/a | Its *use by the Samsung or Google stack* is UNKNOWN: not in either tree, not in `BTC`. It conflicts with #1 | **Do not rely on it.** Use #1. Optional debug listener only (Q1) |
| 3 | `0aa62597-f040-42ef-82e4-0314fdfb7478` | `SAK_SECURE` / `UUID_SECURE` | RFCOMM, authenticated (`createRfcommSocketToServiceRecord`) | **W** | `WM/twatchmanager/sak/BluetoothSecureManager.java:19,32,55,110-123`; `BluetoothUuidUtil.java:31,185` | Opened only after SAK/GAK verification succeeds (`VerificationManager.java:126-131 → 194-198`). Reads are discarded and nothing is written. Its job is to **trigger authenticated pairing / bonding** | OOBE pairing, Samsung phones (or non-Samsung below SDK 33) only | VERIFIED (client side). W=server INFERRED: the phone only acts as client | **IGNORE** (skipped on our platform, §4) |
| 4 | `0bb62597-f040-42ef-82e4-0314fdfb7478` | `SAK_INSECURE` / `UUID_INSECURE` | RFCOMM, unauthenticated (`createInsecureRfcommSocketToServiceRecord`) | **W** | `WM/twatchmanager/sak/BluetoothInsecureManager.java:28,46,216-257,349-395`; `SetupModeManager.java:31,62` | Attestation exchange before bonding: public key, certificate chain, verify result. Framing in §2.2 | OOBE pairing, before the bond. Watch exposes it in setup mode | VERIFIED (client side and framing) | **IGNORE** (skipped on our platform, §4). Its SDP presence is a useful setup-mode signal |
| 5 | `0075ab21-4a48-4b42-4841-<hex(locale)>` | `PREFIX_LANG_UUID`, SDP name `"LocaleService"` | RFCOMM `listenUsingRfcommWithServiceRecord` (**SDP beacon only, never `accept()`ed**) | **P** | `WM/twatchmanager/connectionmanager/util/BluetoothUuidUtil.java:22,261-286`; opened in `WM/watchmanager/setupwizard/activity/BasePluginStartActivity.java:358-361`, closed in its `onDestroy` coroutine at `:87-96` | Publishes the phone UI locale (`lang_COUNTRY`, ASCII → hex) in the phone's SDP database so the watch OOBE can read it with an SDP query | Setup-wizard screens: `SetupWizardWelcomeActivity.java:652,715`, `WelcomeFragment.java:772`, `DeviceListFragment.java:290` | Registration VERIFIED. The watch reading it is INFERRED (nothing else reads it) | **OPTIONAL** (nice-to-have: watch OOBE language) |
| 6 | `d908aab5-7a90-4cbe-8641-86a553dbXXXX` | `PREFIX_DEVICE_ID_UUID` | SDP record on the remote (128-bit; last 4 hex digits = 2-byte device id) | remote | `BluetoothUuidUtil.java:21,51-73`; only caller `WM/twatchmanager/connectionmanager/manager/DeviceManager.java:98-110` (`getWearableDeviceFromBudsUUID`) | Model or device-id discovery for **Buds** | Bonded-device enumeration | VERIFIED | IGNORE (Buds only) |
| 7 | `eed6d5cc-c3b2-4d7b-8c6b-7acbf7965bb6` | `WEAROS_WATCH_UUID` (GATT service) and `AUTO_CONNECTION_MODE_UUID` (SDP) | **GATT primary service**. Also listed as an SDP UUID constant | **W** | `WM/twatchmanager/connectionmanager/manager/BLEDeviceManager.java:64-66,404-430`; `BluetoothUuidUtil.java:29` (constant declared but **never read**) | Samsung "watch transfer / mode-change" service (§2.1) | Watch already set up with another phone (AC mode), when the user picks it in Galaxy Wearable | VERIFIED | **SHOULD** (enables "move watch to this phone" without factory reset. Feeds S3.1) |
| 8 | `2fb6a5aa-1219-4129-bc97-dd4df70613cd` | `WRITE_CHARACTERISTIC_UUID` | GATT characteristic in #7 (and in #9) | **W** | `BLEDeviceManager.java:70-72,245-263`; write in `WM/twatchmanager/connectionmanager/communication/BLEDataManager.java:406-427` | Bidirectional pipe: phone **writes without response**, watch **notifies** | as #7 | VERIFIED | SHOULD (with #7) |
| 9 | `79d34772-bc93-4360-8244-42b50a4a2b27` | `RTOS_RING_UUID` | GATT primary service | Galaxy Ring | `BLEDeviceManager.java:67-69,418` | Same TLV pipe for Galaxy Ring (`RingDataManager`) | Ring re-pair / switch | VERIFIED | IGNORE |
| 10 | `00002902-0000-1000-8000-00805f9b34fb` | `CUSTOM_UUID_CONFIG` | GATT descriptor (standard CCCD) | **W** | `BLEDeviceManager.java:73,249-257` | Enable notifications on #8 (`ENABLE_NOTIFICATION_VALUE`) | as #7 | VERIFIED | SHOULD (with #7) |
| 11 | `1E4D4A34-70A0-0708-6AAC-2343A45596ED` / `ED9655A4-4323-AC6A-0807-A070344A4d1E` | `CHINA_UUID` / `CHINA_REVERSE_UUID` (byte-reversed) | SDP record | **W** | `BluetoothUuidUtil.java:27-28,39-49,202-211`; caller `WM/watchmanager/setupwizard/pairing/PairingProblemChecker.java:157` | China-region watch marker. A region mismatch with the phone gives `WEAR_OS_NOT_SUPPORTED_PHONE`. The reversed form is tried only on non-Samsung phones | After pairing (`problemCheckAfterPairing`) | VERIFIED | IGNORE (only check that it is absent on an EU/US watch) |
| 12 | `0000111e-0000-1000-8000-00805f9b34fb` | `PROFILE_HANDSFREE` | SDP (HFP-HF) | **W** | `BluetoothUuidUtil.java:33,196-200`; HFP connect in `WM/twatchmanager/util/BluetoothApiUtil.java:319-330` (callers `WearOSWatchPairingFragment.java:238`, `SetupWizardWelcomeActivity.java:135`) | Watch is a Hands-Free unit. After pairing, Samsung calls hidden `BluetoothHeadset.connect()` by reflection (`WM/watchmanager/sdllibrary/BluetoothHeadsetManager.java:11-17`) | Right after bonding | VERIFIED | OS-HANDLED (hidden API. Android auto-connects HFP for a bonded HF device. See Q6) |
| 13 | `0000184e-0000-1000-8000-00805f9b34fb` | `PROFILE_LE_AUDIO` (ASCS) | SDP/EIR UUID | remote | `BluetoothUuidUtil.java:34,213-217` | Buds 2 Pro / LE-Audio detection | — | VERIFIED | IGNORE |
| 14 | `00001101-0000-1000-8000-00805F9B34FB`, `2e73a4ad-332d-41fc-90e2-16bef06523f2`, `00001102-0000-1000-8000-00805f9b34fd` | `PROFILE_BUDS_STANDARD` (SPP) / `_BERRY` / `_FRIDAY` | SDP | remote | `BluetoothUuidUtil.java:35-37,224-259` | Fake-Buds detection and Buds name change. Note: `…34fd` is **not** the Bluetooth base UUID (it ends in `fd`, not `fb`) | — | VERIFIED | IGNORE |
| 15 | `fafbdd20-83f0-4389-addf-917ac9dae5b2` | "Flow" (`BTC`) | RFCOMM | **P** (`BTC`) | none in either Samsung tree | Unknown | Unknown | UNKNOWN (single source: `BTC`). The listener must be in GMS or the Google Wear OS app, because no Samsung code listens on it | **INVESTIGATE**. Plan a passive listener (Q2) |
| 16 | `6a1eafb1-61c0-42a0-8bb0-a336fb1c3f00` | "Flow15" (`BTC`) | RFCOMM | **P** (`BTC`) | none | Unknown | Unknown | UNKNOWN (as #15) | **INVESTIGATE** (Q2) |
| 17 | `C9C92447-8F77-4C63-9C79-25E71B4CA9B3` / char `ABDD3056-28FA-441D-A470-55A75A52553A` | GMS BLE service (`BTC`) | GATT | Unknown (`BTC` doesn't say) | none | Unknown. Hypothesis: GMS Wearable BLE transport or BLE reconnection path | Unknown | UNKNOWN | **INVESTIGATE** (Q3) |

UUID version notes (computed): `5e8945b0-…-11e3-…` is a **version-1 (time-based)** UUID with timestamp 2014-02-14,
one month before the Android Wear announcement. That is consistent with it being the original Wear data-layer UUID.
Every other custom UUID above is version 4 (random). The microG test comment that calls `a3c87500` a "variant-1
name-based UUID" is wrong: it is v4.

## 2. Protocols on the Samsung-owned channels

### 2.1 GATT "watch transfer" pipe (#7 / #8 / #10). VERIFIED

**Role**: phone = GATT client (`BluetoothLeService`), watch = GATT server.

Connection sequence (`WM/twatchmanager/connectionmanager/service/BluetoothLeService.java`):

1. `connectGatt(ctx, autoConnect, cb, TRANSPORT_LE=2)` at `:162`. On a disconnect before the first connect it retries up to 2 times (`:79-88`).
2. On `STATE_CONNECTED`: `requestMtu(512)` (`:28`, `:75`).
3. `onMtuChanged` → `discoverServices()` (`:116`).
4. Look for service `eed6d5cc…` (or ring `79d34772…`) (`BLEDeviceManager.java:404-430`). Then find char `2fb6a5aa…`, call `setCharacteristicNotification(true)` and write CCCD `0x2902 = 01 00` (`:245-263`). **Notify, not indicate.**
5. `onDescriptorWrite(GATT_SUCCESS)` → `onCCCSet` → `sendInitialData()` (`BluetoothLeService.java:99-109` → `BLEDeviceManager.java:117-120`).
6. Phone → watch: `setWriteType(1)` = **WRITE_TYPE_NO_RESPONSE** then `writeCharacteristic` (`BLEDataManager.java:413-423`). The next chunk is sent from `onCharacteristicWrite` (`:387-395`).
7. Watch → phone: `onCharacteristicChanged` (two overloads for pre- and post-API-33: `BluetoothLeService.java:40-50,134-143`).
8. Timeouts: 10 s connect and 10 s per exchange for watches (`WM/watchmanager/setupwizard/pairing/transfer/WatchTransferRequesterModule.java:21-22`). 60 s for the ring.

**Framing** (`BLEDataManager.java:25-34,181-214,429-450`):

```
message := type:u8 | length:u32 BE (value length) | value[length]
on the air: message split into ≤500-byte writes (BUFFER_SIZE=500, :25, :241-280);
            receiver concatenates until `length` bytes of value collected.
type: 0 = PUBLIC_KEY, 1 = CERTIFICATE, 2 = JSON, 3 = BYTE_ARRAY, 12 = NON_SAMSUNG_JSON
```

After a successful certificate verification, every chunk is encrypted with `CryptoManager.encrypt` (`:260-274`)
and every received chunk is decrypted (`:372-385`). The keys come from `SAKVerifier`
(`WM/twatchmanager/connectionmanager/crypto/CryptoManager.java:16,53-61,96-99`).

**Initial message depends on the phone vendor** (`WM/twatchmanager/connectionmanager/communication/WatchDataManager.java:520-528`):

- Samsung phone: `sendPublicKey()` (type 0). Then certificate exchange (types 0/1). Then `msg_verification_success`, and the link becomes encrypted.
- **Non-Samsung phone (our case): `sendDataTLV(json, 12)` with `{"msgId":"msg_popup_request","sender":"phone","data":{"category":2}}`** (`PopUp.DEPEND_ON_WATCH_STATUS`=2, `:192-205,369-372`). **No crypto.**

JSON vocabulary (`WatchDataManager.java:30-59,395-504`):

| Direction | `msgId` | `data` fields |
|---|---|---|
| P→W | `msg_feature_exchange` | `new_phone: true` |
| P→W | `msg_status_request` | — |
| P→W | `msg_account_info` | `account: [names…]`, `account_type: "com.osp.app.signin" \| "com.google"` |
| P→W | `msg_popup_request` | `category`: 0 RESET_ONLY, 1 RESET_AND_NEW_PHONE, 2 DEPEND_ON_WATCH_STATUS |
| P→W | `msg_mode_change_request` | `category`: 0 RESET, 1 NEW_PHONE, 2 BOND_LOSS_RECOVERY. `address`: phone BT MAC (`:172-190`) |
| P→W | `msg_verification_success` | `result: bool` |
| W→P | `msg_feature_exchange` | → phone answers `msg_status_request` |
| W→P | `msg_status_response` | `lock_activation`, `new_phone_activation`, `account_login`, `is_china`, `is_kids_mode`? |
| W→P | `msg_account_verify` | `status` (0 WATCH_NOT_LOGIN, 1 NOT_VERIFIED, 2 VERIFIED), `account_type`?, `stored_address`?, `address`? (watch BR addr) |
| W→P | `msg_popup_response` | `result`, `category` |
| W→P | `msg_mode_change_response` | `result`, `address`, `category` |
| W→P | `msg_verification_success` | → phone sets crypto verified and sends `msg_feature_exchange` |

Legacy watches use `LegacyWatchDataManager`: one write of `0x01`, and the write ack counts as success
(`…/communication/LegacyWatchDataManager.java:18-20`, `BLEDeviceManager.java:144-149`).

**When it runs**: `WatchTransferRequesterImpl.startModeChangeProcess` (`WM/watchmanager/setupwizard/pairing/transfer/WatchTransferRequesterImpl.java:192-211`)
is reached through `WearableDeviceController.movePairingFragment → WatchTransferFragment` when `isNeedWearOSReset`
(`WM/watchmanager/setupwizard/searching/WearableDeviceController.java:177-193`). It uses the JSON data manager only
if the advertised mode is `AC_SUPPORT_PHONE_SWITCHING_MODE(3)` or `AC_AUTO_SWITCHING_MODE(4)`
(`WM/twatchmanager/connectionmanager/define/WearableDevice.java:275-278`). Otherwise it uses the legacy 1-byte path.
The user actions map as: reset → `ModeChange.RESET` (`:176-177`), transfer → `NEW_PHONE` (`:214-215`),
bond-loss recovery → `BOND_LOSS_RECOVERY` (`:155-156`).

### 2.2 SAK insecure RFCOMM (#4). VERIFIED (phone = client)

```
frame := length:u16 BE (whole frame incl. 4-byte header) | type:u8 | more:u8 (1 = more frames follow) | payload[≤986]
type: 1 SAK pubkey, 2 SAK cert chain, 3 SAK verify result, 4/5/6 = GAK (Google attestation) equivalents, 8 internal error, 9 error
```

Sources: `BluetoothInsecureManager.java:20-28,216-257,349-395`, `WM/twatchmanager/sak/Constants.java:6-14`. Read buffer is 990 bytes.
The order is pubkey → cert chain → verify result. Then `onVerificationFinished` → connect the secure channel #3
(`VerificationManager.java:126-131,194-198`). If anything fails while the SAK pairing is pending, it falls back to plain
`createBond()` (`VerificationManager.java:45-53,70-78,161-172,268-278`).

## 3. BLE advertisement / scan-filter details

### 3.1 Scan configuration. VERIFIED

`WM/twatchmanager/connectionmanager/scanner/BluetoothLEScanner.java`:

- Filters (`:28-37`): two `ScanFilter`s, `setManufacturerData(id, new byte[0], new byte[0])` with **company id 117
  (0x0075, Samsung Electronics)** and **29952 (0x7500, the byte-swapped id, to tolerate firmware endianness bugs)**.
  The payload/mask is empty, so they match any Samsung manufacturer data.
- Settings: `SCAN_MODE_LOW_LATENCY` (`:39-46`). No service-UUID filter. No service-data filter.
- The BLE scanner is used for `ScannerMode` EASY_PAIRING, FIND_DEVICE, BACKGROUND_FIND_DEVICE,
  DEVICE_LIST_BLE_AC, MODE_CHANGE and DEVICE_LIST_DEVICE_ID. Everything else uses classic inquiry
  (`BluetoothAdapterScanner`) (`WM/twatchmanager/connectionmanager/manager/DiscoveryManager.java:219-237`).
- **On a non-SEP (non-Samsung) phone the device list uses the BLE scanner**: `DEVICE_LIST_DEVICE_ID`
  (`WM/watchmanager/setupwizard/searching/DeviceListFragment.java:293`). The BR/EDR EIR manufacturer data API
  (`semGetManufacturerData`) returns `null` off-Samsung (`WM/watchmanager/sdllibrary/BluetoothDeviceManager.java:25-28`).
  **So BLE manufacturer data is the only discovery signal on our platform.**
- Easy pairing ignores results with RSSI below −70 dBm (except rings) (`DiscoveryManager.java:48`, `onDeviceFoundEasyPairing`).
- `onScanResult` parses the **raw** scan record itself (`ManufacturerUtil.getManufacturerDataFromScanResult`,
  `WM/twatchmanager/connectionmanager/util/ManufacturerUtil.java:42-84`). It walks the AD structures, keeps every
  `0xFF` structure whose company id is `75 00` or `00 75`, and **concatenates their payloads** (adv + scan response).
  Before parsing, the merged payload gets a synthetic header back: `[len+3, 0xFF, 0x75, 0x00]` (`:16-31`).

### 3.2 Manufacturer-data payload formats. VERIFIED parse logic, INFERRED semantics

Offsets below are into the **re-headered** buffer: `b[0]`=len, `b[1]`=0xFF, `b[2..3]`=`75 00`, payload from `b[4]`.
Dispatch is in `DeviceManager.getWearableDevice` (`WM/twatchmanager/connectionmanager/manager/DeviceManager.java:224-241`).
It tries `SamsungMFFormat` first and falls back to the legacy `WatchMFFormat`.

**(a) `SamsungMFFormat`, "SS LE" type 3**: the current Samsung BLE format, and the one a Wear OS 4 Galaxy Watch is
expected to emit (INFERRED: it is the only format that yields `isWatchDevice()`). Source:
`WM/twatchmanager/connectionmanager/util/SamsungMFFormat.java`.

| Offset | Meaning | Ref |
|---|---|---|
| `b[5]` = `0x09` and `b[7]` = `0x02` | selects SS-LE (type 3). `b[5]=09, b[7]=00` gives SS-BR/EDR (type 2). `b[5]=00, b[6]=02` gives OLD (type 1) | `:426-443` |
| `b[8]` | **feature bitmap**. Each set bit appends a block: `0x01` packet number (1 B), `0x02` proximity (2 B: type, txPower), `0x04` device block (6 B), `0x08` connectivity (18 B), `0x10` associated-service-data (length-prefixed). Blocks follow in bit order from `b[9]` | `:444-463`, `:635-638` |
| device block `+0` | device category (`33` = WATCH gives prefix `"[Watch] "`, used by `isWatchDevice()`) | `:335-342`, `:240-247`, `:654-656` |
| device block `+1/+2/+3..5` | icon index / device status / 3-byte contact hash | `:380-387`, `:409-413`, `:326-333` |
| device block `+4` | "account" sequence byte (overlaps the contact hash. Code reads `DEVICE_TYPE+4`) | `:262-266` |
| assoc block `+0` | length L (block size L+1) | `:457-461` |
| assoc `+1..+2` | **2-byte device id** (model id → plugin rule) | `:389-399` |
| assoc `+3` | "bluetooth type" = **`DeviceMode`** (0 DEFAULT, 1 SETUP, 2 AC, 3 AC+phone-switch, 4 AC auto-switch, 5 phone-switch, 6 charging, 17 repairing, 21 transferring) | `:287-303`, `define/DeviceMode.java:12-20,35-60`, `DeviceManager.java:81-92` |
| assoc `+4` | associate flags: bit0 → 2 B contact CRC follows, bit1 → 6 B P2P MAC, bit2 → 9 B hash, **bit3 → BR/EDR MAC present** | `:268-285`, `:318-323`, `:579-587` |
| assoc `+5…` | OS version (`assoc+5`), then the optional fields above, then 6-byte BR MAC | `:470-480`, `:272-285` |

Setup-mode test (`isSetupMode`, `:615-633`): `features == 0x14` and `account ∈ {0x08, 0x09}` means "OOBE, pairing mode".
`features == 0x94` and `account ∈ {0x88, 0x89, 0x08, 0x09}` means "reconnect fail (& pairing mode)". The watch-path
code uses `DeviceMode` from the assoc block instead (`DeviceManager.java:81-92`).

**(b) `WatchMFFormat`, legacy "plugin device" format** (Tizen and early Wear OS watches. `WM/twatchmanager/connectionmanager/util/WatchMFFormat.java:29-99`):
`b[4]` version must be 1. `b[5..6]` serviceId (=`00 02`), `b[7..8]` pluginId (=`00 01`) → `isPluginDevice`. `b[9]` purpose
(1 SETUP, 2/3 AUTOCONNECTION, 4 WEARING, 5 SWITCHING). `b[10]` type (`0xFF` means a device id follows. bit `0x02` = HFP support).
`b[13..14]` device id. `b[15]` category. `b[16]` OS version. "WearOS" is chosen when `type == 0xFF` (`DeviceManager.java:168-207`).

**(c) Legacy LE↔BR address derivation** (Tizen era): BR→LE sets `addr[0] |= 0xC0` and rotates bytes 1-5 left by 1 bit.
LE→BR reverses it and takes the first nibble from the device name or EIR (`WM/twatchmanager/connectionmanager/util/WatchMFConverter.java:41-66,105-140,152-185`).
IGNORE for GW6 (the Wear OS path uses the scanned or advertised address directly, INFERRED).

### 3.3 SDP-based mode signals. VERIFIED code, INFERRED watch behaviour

- `SetupModeManager.isSetupModeUUIDStatus` (`SetupModeManager.java:46-67`): `fetchUuidsWithSdp()` (`:98`). The watch is
  in **setup mode iff its SDP has `SAK_INSECURE` and not `DATA_LAYER`**. **Dead code**: no class instantiates
  `SetupModeManager` (grep for `new SetupModeManager` / `checkSetupModeDevice`: only self-references).
- `BluetoothUuidUtil.isAutoConnectionMode` (`:184-194`): true iff `SAK_SECURE` is absent **and** `DATA_LAYER` is present.
  Its only call site discards the result (`PairingProblemChecker.java:161`).
- Takeaway for our app: after bonding, `fetchUuidsWithSdp()` on the watch and check for `5e8945b0…` before opening the
  data-layer socket. That gives a cheap readiness probe.

## 4. Pairing and association surfaces (non-UUID)

| Surface | Code | Behaviour on our platform (non-Samsung, GrapheneOS, SDK ≥ 33) | Evidence |
|---|---|---|---|
| SAK/GAK attestation gate | `WM/twatchmanager/sak/VerificationManager.java:378-420` | `!isSamsungDevice && SDK_INT >= 33` → `false`. **SAK RFCOMM (#3/#4) is never used.** | VERIFIED |
| Bonding | `WM/watchmanager/setupwizard/pairing/PairingFragment.java:1141-1165`; `…/smartswitch/usecase/WatchSwitchUseCase.java:144-157`; `WM/twatchmanager/manager/DevicePairingManager.java:33-52` | Plain `BluetoothDevice.createBond()`. `createBond(TRANSPORT_BREDR)` only when SDK ≥ 37 (Android 17). Samsung phones use the SEP `createBond` | VERIFIED |
| CDM association | `WM/watchmanager/setupwizard/permission/CDMUnifiedPermissionHelper.java:117-123` | `AssociationRequest` + `BluetoothDeviceFilter.setAddress(btAddr)`, `setSingleDevice(true)`, profile `android.app.role.COMPANION_DEVICE_WATCH` (manifest: `REQUEST_COMPANION_PROFILE_WATCH`, `analysis/jadx-watchmanager/resources/AndroidManifest.xml:138`) | VERIFIED |
| Bond management (plugin) | `WP/com/google/android/gms/internal/wear_companion/C1802lc.java:31,58` (reflective `cancelBondProcess` / `removeBond`); `WP/com/samsung/android/companionservice/cmc/receiver/CmcBluetoothBondStateReceiver.java:27-33` | Bond-state observation and unpair only. No transport | VERIFIED |
| Classic inquiry | `WM/twatchmanager/connectionmanager/scanner/BluetoothAdapterScanner.java:63-82`; `WM/watchmanager/nfc/NFCReceiverActivity.java:110` | `ACTION_FOUND` / `DISCOVERY_FINISHED`. On non-SEP phones it is only used for buds/ICONX modes | VERIFIED |
| SA (Samsung Accessory) SDK | `WP/com/samsung/android/sdk/accessory/*`, `WP/com/samsung/accessory/saproviders/sacameracontrolprovider/aidl/*` | IPC to a separate Samsung Accessory Service APK, which is not in our trees. No direct BT code here. The plugin `resources/` folder is empty, so no `accessoryservices.xml` is available to enumerate SAP profiles | VERIFIED (absence). Relevance to a Wear OS 4 watch UNKNOWN (Q5) |
| Google `wear.companion` `DiscoveryFilter` | `WP/com/google/android/libraries/wear/companion/discoveryfilter/DiscoveryFilter.java` | Fields: `advertisingGroup` (byte), `deviceName`, `includeWear2Devices`, `advertisingGroups`. **Never constructed** in the plugin. Scanning is delegated to GMS | VERIFIED |

## 5. Lifecycle map

```
[Galaxy Wearable on non-Samsung phone]
  welcome / device list ──► LocaleService SDP record registered (P server, #5) ─────────────┐
  BLE scan, Samsung mfr-data filter (0x0075/0x7500) ─► parse SS-LE: category=WATCH,      │
        device id, DeviceMode                                                             │
     ├─ DeviceMode=SETUP ─► createBond() (no SAK on SDK≥33) ─► CDM associate(WATCH) ─►    │
     │     HFP connect (#12) ─► plugin install ─► [GMS] RFCOMM client → watch #1 (data    │
     │     layer) ─► (Flow/Flow15 #15/#16, BLE #17: GMS-side, UNKNOWN timing)             │
     └─ DeviceMode=AC(3/4) ─► GATT #7/#8: TLV type 12 popup → status/account JSON →       │
           mode_change_request{NEW_PHONE|RESET|BOND_LOSS_RECOVERY}                         │
  setup activity destroyed ──► LocaleService closed ◄──────────────────────────────────────┘
```

## 6. What OpenBridge must implement

| Priority | Surface | Role for us | Notes |
|---|---|---|---|
| **MUST** | RFCOMM `5e8945b0-9525-11e3-a5e2-0800200c9a66` (#1) | client → watch SDP record | The whole Wear data layer (S0.1 framing). Probe SDP first (§3.3) |
| **MUST** | Bonding + CDM `COMPANION_DEVICE_WATCH` association | — | Plain `createBond()` is exactly what Samsung does on our platform. CDM gives background start and presence |
| **SHOULD** | BLE scan, manufacturer id 0x0075/0x7500 + SS-LE parser | observer | Detect the watch, its device id and `DeviceMode` (setup vs AC vs bond-loss) without GMS |
| **SHOULD** | GATT `eed6d5cc…` / `2fb6a5aa…` / CCCD (#7/#8/#10) | GATT client | Lets us ask an already-configured watch for `NEW_PHONE` or `BOND_LOSS_RECOVERY` instead of a factory reset. **The non-Samsung path is plaintext JSON (type 12)**. Feeds S3.1 |
| **INVESTIGATE** | RFCOMM Flow `fafbdd20…` / Flow15 `6a1eafb1…` (#15/#16) | server (per `BTC`) | Cheap step: register both and log any connections in debug builds |
| **INVESTIGATE** | GATT `C9C92447…` / `ABDD3056…` (#17) | unknown | Find out which side hosts it during H1 |
| OPTIONAL | LocaleService `0075ab21-4a48-4b42-4841-…` (#5) | SDP-only server | Register while onboarding to give the watch OOBE language |
| IGNORE | SAK secure/insecure (#3/#4) | — | Skipped by Samsung itself on non-Samsung SDK ≥ 33 |
| IGNORE | China (#11), Buds (#6/#13/#14), Ring (#9), `AUTO_CONNECTION_MODE` SDP constant, legacy WatchMFFormat/LE↔BR conversion, `a3c87500` (#2) | — | Not on the GW6 + non-Samsung path |

### LocaleService UUID construction (if implemented)

`hex = ASCII-hex(language + "_" + country)`. For example `en_US` gives `656E5F5553` (10 hex digits), so the string is
`0075ab21-4a48-4b42-4841-656E5F5553`. Java/Android `UUID.fromString` accepts the short final group and left-pads it,
giving `0075ab21-4a48-4b42-4841-00656e5f5553` (INFERRED from the OpenJDK lenient parse path. Confirm on device). The
`length()==5` padding branch (`BluetoothUuidUtil.java:264-267`) is dead code, because a hex string always has an even
length. We should build the full 12-digit form ourselves.

## 7. Open questions

- **Q1**: Is `a3c87500-8ed3-4bdf-8a39-a01bebede295` used anywhere in real Wear OS traffic? No Samsung code or capture supports it. Check with H1 SDP dump of the watch (`sdptool browse` / HCI snoop).
- **Q2**: Flow and Flow15 (#15/#16): which phone process listens, what protocol, and does the watch *require* them (for example, connection-health or reconnect) before the data layer works? These require a capture of a stock pairing with GMS.
- **Q3**: The `C9C92447…` GATT service: which side hosts it, and is it a BLE fallback for the data layer or a reconnection beacon?
- **Q4**: Does the GW6 advertise SS-LE (type 3) or the legacy format, and what are its device id and `DeviceMode` in setup, AC, and bond-loss states? Requires a BLE scan dump.
- **Q5**: Does Watch6's plugin still use any SAP (Samsung Accessory Protocol) RFCOMM channel through the separate Accessory Service APK, for example for camera-controller/gallery? We need that APK, plus the plugin's `res/xml` (missing from our extraction).
- **Q6**: Does GrapheneOS auto-connect HFP to the watch after bonding without the hidden `BluetoothHeadset.connect()`? If not, call features degrade (S2.x).
- **Q7**: Does the GATT transfer pipe address the watch by its BR/EDR identity address (the Wear OS path passes `wearableDevice.address` straight to `connectGatt(TRANSPORT_LE)`) or by a resolvable LE address?
