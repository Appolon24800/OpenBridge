# Media bridge (Samsung's "adaptive media bridging")

Recorded 2026-11-29 between 05:20 and 05:40 on the Ubuntu VM, after the research thread for it stopped at 03:00 with only `tools/nano_schema.py` written. Sources: the stock phone plugin (`analysis/s3.2/plugin/jadx3`, Wear Companion SDK: `AbstractC1388oS`, `C0723d`, `VT`, `IT`, `ZU`, `DS`, `GT`), the watch's media app (`analysis/watch/jadx/WearMediaSessions`, which keeps the field names in package `A3`), and the stock capture of 2026-11-27 (`captures/2026-11-27_stock-transfer/hci.log`). Nothing in sections 1 to 3 ran against the watch; section 4 has the runs of 2026-11-29. Section 5 was added on the desktop the same day: the plugin's older media control, read from the plugin's dex with baksmali and from the watch's media controller (`analysis/watch/jadx/SecMediaController`). `python3 tools/nano_schema.py <dir> --reach <Class> --cross <other dir>` recovers the schemas and matches the names.

## 1. What carries media control

The watch's media app (decompiled as WearMediaSessions) looks for a reachable phone node that advertises the capability `adaptive_media_bridging` (`sources/p048f4/e.java:84`, `W3/h.java:98`). On such a node it sends its requests on `/adaptive_media_bridging/rpc/watch_request` and listens on `/adaptive_media_bridging/rpc/media_update` (`W3/h.java:293`). The stock plugin registers the two paths in `AbstractC1388oS` (`I7.a(VT.class)` for the update, `I7.a(C0723d.class)` for the request) and advertises the capability as `com.samsung.wearable.watch6plugin`.

On the wire (S21 capture, 2026-11-27):

```
1810 18:43:02.084 P->W set_data_item wear://b289a3f5/capabilities/com.samsung.wearable.watch6plugin/<digest>/w_media_control            s
1818 18:43:02.095 P->W set_data_item .../w_apps_media_controller          s
1827 18:43:02.111 P->W set_data_item .../adaptive_media_bridging           d
1834 18:43:02.124 P->W set_data_item .../third_party_media_controls        d
2657 18:43:06.834 P->W rpc #43 /adaptive_media_bridging/rpc/media_update len=6   pkg=com.samsung.wearable.watch6plugin
4642 18:43:19.441 W->P rpc #33 /adaptive_media_bridging/rpc/watch_request len=293 pkg=com.samsung.android.wcs.extension
4646 18:43:19.470 P->W rpc #72 /adaptive_media_bridging/rpc/media_update len=40  pkg=com.samsung.wearable.watch6plugin
```

The S21 had `adaptive_media_bridging` with payload `d`, and the watch used its media bridge. So `d` does not mean "removed": a present capability has payload `s` (static) or `d` (dynamic), and a capability is removed by deleting its data item. The same holds for the plugin's `third_party_media_controls` (`d`) and for the watch's own records.

The three messages of the capture:

| Packet | Direction | Path | Bytes |
| --- | --- | --- | --- |
| 2657 | phone to watch | media_update | `120022020801`: `sessionStateList` empty, `options.stateLost` true |
| 4642 | watch to phone | watch_request | 293 bytes: a subscription with token `60b1fddf-4c97-4933-898d-83e9fd412249`, two subscriptions named `OA` and `auto-launch` |
| 4646 | phone to watch | media_update | `0a24 <token> 1200`: the token, no session |

The S21 had no media session during the capture, so no session state and no command of the watch was ever recorded.

## 2. The messages

Field names from the watch's media app (`A3`), numbers and types confirmed on both copies and on the capture. All are proto2: a field that is not set is not on the wire.

### watch_request (`a1`, plugin `C0723d`)

```
message WatchRequest {
  1: CommandRequest mediaCommandRequest_     // plugin IT
  2: SubscriptionRequest subscriptionRequest_ // plugin ZU, U0
}
message CommandRequest {                      // plugin IT, watch S
  1: repeated SessionCommands sessionCommands_ // plugin C2027zU, watch C0049y0
  2: string requestToken_
}
message SessionCommands { 1: string sessionId_; 2: repeated Command mediaCommands_ }
message SubscriptionRequest {                 // watch U0
  1: string requestToken_
  2: repeated Subscription subscriptions_     // watch Q0: 1 name_, 2 sessionCriteria_, 3 sessionFieldMask_, 4 subscriptionOptions_
  3: Options options_ { 1: bool stateLost_ }
}
```

