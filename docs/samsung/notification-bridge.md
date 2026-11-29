# Notification bridge (Google's "bridger")

Recorded 2026-11-29 between 00:55 and 01:45 Europe/Paris. Sources are the decompiled apps: the stock
phone plugin in `analysis/s3.2/plugin/jadx3` and `jadx5` (Galaxy S21 capture of 2026-11-27), the watch's
own apps in `analysis/watch/jadx` (pulled from the watch on 2026-11-29), and the stock Bluetooth capture
`captures/2026-11-27_stock-transfer/hci.log`. Sections 1 to 10 were written before a run on the watch;
section 11 has the runs of 2026-11-29.

## 1. What carries a notification

A stock Samsung phone does not send notifications over Samsung's own channel. The plugin
`com.samsung.wearable.watch6plugin` bundles Google's Wear Companion SDK (`v6.1.9-eap02`,
`com.google.android.libraries.wear.companion.*`), and that SDK bridges them:

- `jadx3/.../wear_companion/notification/service/CompanionNotificationListenerService.java` is a
  `NotificationListenerService`. The stock phone grants notification access to the plugin.
- Its pipeline (`C1811vp`) parses each notification (`C0888fr`), builds a DataMap (`zzewl`, `C0333Pr`) and
  puts one data item per notification (`C0374Rq.a`, path from `K7.q`), urgent when it vibrates.

Samsung's `notificationbridge` module on `/wcs_extension/sysui/notification/bridge` carries settings,
suggested replies, history and the VoIP flag. It does not carry notification content.

On the watch, `com.google.wear.services` (WearServices.apk) receives them. The watch's feature registry
lists `bridger=[com.google.wear.services]` and `bridge_mode=[com.google.wear.services]`
(`captures/2026-11-28_companion-identity/run3/watch-wearable-service-now.txt`, line 566). The code is
unobfuscated under `jadx/WearServices/sources/com/google/wear/services/notification/`:

- `bridger/WatchNotificationBridger.java` listens for data items under `/bridger/`.
- `bridger/WatchBridgedItemsController.java` turns one item into a notification (line 183,
  `buildBridgedNotificationForDataItem`).
- `bridger/converter/DataMapToStreamItemConverter.java` builds the actions.
- `bridger/WatchBridgerHandler.java` handles a deletion and sends an action to the phone.

Google's code in the watch's Play services (`jadx/GmsCore-full`) has no Android notification bridge; its
only bridge is for iPhones.

## 2. The item

Path, built by the phone (`K7.q`) and taken apart by the watch (`RemoteStreamItemId.fromWireSafeUriPath`):

```
/bridger/stream_item:<creator node>:<package>:<id>:<tag>[:<key>]
```

| Part | Stock value |
| --- | --- |
| creator node | the phone's node id |
| package, id, tag, key | `StatusBarNotification.getPackageName`, `getId`, `getTag`, `getKey` |
| tag | `null_tag` when there is none |

Tag and key are encoded with Android's `Uri.encode`, then `~` becomes `%7E` and every `%` becomes `~`
(`K7.r`). A space is `~20`, a colon `~3A`. The watch splits on `:` with a limit of six, so the key keeps
its colons. Example from OpenBridge's node:

```
wear://23e5c93d/bridger/stream_item:23e5c93d:org.example:7:null_tag:0~7Corg.example~7C7~7Cnull~7C10123
```

The item goes out as a `SetDataItem` with the fields every stock data item has (S21 capture, packets
1803 to 1846): `packageName` and `signatureDigest` of the app that owns it, `uri`, `data`, `seqId`,
`deleted`, `source` (the node id), `lastModified` (ms).

## 3. The payload

`data` is Google's `DataBundle`, the bytes of a `DataMap`. Schema from the watch's generated class
(`jadx/WearServices/sources/com/google/android/gms/wearable/util/proto/DataBundle.java`), also in
`core/transport/src/main/proto/databundle.proto`:

