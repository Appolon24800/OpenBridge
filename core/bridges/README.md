# core/bridges: notification and media bridges

Android library, `org.openbridge.bridges`. It turns phone events into application payloads for the peer
and peer commands into phone actions. It reaches the data layer only through `BridgeSession`, a
one-method interface (`send(path, payload): Boolean`) that the app backs with the transport's `sendRpc`.

| File | Role |
|---|---|
| `BridgeCodec.kt` | `BridgeCodec` has four operations: encode a posted or removed notification, encode a media state, decode a media command. `LoopbackCodec` is the `DataOutputStream` format of message-catalog.md §10, for the fake watch only. `RealWatchCodec` is a placeholder that throws. `BridgePaths` are the loopback paths under `/wearable/`. |
| `NotificationBridge.kt` | Sends notification listener events (posted, removed) to `/wearable/notification`. It forwards what it sees while running and does not replay. |
| `MediaBridge.kt` | Sends the active media session to `/wearable/media` (debounced) and runs commands from `/wearable/media/command` (play, pause, next, previous, volume up, volume down) through `MediaControllerPort`. `AndroidMediaSessionSource` reads `MediaSessionManager`. |
| `BridgeSession.kt` | The send interface. |

Both bridges run with `LoopbackCodec` on the DEV-TCP transport. On the real Bluetooth transport the app
keeps them off. The stock Galaxy Watch uses Samsung's formats (`/wcs_extension/sysui/notification/...`
and `/adaptive_media_bridging/rpc/...`), and no capture has shown a real notification or media command
yet (HANDOFF.md resume step 4, docs/samsung/companion-identity.md section 7). The stock plugin's
notification code is in
`analysis/s3.2/plugin/jadx5/sources/com/samsung/android/companionservice/notificationbridge/datalayer`.
A call bridge (docs/porting/port-inventory.md) has not been started.

Tests: `BridgeTest`, 6 tests with JVM fakes for the session and the media source.