### media_update (`C0002a0`, plugin `VT`)

```
message MediaStateUpdate {
  1: string activeSubscriptionRequestToken_
  2: SessionStateList sessionStateList_ { 1: repeated MediaSessionInfo sessionStates_ }   // plugin HU { repeated DS }
  3: map<string, bytes> mediaAssets_        // artwork and icons by digest
  4: Options options_ { 1: bool stateLost_ }
  5: string lastCommandRequestToken_        // the token of the command request this update answers
}
message MediaSessionInfo {                   // watch C0015h, plugin DS
  1: string sessionId_
  2: string packageName_
  3: CertificateHistory certificateHistory_ { 1: repeated bytes certificateDigests_ }
  4: string applicationLabel_
  5: string applicationIcon_
  6: string monochromeIcon_
  7: DeviceVolume deviceVolume_ { 1: int32 minVolume_, 2: int32 maxVolume_, 3: int32 volume_, 4: bool isMuted_ }
  8: bool playWhenReady_
  9: enum playbackState_          // 0 STATE_UNSPECIFIED, 1 STATE_IDLE, 2 STATE_BUFFERING, 3 STATE_READY, 4 STATE_ENDED
 10: PlaybackPosition playbackPosition_ { 1: Duration position_, 2: Timestamp positionTimestamp_ }   // seconds (1) and nanos (2)
 11: float playbackSpeed_
 12: int32 currentMediaItemIndex_
 13: MediaMetadata mediaMetadata_ { 1: title_, 2: subtitle_, 3: description_, 4: artist_, 5: Duration duration_, 6: artwork_, 7: colorScheme_, 8: mediaUri_ }
 14: Queue queue_ { 1: repeated QueueItem { 1: isSeekable_, 2: isPlaceholder_, 3: mediaMetadata_ } }
 15: CustomActionList customActionList_ { 1: repeated { 1: isEnabled_, 2: name_, 3: action_, 4: displayIcon_ } }
 16: PlayerCommands playerCommands_          // 1 supportsPlayPause_, 2 supportsSeekInCurrentMediaItem_, 3 supportsSeekToPreviousMediaItem_, 4 supportsSeekToPrevious_,
                                             // 5 supportsSeekToNextMediaItem_, 6 supportsSeekToNext_, 7 supportsSeekBack_, 8 supportsSeekForward_, 9 supportsSetDeviceVolume_, 10 supportsAdjustDeviceVolume_
 17: bool reserveSpaceForPrevious_
 18: bool reserveSpaceForNext_
 19: bool mediaNotificationActive_
 20: map<string, Value> wearMediaBundle_
 21: enum playbackType_
 22: SelectedMediaRoutes selectedMediaRoutes_
 23: bool isPlaying_
 24: LatestEventTimestamps latestEventTimestamps_
}
```

### Command (the oneof `P`, plugin `GT`)

From how the watch's own controller builds them (`sources/S3/b.java`, `sources/R3/j.java`: each builder is followed by the name of the call):

| Field | Message | Meaning |
| --- | --- | --- |
| 1 | `{ 1: bool play_ }` | play (true) or pause (false) |
| 2 | empty | seekToNext |
| 3 | empty | seekToPrevious |
| 4 | `{ 1: Duration position_ }` | seek to the position |
| 5 | empty | seekForward |
| 6 | empty | seekBack |
| 7 | `{ 1: int32 deviceVolume_ }` | set the phone's volume |
| 8 | empty | increaseDeviceVolume |
| 9 | empty | decreaseDeviceVolume |
| 10 | `{ 1: bool deviceMuted_ }` | mute or unmute the phone |
| 11 | `{ 1: string customAction_, 2: map extras_ }` | a custom action of the player |
| 12 | `{ 1: int32 itemIndex_ }` | go to the queue item |

The plugin's handler of these commands (`C0225Kn.d`) did not decompile, so the phone-side effect of each is known only from the watch's names.

## 3. What OpenBridge does

