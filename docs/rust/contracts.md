# How the parts of the Rust app fit together

OpenBridge is a Rust library, `libopenbridge.so`, and a thin Android shell in Kotlin. The rules, the
protocol, the storage and the interface are in Rust. The shell only calls the Android classes that have no
native interface: Bluetooth sockets, the notification listener, media sessions, Health Connect, the
foreground service.

| Part | Content |
| --- | --- |
| `crates/transport` | Frames, message pieces, the connection, channels, and the session that reconnects |
| `crates/datalayer` | Companion records, opening messages, notifications, alarms, what the watch says about itself, and what the phone asks of it |
| `crates/media` | The two media protocols of the watch, the choice of the session, the volume scale |
| `crates/health` | The Samsung Health sync, the inbox, the store, and the Health Connect records |
| `crates/proxy` | Flow15 and the relay |
| `crates/app` | Settings, the engine that decides, the JNI calls, the interface's data |
| `ui` | The interface, in Slint |
| `android` | The shell |

`crates/transport/src/api.rs` is what the feature crates build on. A feature implements `Listener`. The
`Router` calls the features in wire order: companion records, opening messages, alarms, notifications,
the two media protocols, health, watch control, watch info.

## The calls between Rust and Kotlin

Package `org.openbridge.app`. Structured values cross as JSON text, bytes as `ByteArray`. A missing or
null member means "unknown". Kotlin decides nothing: it reports, and it does what it is told.

### `object Native`: Kotlin calls Rust

`System.loadLibrary("openbridge")` in its `init`. Every method returns at once unless noted.

```kotlin
external fun start(filesDir: String, databaseDir: String, legacyPrefs: String, phone: String) // Application.onCreate, once
external fun resume()                       // boot, app update, window opened: connect when the setting is on
external fun serviceUp()                    // the service is in the foreground
external fun serviceFailed(message: String) // it could not go to the foreground
external fun serviceGone()                  // onDestroy
external fun networkChanged(type: Int, metered: Boolean) // -1 none, 0 cellular, 1 Wi-Fi, 2 Bluetooth, 3 Ethernet, 4 VPN, 5 unknown
external fun bluetoothChanged(on: Boolean)
external fun permissionsChanged()           // window resumed, or a permission answer arrived
external fun windowVisible(visible: Boolean)
external fun unlocked()                     // the user unlocked the phone: one attempt when the watch is away
external fun safeArea(top: Int, bottom: Int) // physical pixels
external fun themeChanged()
external fun back(): Boolean                // false: at the home screen, let the system leave
external fun framesDrawn(): Boolean

external fun wantsNotification(packageName: String, flags: Int, template: String?, category: String?): Boolean // before images are drawn
external fun listenerConnected(notifications: String, images: Array<ByteArray>) // JSON array, all of them
external fun listenerGone()
external fun notificationPosted(notification: String, images: Array<ByteArray>)
external fun notificationRemoved(notification: String) // {package,id,tag,key}

external fun mediaChanged()                 // any session or its state, metadata or queue
external fun audioChanged(outputs: Boolean) // the volume, or with true the outputs

external fun bondedChanged()
external fun deviceNear(address: String)    // a Bluetooth link with it opened
external fun keyMissing(address: String)    // it lost the keys of its pairing (Android 16)
external fun diagnostic(line: String)       // for the log file only: an event of the Bluetooth stack, a crash
external fun scanResult(address: String, name: String?, rssi: Int, record: ByteArray)
external fun scanFailed(message: String)
external fun watchHeard(address: String, name: String?, rssi: Int, record: ByteArray) // while listenForWatch is on
external fun watchListenFailed(message: String)
external fun woken()                        // the time of wakeIn is over
external fun gattEvent(event: String, status: Int, data: ByteArray?) // "ready", "written", "data", "failed" (data: UTF-8 reason)
external fun healthPermissionsAnswered(granted: Int)
```

`legacyPrefs` is every SharedPreferences file of the Kotlin app (up to 0.3.2) as
`{"openbridge": {"key": value, ...}, "cw_node": {...}, "openbridge_seq": {...}, "openbridge_bridger": {...}}`.
Rust imports it once. `phone` is `{model, brand, release, sdk, buildId, ownPackage, language, country, script,
variant, unicodeExtension, version}`.

### `object Platform`: Rust calls Kotlin

All `@JvmStatic`, from any thread. An exception reaches Rust as an error, with
`SecurityException` told apart from the rest. Methods that need a window do nothing without one.