```proto
message DataBundle { repeated Field field = 1; }
message Field {
    optional string name = 1;
    optional TypedValue typedValue = 2;
    message TypedValue {
        optional Type type = 1;
        optional Value value = 2;
        enum Type {
            BYTE_ARRAY = 1; STRING = 2; DOUBLE = 3; FLOAT = 4; LONG = 5; INT = 6; BYTE = 7;
            BOOLEAN = 8; DATA_BUNDLE = 9; ARRAY_LIST = 10; STRING_ARRAY = 11; LONG_ARRAY = 12;
            ASSET_INDEX = 13; NULL_VALUE = 14; FLOAT_ARRAY = 15;
        }
        message Value {
            optional bytes valueByteArray = 1;   optional string valueString = 2;
            optional double valueDouble = 3;     optional float valueFloat = 4;
            optional int64 valueLong = 5;        optional int32 valueInt = 6;
            optional uint32 valueByte = 7;       optional bool valueBoolean = 8;
            repeated Field valueDataBundle = 9;  repeated TypedValue valueArrayList = 10;
            repeated string valueStringArray = 11; repeated int64 valueLongArray = 12;
            optional int64 valueAssetIndex = 13; repeated float valueFloatArray = 14;
        }
    }
}
```

The stock capture confirms the encoding on real traffic. `tools/datalayer_trace.py --payload` decodes
it (`decode_data_bundle`). 306 of the 690 data items with a payload in the S21 capture are DataMaps.

```
0a110a07656e61626c65641206080812024000                  {enabled: false}        S21, dynamic_ringer/enabled
0a150a0b6272696467655f6d6f64651206080612023001          {bridge_mode: 1}        watch, bridge_mode item
0a200a166e...120230010a100a0174120b0805120728ab88d9e9a134 {notification_frequency: 1, t: 1795786425387}
```

### Keys of one notification

Written by the stock plugin (`zzewl`, lines 60 to 150), with what the watch does with each
(`WatchBridgedItemsController`, lines 226 to 563). "always" means the key is present even when empty.

| Key | Type | Stock source | Watch |
| --- | --- | --- | --- |
| `when` | long | `notification.when` when it shows the time, else post time | `when` |
| `post_time_millis` | long | post time, always | original post time |
| `show_when` | bool | true, always | shows the time |
| `app_name` | string | app label, always | source shown above the text |
| `group_key` | string | `getGroupKey()`, always | group, with the package name |
| `is_group_summary` | bool | `FLAG_GROUP_SUMMARY`, always | summary of a group |
| `group` | string | `getGroup()`, optional | group |
| `color` | int | `notification.color`, always | accent color |
| `has_content_intent` | bool | always | tapping opens on the phone |
| `content_intent_id` | string | optional | sent back as `intent_id` |
| `notification_flags` | int | `notification.flags`, always | `FLAG_ONLY_ALERT_ONCE` is applied |
| `only_alert_once` | bool | always | sets that flag |
| `user_id`, `is_work_profile` | int, bool | user of the notification | profile, work profile |
| `is_emergency` | bool | package in the plugin's list | bypasses the bridge mode filter |
| `is_small_icon_vector_drawable` | bool | small icon kind | icon rendering |
| `revision` | long | a number the plugin passes | not read by this watch version |
| `title_html`, `title_raw` | string | `EXTRA_TITLE`; `_raw` only for plain text | title |
| `sub_text_html`, `sub_text_raw` | string | `EXTRA_SUB_TEXT` | sub text |
| `defaults` | int | 2 when the phone would vibrate | bit 2: default vibration, bit 1: sound |
| `actions`, `wearable_actions` | list of maps | always (empty lists stay) | action buttons |
| `app_icon`, `icon`, `large_icon` | asset ref | bitmaps of the plugin | icons |
| `group_alert_behavior` | int | always | group alert behavior |
| `bridge_tag` | string | wearable extender | per-tag bridge mode |
| `category` | string | optional | category |
| `notification_style` | int | style code minus one (see below) | not read by this watch version |
| `text_html`, `text_raw` | string | `EXTRA_TEXT` | content text |
| `big_text_html`, `big_text_raw` | string | BigTextStyle, InboxStyle | big text |
| `big_title_html`, `big_title_raw` | string | big styles | big title |
| `summary_html`, `summary_raw` | string | `EXTRA_SUMMARY` | summary |
| `conversation_title*`, `display_name*`, `device_user_key`, `is_group_conversation` | string, bool | MessagingStyle | conversation header, the phone's user |
| `messages` | list of maps | `message_sender*`, `message_sender_key`, `message_text*`, `message_timestamp` | one message each |
| `progress_int`, `progress_max`, `is_progress_indeterminate` | int, bool | ProgressStyle | not read by this watch version |
| `supplemental_data` (asset), `supplemental_assets` | asset, map | Samsung's `ExtraNotificationData` | extra bytes by name (Samsung writes `voip`) |