- `core/datalayer/media/MediaMessages.kt` decodes the request and encodes the update by hand (`ProtoWriter`, `ProtoReader`). The two stock updates are golden vectors and encode byte for byte; the stock request decodes to its token and its two subscription names.
- `MediaBridge.kt` is the last link of the session's listener chain. A subscription stores its token and is answered at once with the phone's sessions. A command request runs the commands on the host, then answers with the sessions and the command request's token as `lastCommandRequestToken`. The engine pushes the sessions 250 ms after a change of the phone's media session. With the switch off, a subscription gets an empty list and nothing is remembered.
- `CompanionProfile.SAMSUNG_WATCH6_PLUGIN` advertises `adaptive_media_bridging` as the plugin, with payload `s`.
- `core/bridges/AndroidMediaHost.kt` maps the active session: `sessionId_` is `phone:<package>`, the label and package of the app, the volume of the music stream with its range, `playWhenReady` and `isPlaying` from the state, the position, title, artist and duration, the album art (`artwork_` is the SHA-1 of a JPEG of at most 400 pixels and 32 KB, sent once per connection in `mediaAssets_`), and `playerCommands_` from the actions the player supports (the volume is the phone's, so it is always offered). Next and previous count when the player declares `ACTION_SKIP_TO_NEXT` or `ACTION_SKIP_TO_PREVIOUS`, or offers a custom action whose id or name ends in `skip next`, `next track` or `skip previous`, `previous track`. It applies the commands on the session's transport controls and the music stream. Next and previous run the session's own action, else that custom action, else the media key.
- The home screen has the Media control line and switch (`media_enabled`, default on). The Media screen shows the session and has buttons that send the same commands from the phone.

Inferred, and marked so in the code:

- `playbackState_`: the stock plugin maps media3's Player states one to one, and it reads a media3 controller. From the framework's states, paused, playing and seeking are READY (play or pause is told by `playWhenReady_`), buffering and connecting are BUFFERING, stopped is ENDED, none and error are IDLE.
- The command table comes from the watch's side only. No command was captured.
- The stock phone sent `stateLost` at connect, before any subscription. OpenBridge does not; what makes the watch ask again after a reconnect is the new subscription it sends.

Not done:

- The subscription's `sessionFieldMask_` and `sessionCriteria_` are read for the names only. OpenBridge sends the same fields whatever the mask asks.
- Artwork size: 400 pixels and 32 KB are a choice, not a captured value. The application icon, the monochrome icon, custom actions, playback speed, routes and the wear bundle are not sent. The queue is section 6.
- The S21 also advertises `w_media_control` and `w_apps_media_controller`. OpenBridge advertises the second since section 5; the watch's volume control uses it. The first is for watches before One UI 5 Watch.

## 4. Hardware runs of 2026-11-29

Pixel 10a with `com.juananzzz.resonus` as the active session, Galaxy Watch6 Classic on Wear OS 6.0.
The watch's logs come from its wireless debugging, which went off at 14:17 and was back at 16:10.

**Delivery.** The first session with `unknown5 = 0` (13:30) was acknowledged: the watch's media app
logs `Sent messageId … SubscriptionRequest` and no `Timed out listening for response`, and its
`MediaLinkService` logs `Media message received` for every `media_update`. All later sessions timed
out and retried nine times with backoff. The cause was the request ids, not the media bridge
(message-catalog §6.1).

**Next and previous.** resonus declares actions 7339981: no `ACTION_SKIP_TO_NEXT`, no
`ACTION_SKIP_TO_PREVIOUS`, and two custom actions, `expo.modules.audio.action.SKIP_NEXT` ("Skip Next")
and `…SKIP_PREVIOUS` ("Skip Previous"). OpenBridge reported next and previous as unsupported, and the
watch's controller turned both buttons into a seek: `Sent "seekCurrentMediaItemToPosition(37571)`
command`, 10 s from the paused position of 27571 (command field 4). Play and pause come as field 1.
With the two commands reported, the watch's code sends field 2 and field 3 (`S3.b.g`, `S3.b.h`).
The fix is in `playerCommands` and in `next()` and `previous()` of the session source. Seen on the watch
at 16:54 and 16:55: the next button logged `Sent "seekToNext" command` and the track changed from
"Waited All Night" to "Baddy on the Floor"; the previous button logged `Sent "seekToPrevious" command`.

**Volume.** Turning the crown on the watch's media controller sent
`/w_apps_media_controller/control_volume` 16 times between 13:31:05 and 13:31:17, all to node
`2a83c3b1`, and its Play services logged each as `DROPPED no route to target`. That node is this
Pixel under stock Play services (2026-11-21). `request_data`, `volume`, `audio_output`,
`mediametadata` and `playbackstate` of the same family went to that node too. So the watch's volume
control does not use `deviceVolume_` or the volume commands of this protocol, which OpenBridge sends
and handles. It uses the plugin's older media control, which the stock plugin implements in
`com.samsung.android.companionapps.mediacontrol` (`analysis/jadx-watch6plugin`):

- Paths `/w_media_control/<msgId>` and `/w_apps_media_controller/<msgId>`; the phone advertises the
  capabilities `w_media_control` and `w_apps_media_controller`.
- `msgId`: `request_data`, `remote_control`, `remote_action`, `custom_action`, `control_volume`,
  `app_response`, `mediametadata`, `playbackstate`, `queue`, `media_app`, `volume`, `block_list`,
  `audio_output`, `oneui_version`. `msgType`: `0` get, `1` set, `2` exchange, `3` response, `4` notify.
- `control_volume`: `data.command` `0` set, `1` down, `2` up, `3` mute, `4` unmute, with `value`.
  `volume`: `volume`, `maxVolume`, `warningVolume`, `btOutput`, `headsetConnected`, `muteAllSoundsOn`,
  `dndModeOn`.
- The watch's request as logged: `{"msgId":"request_data","msgType":"4","deviceId":"73be8fe4",
  "data":{"request":[],"timeOut":"60000","watchState":"off"}}`.

The three questions that stood here are answered in section 5: the watch's media controller keeps the
last node that advertised `w_apps_media_controller`, OpenBridge now advertises it and answers, and the
plugin's builders were read from its dex.

**Artwork.** The watch's media app merges `mediaAssets_` of every update into a byte store keyed by id
(`R3.e`), and reads the metadata's `artwork_` from it (`p081j2.E`: `getArtwork()`, then
`setArtworkData`). The same id is the last path segment of
`content://com.google.android.clockwork.media.assetprovider.assetcontentprovider/bytestring/<id>`, so
it may not contain a path separator. The field mask of the watch's `OA` subscription asks for the
artwork. A subscription with `options.stateLost` set asks for everything again. Seen on the watch at
16:54: the control screen shows the album cover behind the title, with no `Asset … not found` in its log.

## 5. The plugin's older media control (`w_apps_media_controller`)

Added 2026-11-29 (17:00 to 18:40, desktop). Sources: the stock plugin's
`com.samsung.android.companionapps.mediacontrol` in `classes4.dex` (`SMediaController`,
`SMediaMessageManager`, `SMediaMessageBuilder`, `SMediaMessageUtils`, `SMediaAudioHelper`,
`SMediaCommander`, `SMediaSessionUtils`; jadx printed only their metadata, so the dex was disassembled
with baksmali and read as smali through jadx) and the watch's media controller 1.0.25.10111
(`analysis/watch/apk/SecMediaController.apk`, SHA-256 `274578ae…`, decompiled under
`analysis/watch/jadx/SecMediaController`: `U0/f` is `RemoteMediaControlBackend`, `M0/d`
`RemoteDeviceModel`, `V0/b` and `V0/c` parse what the phone sends, `model/remote/datalayer/model` holds
the field names). Nothing here was on the stock capture of 2026-11-27, which held no volume change.

### 5.1 Why the watch's volume never reached OpenBridge

The watch's media controller uses two ways to the phone. Its control screen with the track takes the
session from the adaptive bridge above. Its volume, its list of the phone's audio outputs and the
"resume playback" of its source picker go through the plugin's older control, on
`/w_apps_media_controller/<msgId>`, to one node: `f954s` in `U0/f`. That node id is the stored
`CONNECTED_DEVICE_ID` of the controller's preferences, and it changes in two cases only.

- `n()` ("checkConnectedNodesAndStartSession") asks for the nodes with the capability
  `w_apps_media_controller`; when there is one, `s()` stores the first one's id and name
  (`o()` writes `CONNECTED_DEVICE_ID`).
- A reply whose `deviceId` differs from the stored id makes the controller store that one (`D()`).

OpenBridge did not advertise the capability, so the list stayed empty and the stored id stayed
`2a83c3b1`, this Pixel under stock Play services. The watch's log of 17:05:34 shows both, then every
request lost:

```
RemoteMediaControlBackend : CAPABILITY node list empty
RemoteMediaControlBackend : Connected node count : [Node{OpenBridge, id=23e5c93d, hops=1, isNearby=true}]
RemoteMediaControlBackend : sendMessage(2a83c3b1) :{"msgId":"request_data","msgType":"4","deviceId":"73be8fe4","data":{"request":["volume","audio_output","oneui_version"],"timeOut":"60000","watchState":"on"}}
MessageClientSender : Task failed: java.util.concurrent.ExecutionException: G.d: 4000: TARGET_NODE_NOT_CONNECTED [2a83c3b1]: /w_apps_media_controller/request_data
```

So `CompanionProfile.SAMSUNG_WATCH6_PLUGIN` advertises `w_apps_media_controller` since this change, and
`LegacyMediaControl` answers under the same prefix. The watch's manifest registers its listener for
`MESSAGE_RECEIVED` with `pathPrefix="/w_apps_media_controller"` only, so replies stay under it. The
plugin's second capability, `w_media_control`, is the control for watches before One UI 5 Watch
(`SMediaDeviceHelper.isWearOSVersionHigherOrEqualThanBOS` picks the prefix); this watch is past it.

### 5.2 The messages

Every message is JSON: `{msgId, msgType, result, reason, deviceId, data}`. `deviceId` is the sender's
node id (`73be8fe4` on this watch). `msgType`: `0` get, `1` set, `2` exchange, `3` response, `4` notify.
The plugin drops a message with an empty `msgId` or `deviceId`, and any of type `3`.

The plugin answers every get and set with `msgType` `3`, and pushes with `4`. A response goes out
whatever the watch asked for; a push only while the watch said it is on and listed that `msgId`.

| `msgId` | The watch sends | The plugin answers |
| --- | --- | --- |
| `request_data` | type `4`: `request` (list of ids), `timeOut` in ms, `watchState` `on`, `aod` or `off` | Nothing, except `volume` as a response when the watch woke (`off` to `aod`/`on`, or `aod` to `on`) |
| `volume` | type `0` | `volume` |
| `control_volume` | type `1`: `command` `0` set to `value`, `1` down, `2` up, `3` mute, `4` unmute | Nothing directly; the volume change it causes is pushed |
| `audio_output` | type `4` for the list, type `1` with `audioDeviceType` and `audioDeviceAddress` to pick one | the list, as a notify |
| `oneui_version` | type `0` | `oneui_version` |
| `playbackstate`, `mediametadata`, `queue`, `media_app` | type `0` with `appId` (empty: the active app) | the same id; nothing for an app that has no session |
| `remote_control` | type `1`: `appId`, `keyCode` (an `android.view.KeyEvent` code), `extra` | `app_response` after the app answers, or `0` after 6 s |
| `remote_action` | type `1`: `appId`, `action` (a `PlaybackState` action bit), `extra` | Nothing |
| `custom_action` | type `1`: `appId`, `index`, `action` | Nothing |
| `block_list` | type `0` with `version` | `block_list`, from the plugin's asset |

The data of each answer, as the plugin's builders write it (`SMedia*Data.toJSON`; values are strings
unless marked):

