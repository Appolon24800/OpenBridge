# core/transport-bt — Bluetooth plumbing for the data-layer transport

Android library (`org.openbridge.transport.bt`, minSdk 29). Real code, no stubs. It does not depend on
`:core:transport` yet; see "Integration" below.

| File | What it does |
|---|---|
| `RfcommStreams.kt` | `RfcommStreams` / `PendingRfcomm`: the delegate interface for an RFCOMM byte stream (fakeable in JVM tests). `BluetoothSocketAddress`, `BluetoothAddresses` (validate, normalise, bytes ⇄ string). |
| `RfcommSocketAdapter.kt` | `RfcommSocketAdapter : java.net.Socket`: a connected RFCOMM stream presented as a connected `Socket`. Streams, liveness and `close()` are delegated. TCP-only calls (connect/bind/half-close/urgent data/non-zero `SO_TIMEOUT`) throw `SocketException`, and TCP tuning knobs are remembered but have no effect. |
| `RfcommClient.kt` | `RfcommClient`: open → `beforeConnect` → `connect()`, with retries (exponential backoff, optional insecure fallback), cancellation from another thread, and every failure attached to `RfcommConnectException`. `WearUuids.DATA_LAYER` = `5e8945b0-9525-11e3-a5e2-0800200c9a66` (bt-surfaces.md §1 #1). |
| `AndroidRfcomm.kt` | Android bindings: `BluetoothSocketStreams` (wraps `BluetoothSocket`), `AndroidRfcomm.opener/client/connect` (`createRfcommSocketToServiceRecord` or the insecure variant; cancels discovery before each connect). |
| `SamsungAdvertisement.kt` | Samsung BLE manufacturer-data parser (company id 0x0075, also the byte-swapped 0x7500), following bt-surfaces.md §3.1-3.2: AD-structure walk and payload concatenation (`ManufacturerUtil`), SS-LE feature blocks, category 33 = watch, device id, `DeviceMode`, setup-mode test, BR/EDR address derivation (`br[i] = key[5-i] xor le[i]`, `SamsungMFConverter`), SS BR/EDR and legacy `WatchMFFormat`. Every read is bounds-checked. |

## Usage

```kotlin
// Off the main thread, with BLUETOOTH_CONNECT granted:
val socket: java.net.Socket = AndroidRfcomm.connect(adapter, watchDevice)          // DATA_LAYER UUID
// later (:core:transport): WearableConnection.overSocket(socket, config, listener).start()

// From a BLE ScanResult:
val ad = result.scanRecord?.bytes?.let(SamsungAdvertisement::fromScanRecord)
if (ad?.isWatch == true) { ad.deviceIdHex; ad.mode; ad.bredrAddress(result.device.address) }
```

## Tests

`./gradlew --no-daemon -Dkotlin.compiler.execution.strategy=in-process :core:transport-bt:testDebugUnitTest`
(plain JUnit 4 on the JVM; no Robolectric, no Android framework calls). They cover the socket adapter (stream
delegation, close semantics, a blocked reader unblocked by close, rejected TCP operations), the client
(retries and backoff, insecure fallback, failure aggregation, no retry on `SecurityException`, cancellation),
address helpers, and the advertisement parser (synthetic SS-LE/BR-EDR/legacy adverts, scan-record
concatenation, swapped company id, truncation at every length).

## Unverified (needs a real GW6 scan, bt-surfaces.md Q4)

- Which format the GW6 advertises. SS-LE is inferred.
- Samsung's code reads the OS version at assoc+5, and the BR-address key at assoc+5+(optional fields). Those
  offsets overlap. The parser mirrors the code, so `osVersion` may really be the first byte of another field.

## Integration (later step)

When `:core:transport` joins the root build, add `api(project(":core:transport"))` here and an
`RfcommTransport` helper: `WearableConnection.overSocket(AndroidRfcomm.connect(...), config, listener)`.