Style codes minus one: BigPicture 2, Standard 1, BigText 3, Custom 5, Inbox 7, Messaging 9, Progress 10.

Text comes in two forms. A plain text is sent as it is in `_raw`, with `_html` breaking lines with
`<br>`. A styled text is sent as `Html.toHtml` in `_html` with no `_raw` (`AbstractC1724uH.s`). The watch
shows `_raw` when it is there and renders `_html` otherwise (`NotificationTextUtils.maybeExtractHtml`).

Keys this watch reads that the S21's plugin does not write: `priority`, `ticker_html`,
`uses_chronometer`, `chronometer_count_down`, `vibrate` (long array), `has_sound`, `inbox_lines` (string
array), `progress` (float), `progressIndeterminate`, `content_action_index`, `content_launches_activity`,
`start_scroll_bottom`, `sort_key`, `people`, `phone_flags`, `device_user_avatar`, `R_c` and `R_c,0`
(original and current revision, default -1). OpenBridge writes the ones it can derive.

### Keys of one action (`C0333Pr.a`, watch `populateActionOrContentIntent`)

| Key | Type | Meaning |
| --- | --- | --- |
| `title_html` | string | button label |
| `intent_id` | string | what the watch sends back |
| `allow_generated_replies` | bool | as on the phone |
| `remote_inputs` | list of maps | `return_key`, `allowFreeFormInput`, `choices_html` (string array), `label_html` |
| `action_inline`, `action_launches_activity` | bool | display hints |
| `remote_content_intent` | bool | this action is the content intent |
| `remote_intent` | map (`type`, `action`, `package`, `flags`, `extras`) | an intent the watch runs itself; the phone only sends it for an allowlist of Google packages |

Without `remote_intent`, every tap goes to the phone as an RPC (section 6).

## 4. Sync

The watch sends its `SyncStart` with the handshake. Its table lists, per host, the newest `seqId` it
holds, and it lists only hosts it has items from. S21 capture, packet 1800: `mig::73be8fe4:2a83c3b1`
69256, `73be8fe4` 171393. The phone answered (packet 1801) with `b289a3f5` 188, then sent 108 items of
its own and received 479 from the watch.

A new item arrives as a `SetDataItem` and is posted at once, unless a full sync is pending
(`WatchNotificationBridger.handleBridgedDataItemUpdated`). The watch runs a full sync when its
`BridgedNotificationModule` starts and after a failed one: it reads every `/bridger/` item its data layer
holds, drops those whose creator is the watch itself, and posts the rest
(`WatchBridgedItemsController.applyFullSync`). So items persist on the watch across connections, and a
phone that reconnects only needs to send what the watch lacks.

## 5. Removal

The phone deletes a notification's item with the same `SetDataItem` and `deleted` set. The watch then
cancels its notification (`WatchBridgedItemsController.onDataItemDeleted`).