- `volume`: `appId`, `appTitle`, `appVersion` (left out without a session), `playbackType`
  (`PlaybackInfo.getPlaybackType()`), `volume`, `maxVolume`, `warningVolume`, `headsetConnected`,
  `btOutput`, `dndModeOn`, `muteAllSoundsOn`. The last four are `0` or `1`. On a phone without One UI
  the plugin reports `warningVolume` as two thirds of the maximum, and `btOutput` as `0`.
- `playbackstate`: `appId`, `appTitle`, `appVersion`, `queueItemId`, `state`, `position`, `actions`,
  `speed`, `reserveSlotPrev`, `reserveSlotNext`, `customActions` (`index`, `name`, `action`,
  `showOnWear`, `iconId`, `icon`). Without a session the plugin sends the values of an empty
  `PlaybackState`: state `0`, position `0`, actions `0`, speed `1.0`, queue item `-1`.
- `mediametadata`: `appId`, `appTitle`, `appVersion`, `mediaId`, `title`, `artist`, `album`, `duration`,
  `albumArt` (base64 JPEG, 320 pixels on the plugin).
- `queue`: `appId`, `appTitle`, `appVersion`, `queueTitle`, `queueCount`, `queue` of `queueItemId`,
  `mediaId`, `title`, `subtitle`, `description`, `mediaUri`.
