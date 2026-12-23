# Battery, watch faces, settings and the ring

2026-12-23. What OpenBridge 0.5.0 asks of the watch, and where each message comes from. Sources: the stock capture of 2026-11-27 (S21), OpenBridge's session of 2026-11-29 00:45, the watch's own `WearServices.apk` and the plugin 2.2.13, both decompiled. None of the requests below has run with the real watch. All of them ran on 2026-12-23 against the simulated one, on two emulators.

Every RPC goes out as `com.samsung.wearable.watch6plugin`. Code: `crates/datalayer/src/control.rs`, `watchinfo/`.

## 1. Battery

The item `/batterystate/data/batterystate` is a `BatteryState`: 1 level, 2 charging status (0 unknown, 1 charging, 2 discharging, 3 not charging, 4 full), 3 power source, 6 battery saver mode (0 none), 7 time, 8 ms until full, 9 ms until empty, -1 or 0 when unknown. The watch writes it when the charger is connected or removed (`BatteryStateModule.onPowerConnectionEvent`), and when the phone sends `/batterystate/rpc/batterystate_request` with an empty body, as the S21 did (packet 2668). OpenBridge asks after each connection, when its window opens, and once a minute while the window is open.

Samsung's `/c_devicecare/battery/change` comes with each change of the level: `battery_level`, `status` (Android's numbers, 2 charging, 5 full), `psm_status` (power saving), `rut_psm_off` (minutes left), `time_remaining` (ms until full). The newest of the two counts.

## 2. Watch faces

Items of the watch:

| Path | Content |
| --- | --- |
| `/favorites/data/favorite/<id>/` | 1 id, 2 component, 3 style, 4 complications, 5 key of its picture among the assets |
| `/favorites/data/favorites_order` | 1 the ids, packed |
| `/active/data/active_watch_face` | 1 component, 2 id of the favorite, 3 whether it is the fallback |
| `/watch_face/<package>/<class>` | a DataMap: the name, whether several favorites are allowed, the picture as asset `0` |

Numbers and texts are wrapped (`Int32Value`, `StringValue`). A picture comes only after a `FetchAsset` in the name of `com.samsung.android.wcs.extension`, as the S21 sends it. OpenBridge keeps the pictures in `files/faces`, by digest.

In both captures only two faces were under `/watch_face/`, while about 20 are installed as packages. So "Add a face" can be short. Samsung's own picker uses `/w_module_watchface/msg`, which is not decoded.

Requests, handled by `CompanionFavoritesClient` in WearServices:

| RPC | Body |
| --- | --- |
| `/favorites/rpc/change_active_watch_face` | 1 request number, 2 id |
| `/favorites/rpc/add_favorite` | 1 request number, 2 component |
| `/favorites/rpc/remove_favorite` | 1 request number, 2 id, 3 the id to show instead, needed for the active face. OpenBridge does not remove the active one |

The answer is `/favorites/rpc/favorites_operation_response`: 1 the number, 2 the status (0 success, 1 unknown error, 2 invalid, 3 this face can be a favorite only once). The numbers were read from the bytecode.

## 3. Settings

The phone writes the item of the watch, `wear://<watch>/w_module_sec_watch_setting/...`, with `from` = `phone` and a sequence id and source of its own. The one example is packet 2711 of the stock capture ("Sync Do not disturb"), and a test compares the bytes. Inferred: the other settings that the plugin marks as `DataOwner.WATCH` with a plain value work the same way. The app that applies them on the watch is not decompiled. Accessibility, wrist detection and Google's `/protogensettings/` stay read-only.

## 4. Find the watch

JSON on `/w_apps_find_my_watch`, from the plugin's `fmw` package; no capture has it. The phone sends `{"msg_id":"fmw-startalert-req"}` or `fmw-stopalert-req`. The watch answers `fmw-startalert-rsp` with `result` and `reason` (`during_call`), and sends `fmw-finishalert-req` when the user ends it, which the phone answers with `fmw-finishalert-rsp`. The ring lasts 180 seconds. The phone publishes the capability `w_apps_find_my_watch/find_my_watch_for_mobile`, as the S21 does.

## 5. The Galaxy Store

The watch has its own Galaxy Store, `com.sec.android.app.samsungapps`. The phone opens it with `/remote_intent/rpc`, which the watch's `RemoteIntentRpcCallback` (WearableApp) turns into an intent: `action`, `uri_data`, `package_name`, `categories`, `start_mode`, `activity_options`. The stock companion sends the start mode 4, for links: the watch then reads the scheme of `uri_data`, so a request without a link would crash it. OpenBridge sends the mode 0, a plain `startActivity` of the store's icon. The answer is `/remote_intent/result`.

A list of Samsung's faces inside OpenBridge is not possible: the plugin's catalog, `vas.samsungapps.com/product/getContentCategoryProductList.as`, answers "No Items" without a real phone and account (2026-12-23), and the web pages of the store have no faces any more. A face installed from the store on the watch appears under "Add a face", because WearServices publishes each new package.

## 6. For the first run with the watch

1. The charger on and off: the home page and the notification follow.
2. The pictures of the faces. A tap on another favorite changes the face.
3. Always on display, then the sound mode.
4. Find the watch, then stop it from each side.
5. The Galaxy Store opens, and a face installed there appears under "Add a face".