```kotlin
fun startService(title: String, text: String); fun updateService(title: String, text: String); fun stopService()
fun permissions(): String   // {nearby, scan, postNotifications, notificationAccess, bluetoothOn}
fun phone(): String         // the same object as above, read again (the locale changes)
fun look(): String          // {seed: 0xRRGGBB|absent before Android 12, dark, animations}
fun timeZone(): String      // {id, rawOffset, offsetNow, offsetInTenDays, nextTransition} in ms; nextTransition null when none
fun openRfcomm(address: String, uuid: String): Int // a handle; not connected yet
fun connectRfcomm(handle: Int)                     // blocks; close(handle) from another thread ends it
fun listenRfcomm(name: String, uuid: String): Int
fun accept(handle: Int): Int                       // blocks; the handle of the peer's socket
fun remoteAddress(handle: Int): String
fun read(handle: Int, buffer: ByteArray): Int      // -1 at the end
fun write(handle: Int, data: ByteArray)            // whole, then flush
fun close(handle: Int)                             // never throws
fun bonded(): String        // [{address, name, fixed}]: fixed unless the address may be a private one of Bluetooth LE
fun startScan(); fun stopScan(); fun createBond(address: String): Boolean
fun listenForWatch(on: Boolean)             // the advert of a watch that is away, in the low power mode
fun wakeIn(millis: Long)                    // an inexact alarm that wakes the phone
fun stayAwake(millis: Long)                 // while a watch that came back is connected, 0 to end it
fun isLinked(address: String): Boolean      // any Bluetooth connection with it
fun fetchServices(address: String): Boolean // the answer is a Native.diagnostic
fun snapshot(): String; fun systemLog(): String // text for the log that is sent
fun shareLog(path: String)                  // a copy in Downloads, then the share menu
fun gattStart(address: String, service: String, characteristic: String, mtu: Int, request: ByteArray)
fun gattStop()
fun associate(address: String?); fun associations(): String // [address]
fun requestNearby(); fun requestPostNotifications(); fun openNotificationAccess(); fun openBluetoothSettings()

fun cancelNotification(key: String)
fun cancelNotificationNow(key: String) // at once: the notification of a ringing alarm
fun refreshNotifications()  // Kotlin answers with Native.listenerConnected when a listener is bound
fun runAction(path: String, action: Int, inputs: String): Boolean // action -1: the content intent; inputs {resultKey: text}
fun forgetActions(paths: String) // keep only these: [path]

fun followMedia(on: Boolean)
fun mediaSessions(): String // see below
fun audio(): String         // {volume, max, muted, dndBlocksMedia, outputs:[{id,type,address,name}]}
fun mediaCommand(token: Long, command: String, value: String?): Boolean
fun setVolume(volume: Int); fun adjustVolume(direction: Int) // -1, 1; 100 mute; -100 unmute
fun appInfo(packageName: String): String // {label, version, versionCode: long|null}
fun appIcon(packageName: String, pixels: Int, format: String): ByteArray? // "png" or "webp"
fun installedApps(): String // [{package, label, launcher}]

fun healthStatus(): String  // {provider: "available"|"update"|"missing", granted, needed, skinTemperature}
fun healthInsert(records: String): String // {ids: [string|null]} null: refused. With {error} too when it failed, and then ids has what went in
fun healthDelete(type: String, ids: String): String // {} or {error}
fun healthDeleteAll(): String // {} or {error}
fun requestHealthPermissions(); fun openHealthSettings()
```

A notification: `{package, id, tag, key, path, postTime, userId, workProfile, flags, template, groupKey, group,
category, color, priority, groupAlertBehavior, when, vibrate:[long]|null, channel:{id, importance, vibrates,
sound:bool, vibration:[long]|null}|null, title, text, subText, bigText, summary, lines:[text],
conversationTitle, isGroupConversation, showWhen, chronometer, chronometerDown, progress, progressMax,
progressIndeterminate, contentIntent:bool, actions:[{title, intent:bool, allowGeneratedReplies,
inputs:[{resultKey, label, allowFreeForm, choices:[string]}]}], messages:[{sender, senderKey, text, time}],
images:{app, small, large, picture}, smallIsVector}`. A text is `{html}` when it has spans and
`{plain}` when not. An image is an index in the `images` argument: PNG, at most 56, 40, 48 and 320 pixels.
`path` is empty: Rust fills it in, and names an action by the notification's `key` plus the index. So
the `path` argument of `runAction` and `forgetActions` is the notification key.

A media session: `[{token, package, label, state, position, speed, updated, actions, queueId, playbackType, title,
artist, album, duration, mediaId, art, custom:[{name, action, showOnWear}], reservePrevious, reserveNext,
queue:[{id, mediaId, title, subtitle, description, uri}]}]`, in Android's order. `token` numbers a controller for
the life of the process. `updated` is when its state or metadata last changed (elapsedRealtime). `art` is a
Base64 JPEG of at most 400 pixels and 32 KiB. The commands of `mediaCommand` are `play`, `pause`, `next`,
`previous`, `seek` (ms), `custom` (action id), `queue` (item id) and `key` (key code).

A health record: `{type, start, end, offset, ...}`, times in ms and `offset` in seconds. `type` is the class name in
Health Connect (`StepsRecord`). The value members: `count`; `meters`; `kilocalories`; `samples:[{time, value}]`;
`value`; `stages:[{start, end, stage}]`; `exerciseType`; `floors`; `kilograms`; `percent`;
`kilocaloriesPerDay`; `baseline` with `deltas:[{time, value}]`. `end` is absent for an instant. The
watch's model is in `device`.