- `media_app`: `appId`, `appTitle`, `appVersion`, `appIcon` (base64 PNG, 36 pixels on the plugin).
- `app_response`: `appId`, `response`, `1` when a Samsung media app answered the plugin's broadcast and
  `0` otherwise. The plugin has no path that sends `1` for another player: it sends `0` six seconds
  after the key. The watch goes on at once on `0` and otherwise waits five seconds (`U0/f.D`, case 4).
- `audio_output`: `audioOutputs`, one object per output with `id`, `type`, `address`, `isActive`,
  `productName`, `isAudioOutputConnected`, `bluetoothDeviceBatteryLevel` (here numbers and booleans).
  `type` is `AudioDeviceInfo.getType()`; the watch names 2, 3 and 22 "Phone" and shows `productName`
  for the rest. The plugin lists the connected outputs of types 2, 3, 8, 22 and 26, then its bonded
  Bluetooth devices as not connected.
- `oneui_version`: `oneUIVersion`, empty on a phone without One UI.

How the watch uses them (`M0/d`, `V0/b`, `V0/c`): its volume screen sends the absolute value it shows
(`command` `0`), mute as `3` when the volume is above 0 and unmute as `4` at 0. It reads `state` `3` as
playing, `6` as buffering and anything else as paused. It decodes the `icon` of each custom action
before it looks at it, so an action without an `icon` member is dropped.