When the user dismisses a notification on the watch, the watch removes the item in its data layer
(`removeDataItems` with the exact path, line 707), which reaches the phone as a `SetDataItem` with
`deleted`. The stock phone then cancels its notification. The watch also writes a dismissal record under
`/bridge_mode/dismissal/` (`DismissalManager`), which the stock phone's
`watchLocalNotificationDismissalSyncer` reads. OpenBridge relies on the item deletion only.

## 6. Actions

The watch runs the RPC through `com.google.android.clockwork.actions.RpcWithCallback`
(`RemoteActionRpc`). It sends a message on `/bridger/rpc` to the creator node, with the notification's
package name, and waits five seconds for an answer on `/bridger/result`.

```
/bridger/rpc  {rpc_command: "bridged_action", remote_stream_item_id: <item path>,
               action_index: int, is_wearable_action: bool, intent_id: string,
               remote_input_results: {<result key>: {string_result: text | char_sequence_html: html}},
               com.google.android.clockwork.actions.RpcWithCallback.invocation_id: string}

/bridger/result {com.google.android.clockwork.actions.RpcWithCallback.invocation_id: same id,
                 com.google.android.clockwork.actions.RpcWithCallback.result:
                     {…successful: bool, …message_id: 1}}
```

The content intent goes the same way with the `content_intent_id`. The stock phone sends the app's
`PendingIntent` (`C0500Xq.a`), with the remote input results added, and allows a background activity
start through `setPendingIntentBackgroundActivityStartMode`.

## 7. Bridge mode

The watch keeps a per-package switch in data items at `wear://<node>/bridge_mode/bridge_mode/<package>`
with `{bridge_mode: int}` (0 none, 1 static, 2 dynamic; three such items are in the S21 capture, all from
the watch). A package without an entry is bridged. With an entry, a notification is shown when the entry
is on and its tag is not excluded, or when the entry is off and its tag is excluded
(`WatchBridgedItemsController`, lines 595 to 623). Work profile and emergency notifications skip this
filter.

## 8. What OpenBridge sends

`core/datalayer/.../bridger/` (pure JVM):

- `BridgerPaths` builds and parses the item path.
- `DataBundleWriter` and `DataBundles` write and read the payload.
- `BridgerContent` is one notification as plain data; `BridgerPayloads.item` builds its DataBundle with
  the keys of section 3, and `BridgerPayloads.parseAction` and `actionResult` handle section 6.
- `BridgerPublisher` is a `TransportListener`. After the watch's `SyncStart` it sends every live item
  newer than the `seqId` the watch reports for OpenBridge's node, and every deletion the watch has not
  seen. Each record takes the next id of `SeqIdStore`. The record store
  (`openbridge_bridger`, key `bridger:<node>`) lists `L` or `D`, the id and the path per line, so a
  restart or a lost link does not lose a deletion. At most 200 deletions are kept.

`core/bridges/.../AndroidBridger.kt` maps a `StatusBarNotification` to `BridgerContent`, keeps the app's
`PendingIntent`s for actions, and is the `Host` of the publisher. It leaves out OpenBridge's own
notifications, ongoing and foreground service notifications, `FLAG_LOCAL_ONLY`, and media styles. A
channel below default importance is sent as silent.

Icons (since 2026-11-29, `NotificationIcons.kt`, section 11): the application's icon, the notification's
small icon and its large icon, each drawn on a bitmap of the stock sizes (56, 40 and 48 pixels on the
longest side, `zzetf`) and sent as PNG. The payload refers to them as `app_icon`, `icon` and `large_icon`
by index, `BridgerPayloads.assets` lists them in that order, and `BridgerPublisher` announces each as an
asset before the item and lists it in the item's `assets` with its digest (message-catalog §8.1). The
asset is announced for the plugin and for the watch's extension (`readers`), because Play services on
the watch lets an app open an asset only when that app's key is on it. An image goes once per
connection; a `fetch_asset` for it is answered with the asking app's key added. `appIconDominantColor`
is the most frequent color of the application icon, with 5 bits to a channel. The small icon is read
through the hidden `Notification.getSmallIcon`, with the resource id as the fallback. The big picture
of a big picture style goes the same way (`big_picture`, 320 pixels).

