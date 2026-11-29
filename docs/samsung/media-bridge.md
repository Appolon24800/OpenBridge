# Media bridge (Samsung's "adaptive media bridging")

Recorded 2026-11-29 between 05:20 and 05:40 on the Ubuntu VM, after the research thread for it stopped at 03:00 with only `tools/nano_schema.py` written. Sources: the stock phone plugin (`analysis/s3.2/plugin/jadx3`, Wear Companion SDK: `AbstractC1388oS`, `C0723d`, `VT`, `IT`, `ZU`, `DS`, `GT`), the watch's media app (`analysis/watch/jadx/WearMediaSessions`, which keeps the field names in package `A3`), and the stock capture of 2026-11-27 (`captures/2026-11-27_stock-transfer/hci.log`). Nothing here ran against the watch. `python3 tools/nano_schema.py <dir> --reach <Class> --cross <other dir>` recovers the schemas and matches the names.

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
- `core/bridges/AndroidMediaHost.kt` maps the active session: `sessionId_` is `phone:<package>`, the label and package of the app, the volume of the music stream with its range, `playWhenReady` and `isPlaying` from the state, the position, title, artist and duration, and `playerCommands_` from the actions the player supports (the volume is the phone's, so it is always offered). It applies the commands on the session's transport controls and the music stream.
- The home screen has the Media control line and switch (`media_enabled`, default on). The Media screen shows the session and has buttons that send the same commands from the phone.

Inferred, and marked so in the code:

- `playbackState_`: the stock plugin maps media3's Player states one to one, and it reads a media3 controller. From the framework's states, paused, playing and seeking are READY (play or pause is told by `playWhenReady_`), buffering and connecting are BUFFERING, stopped is ENDED, none and error are IDLE.
- The command table comes from the watch's side only. No command was captured.
- The stock phone sent `stateLost` at connect, before any subscription. OpenBridge does not; what makes the watch ask again after a reconnect is the new subscription it sends.

Not done:

- The subscription's `sessionFieldMask_` and `sessionCriteria_` are read for the names only. OpenBridge sends the same fields whatever the mask asks.
- Artwork and icons (`mediaAssets_`, `artwork_`, `applicationIcon_`), the queue, custom actions, playback speed, routes, the wear bundle.
- The S21 also advertises `w_media_control` and `w_apps_media_controller`; OpenBridge does not. Whether the watch needs one of them to show the phone as a media source on its own media screen is not known. The stock exchange says the subscription came with `adaptive_media_bridging` set to `d` only.