Its volume dial has 15 positions (`VolumeControlViewModel`). While the maximum it was told is 15 or
less, a position is a step of the phone. Above that, a position is worth `max / 15` steps, and it sends
that product truncated (`A1.d`: `(int) (position * max / 15f)`). With the 25 steps of a Pixel that loses
a position on most steps: position 7 sends 11, the answer 11 is position 6 again, and the dial springs
back after each turn. So OpenBridge reports a phone with more than 15 steps with a maximum of 15
([VolumeScale]), which is every position the dial has. Samsung phones have 15 steps, where the stock
plugin reports them as they are.

[VolumeScale]: ../../core/bridges/src/main/kotlin/org/openbridge/bridges/VolumeScale.kt

### 5.3 The source picker and the crash of 13:24

`SelectSourceActivity` is the picker between "This watch" and the phone. Choosing the phone with no
session shown sends `remote_control` with `keyCode` `126` (play) and the package of the app the watch
last controlled on the phone (`Q0/C.o`), waits for `app_response` or five seconds, then opens the
phone's controls. With no node to send to, nothing happened.

The crash (watch `dumpsys dropbox`, `system_app_crash` of 2026-11-29 13:24:10):
`IllegalArgumentException: targetPackageName does not exist: app.symfonik.music.player`, from
`MediaRouter2.getInstance(context, packageName)` in `Q0.B.b` ("ensureSuitableOutputConnected"), under
`MediaControlTileService.onTileRequest` and `Q0.j.o`, the local backend's "resumePlayback". The tile's
play or pause button runs it when the watch has no session info (`d1.i.k`).

Two things on the watch had to come together, and neither comes from OpenBridge.

1. The tile's use case (`h1.e`) decides local or remote once per process, when it is built, from the
   session the watch shows then (`Q0.n.f802k`): local when the top session's `PlaybackInfo` says
   `PLAYBACK_TYPE_LOCAL`. At 13:23:48, when that process started for the media tile, it said local. The
   log of that moment is gone; the bridged session is remote whenever it is visible (the watch's media
   app calls `setPlaybackToRemote` before `setActive`, `p072i2/W0.p` and `I4/g`), so another session was
   on top. Which one is not known.
2. The local backend's last app is the stored `LAST_MEDIA_APP` of the controller's preferences. It held
   `app.symfonik.music.player`, a package the watch's package manager no longer has. Its boot history
   (`dumpsys package`) shows Symfonik installed until October 2026 at least.

With the control answered, the watch's remote backend gets the track and the state, the tile shows the
session, and play or pause goes to the session. The two stored values are untouched.

### 5.4 What OpenBridge does

- `CompanionProfile.SAMSUNG_WATCH6_PLUGIN` advertises `w_apps_media_controller` (payload `s`), between
  the watch extension's capability and `adaptive_media_bridging`, the S21's order.
- `LegacyMediaControl` (core/datalayer, `media/LegacyMediaControl.kt`, `LegacyMessages.kt`, `json/Json.kt`)
  is in the listener chain under the media bridge. It answers as in the table. `Json.kt` is a JSON reader
  and writer written by hand, so the module stays free of Android classes.