`WatchNotificationListener` feeds it and calls `cancelNotification(key)` for a dismissal from the watch.
The listener feeds the bridger whenever it is bound; the items only go out while a data-layer session is up.
`CompanionEngine` (app, since the rebuild of 2026-11-29) puts the publisher below `CompanionAdvertiser` in
the listener chain, so items follow the capability records. The home screen has the switch of the
Notifications line (`bridger_enabled`, default on). The loopback bridge of the former Dev TCP mode is gone
from the app and from `core/bridges`.

## 9. Not done

- `sender_avatar`, `device_user_avatar` and `message_image` are not sent.
- A big picture on the watch was not tried.
- The stock plugin sends its images as lossless WebP. OpenBridge sends PNG, which the watch reads.
- The on-watch test of the first build: the Pixel left USB and the watch's wireless debugging port
  closed at about 01:25. The dismissal and the icons ran later (section 11).
- The watch's dismissal records and the phone's bridge mode items.
- Actions of the wearable extender, Samsung's `supplemental_data`.

## 10. Build and tests

`./gradlew --offline --no-daemon :core:bridges:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:lintDebug`
passed at 01:34 on 2026-11-29, and `:core:datalayer:testDebugUnitTest` at 01:32. The root build runs 109
tests (app 9, bridges 6, datalayer 59, proxy 8, transport-bt 27). Lint reports 0 errors and 8 warnings.
`python3 -m unittest tools/test_datalayer_trace.py` runs 18 tests.

The new tests check the codec against the stock bodies of section 3
(`BridgerCodecTest`), and the publisher against a watch-role connection (`BridgerPublisherTest`):
nothing is sent before the watch's `SyncStart`, the watch's reported `seqId` decides what is sent again,
a deletion from the watch reaches the host, and an action RPC is answered on `/bridger/result`.

## 11. Hardware runs of 2026-11-29

**Dismissal, 13:19.** The user saw mirrored notifications and swiped them away on the watch; the
matching Android notification disappeared from the Pixel (sessions/2026-11-29_desktop-testing/notes.md).

**Icons, 16:36 to 16:55.** Build on the Pixel 10a, Galaxy Watch6 Classic on Wear OS 6.0 with Play services
26.45.31.

Without icons every bridged notification showed the same grey bubble, as the user reported. The first
build with icons pushed each image before the item. The watch's Play services stored it
(`handleSetAsset`, `Wrote asset file`, `Sending AckAsset message`), and when the item arrived it logged
`onAssetPermissionMissing: AppKey[com.samsung.android.wcs.extension, 9ca5170f…]` and sent `fetch_asset`
for the extension. OpenBridge answered with the same owner, so nothing changed: `getFdForAsset: unable to
provide asset`, the bridge opened no image (`Fail to open file from uri`), and the notification kept the
default icon. Nothing refreshes a posted notification when its asset arrives later.

With the extension's key on every asset (16:42): six images pushed and acknowledged, no `fetch_asset`,
and for a new notification the bridge opened the image (`Get Asset FD`, `Open image data asset took
5 ms`). On the screen of the watch the YouTube notification shows the YouTube icon in the circle and the
card takes the color of the icon.

Checked in the watch's log with `setprop log.tag.assets VERBOSE` (it resets at the next boot).

**Media, 16:50 to 16:55**, from the same session (media-bridge.md, section 4): opening the watch's media
controller made its media app subscribe, and the update arrived at once. The control screen showed the
phone's session with the album cover behind it. The next button sent `seekToNext` and the track changed
from "Waited All Night" to "Baddy on the Floor". The previous button sent `seekToPrevious`.
