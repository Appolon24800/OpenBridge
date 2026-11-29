# Media bridge (Samsung's "adaptive media bridging")

Recorded 2026-11-29 between 05:20 and 05:40 on the Ubuntu VM, after the research thread for it stopped at 03:00 with only `tools/nano_schema.py` written. Sources: the stock phone plugin (`analysis/s3.2/plugin/jadx3`, Wear Companion SDK: `AbstractC1388oS`, `C0723d`, `VT`, `IT`, `ZU`, `DS`, `GT`), the watch's media app (`analysis/watch/jadx/WearMediaSessions`, which keeps the field names in package `A3`), and the stock capture of 2026-11-27 (`captures/2026-11-27_stock-transfer/hci.log`). Nothing in sections 1 to 3 ran against the watch; section 4 has the runs of 2026-11-29. `python3 tools/nano_schema.py <dir> --reach <Class> --cross <other dir>` recovers the schemas and matches the names.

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
- Artwork size: 400 pixels and 32 KB are a choice, not a captured value. The application icon, the monochrome icon, the queue, custom actions, playback speed, routes and the wear bundle are not sent.
- The S21 also advertises `w_media_control` and `w_apps_media_controller`; OpenBridge does not. The watch's volume control uses that second path (section 4).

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

Open:

1. How the watch's Media Controller (`com.samsung.android.mediacontroller`) picks the phone node. It
   is not decompiled, and its log says `RemoteMediaControlBackend: sendMessage: deviceId is empty`
   before `sendMessage(2a83c3b1)`. The stale capability records of that node were not among the items
   the watch replayed to OpenBridge on 2026-11-29.
2. Whether advertising the two capabilities makes the watch address OpenBridge. That is the first test,
   and it needs no new code on the watch.
3. The message builders of the stock plugin did not decompile (`SMediaMessageBuilderKt` and the other
   `Kt` files hold only their metadata). The field names above are the constants of `SMediaContracts`.

**Artwork.** The watch's media app merges `mediaAssets_` of every update into a byte store keyed by id
(`R3.e`), and reads the metadata's `artwork_` from it (`p081j2.E`: `getArtwork()`, then
`setArtworkData`). The same id is the last path segment of
`content://com.google.android.clockwork.media.assetprovider.assetcontentprovider/bytestring/<id>`, so
it may not contain a path separator. The field mask of the watch's `OA` subscription asks for the
artwork. A subscription with `options.stateLost` set asks for everything again. Seen on the watch at
16:54: the control screen shows the album cover behind the title, with no `Asset … not found` in its log.