- It follows the plugin where the plugin reads Android and says so where it differs:
  - `app_response` goes out at once with `0`, after the key was given to the session.
  - After a `control_volume` the new volume follows as a notify, in place of the plugin's listener.
    A notify is sent only when its data changed since the last one, as the plugin's validators have it.
  - `block_list` is not answered, so the watch keeps its own list.
- `AndroidLegacyMediaHost` (core/bridges) is the phone's side over the active session that
  `ActiveMediaSession` follows: the volume of the media stream on the dial's scale ([VolumeScale]),
  the outputs the phone has connected (`AudioManager.getDevices`), the session's track, state and
  queue. `selectAudioOutput` does nothing: Android has no public call to route another app's player
  between outputs, and the plugin does nothing there on a phone without One UI either.
- `AudioChanges` (core/bridges) listens to the system's volume and stream-device broadcasts for the
  media stream, as the plugin does, and to Android's audio device callback. `CompanionEngine` pushes the
  volume or the outputs 250 ms after the last of a burst, when the watch is on and asked for it.
- `AndroidManifest.xml` gained `MODIFY_AUDIO_SETTINGS`. The volume calls of the media bridge need it.
- The switch "Media control" turns this off with the media bridge: nothing is answered and nothing runs.

Tests: `LegacyMediaControlTest` (18, the watch's requests of 17:05 against a loopback link),
`LegacyMessagesTest` (11, the builders' output), `JsonTest` (7), `AndroidLegacyMediaHostTest` (3),
`VolumeScaleTest` (3).

### 5.5 Hardware run of 2026-11-29, 18:13 to 18:27

Pixel 10a with `com.juananzzz.resonus` 0.8.8 paused, Galaxy Watch6 Classic on the user's wrist. The
build on the Pixel was `94d895f7…`: `main` at `6206724`, the health branch `bfc40e3` and this branch at
`e17146c`, merged in the local branch `t3/combined-volume-health` so that the health thread's build was
not taken off the phone. Evidence: `captures/2026-11-29_media-volume-audio-source/` on the desktop
(`watch-logcat-legacy1.log`, `watch-logcat-legacy4.log`, `watch-logcat-legacy5.log`,
`watch-media-controller-1814.png`, `watch-select-source-1826.png`, `pixel-172219-legacy.frames.csv`).

**The node.** With the media controller opened at 18:13:08: `CAPABILITY node list count : 1`, then
`connected deviceId is changed 2a83c3b1 -> 23e5c93d`, `reconnect with mobile: OpenBridge`, and its
requests from then on went to `23e5c93d`. The three it had sent to the old node just before were lost.
After the next install (18:22) a new process started with `23e5c93d` as its saved node.

**Answers.** `volume` as the response to the watch waking and to its `volume` get, `oneui_version`,
and `audio_output` as a notify: `ReceivedMessageAudioOutputData(id=3, productName='Pixel 10a', type=2,
isActive=true)`. The controller's "Media playback devices" picker then showed `Phone / Resonus` above
`Watch / Resume playback`; before, the phone had no app there.

**The dial.** At 18:24:28 the volume screen drew the phone's 10 of 25 as position 6. One step of the
crown: `progressbar -> setVolume to 5`, then on the wire
`{"msgId":"control_volume","msgType":"1","data":{"appId":"com.juananzzz.resonus","command":"0","value":"5"}}`;
the phone went to 8, OpenBridge sent `volume` `5` as a notify, and the dial stayed at 5. The user then
turned the crown up and down on the wrist: the frame dump of that session holds 29 `control_volume`,
positions 0 to 9, each answered by the notify with the same position, and none answered by a jump back.
It also holds four notifies with no command before them (position 2): the phone's volume changed on
the phone, and its volume dialog showed at 18:25:26 and 18:25:36 (by what key was not determined). So
the push from the phone works.

OpenBridge sent 73 `volume` in that session for 29 commands: the answer to each, then one or two pushes
that the phone's own volume broadcasts caused a moment later. Since then a notify goes out only when
its data differs from the last one sent, as the stock plugin's validators have it.

Not seen on the watch: a `remote_control` with its `app_response` (the picker sends it only when it
resumes the phone without a session shown, and it asked for nothing of the kind in this run), the mute
commands, and the `playbackstate`, `mediametadata` and `queue` gets (it sent none this time; they are
covered by the unit test against its message format). The watch's wireless debugging went off at 18:27,
so its log of the end of the run and its crash list after it were not read.

## 6. The queue on the watch's media controller

Added 2026-11-29 (evening), after the user reported that the watch shows no queue.

**Cause.** The controller's control screen reads the session the watch's media app publishes on the
watch, and its queue from that session (`O0/h`: `mediaController.getQueue()`, `resetController`,
`S0/d.b`). The media app builds that session from the update of section 2 (`R3/f`): the queue is field
14 `queue_` and the current item is field 12 `currentMediaItemIndex_`, and it passes a list only when
`E.o(session)` holds, that is the index lies inside the queue. Otherwise it passes the current track
alone. OpenBridge never wrote either field, so the watch had a single item and no list.

The controller's second path is the older control of section 5: it asks for `queue` when the phone's
plugin version passes `U0/a.a` (the stock `2.2.13.26071051`, which OpenBridge sends in its handshake,
does), and `LegacyMediaControl` already answered it.

**What OpenBridge sends.** `MediaSessionInfo` gained `currentMediaItemIndex` and `queue`
(`QueueItem`: `seekable`, `placeholder`, and the metadata's title, subtitle, description, artist,
duration, artwork key and media URI). `MediaMessages.encodeSession` writes them as fields 12 and 14
when the index is inside the queue, and neither otherwise.

- `MediaState` gained the session's queue. `AndroidMediaSessionSource` reads `MediaController.getQueue()`
  in every snapshot, and `queueWindow` (`AndroidMediaHost.kt`) picks the current item: the one whose
  queue id is `activeQueueItemId`. Without such an item nothing goes, and the watch shows the track alone.
- At most 100 items go, in a window centred on the current item. This limit is a choice: a Wear
  message takes 100 KB and the update carries the album art as well. The stock plugin sends the whole
  timeline with nothing cut, as far as its code shows.
- Items carry no artwork: the framework's `MediaDescription` of a queue item has an icon URI, which
  is not read yet.
- A pick on the watch arrives as command field 12 with an index into the displayed queue.
  `AndroidMediaHost` resolves the index within the queue window and passes the item's queue ID to
  Android's `skipToQueueItem`. It rejects indices outside that window.

Tests: `MediaMessagesTest.theQueueAndItsCurrentItemAreFields12And14`,
`AndroidMediaHostTest.theQueueGoesWithTheIndexOfItsCurrentItem`, and
`AndroidMediaHostTest.aQueueSelectionUsesTheIndexWithinTheWindowSentToTheWatch`.

Not yet seen on the watch: a run with these fields (the watch's debugging was off at 18:27), and what
the controller draws for a list of more items than its window.

## 7. Which session goes to the watch

Added 2026-11-29 (19:02), after the user reported that YouTube is not detected on the watch.

**Cause.** Several players can be active at once and stay so while paused: on the Pixel at 19:02,
`app.morphe.android.youtube` and `com.juananzzz.resonus` were both `active=true`, both paused.
`AndroidMediaSessionSource` followed the first of Android's list only, and chose again only when
Android announced a change of the list's members. That announcement does not come when one of two
already active sessions starts to play, so the watch stayed on the session picked earlier.

**Fix.** The source now follows every active session, with a callback on each, and reports again on
any change of their playback or metadata. `chooseSession` picks the session for the watch: one that
plays now, else the one that changed last, else the first of Android's list. The time of the last
change is the source's own, from `SystemClock.elapsedRealtime()` at each callback.

Test: `AndroidMediaHostTest.theSessionThatPlaysWinsOverTheOthers`.

### 7.1 All the active sessions go to the watch

Added 2026-11-29 (19:08). The user remembered switching between the active players on the watch with
the stock phone. The update takes a list of sessions and every command names its session, and the
watch's media app builds one watch session per package of the list (`R3/f`: "Creating new session
for package"). OpenBridge sent one.

Now `MediaSessionSource` reports every active session, the one `chooseSession` picks first, and
`AndroidMediaHost.sessions()` sends them all. The stock capture holds one session only, so the list is
read from the code of both ends and not from the wire.

- Only the first session carries its album art. Every image of an update goes in one message of 100 KB
  at most, and the art can be 32 KB per session.
- A command with no session id goes to the first session; one with an id goes to the session of that
  id (`phone:<package>`).
- The older control (section 5) still reads the first session only.

Test: `AndroidMediaHostTest.everyActiveSessionGoesToTheWatchAndACommandFindsItsOwn`.
