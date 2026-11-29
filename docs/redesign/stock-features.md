# Stock app features: what runs over the data layer

Recorded 2026-11-29 at 05:50 on the Ubuntu VM, after the research thread for the inventory wrote nothing. It is an inventory from the wire, not from the stock app's screens: the feature inventory the plan asked for (every screen of Galaxy Wearable with its size) is still open. What this gives is firmer for the rebuild: for each feature the stock phone and the watch exchanged something, the path that carried it, how much of it, and whether the data layer alone carries it.

Sources: the stock capture of 2026-11-27 (`captures/2026-11-27_stock-transfer/hci.log`, Galaxy S21 as the phone), decoded with `tools/datalayer_trace.py`. `python3 tools/stock_inventory.py captures/2026-11-27_stock-transfer/hci.log --time-offset -1` lists every RPC path with its JSON `msgId` and every family of data-item paths; the output of that run is [stock-wire-inventory.txt](stock-wire-inventory.txt).

Limits of the evidence. The capture holds one phone-switching connection of about 70 seconds (18:43:01 to 18:44:10), so it shows what runs when a stock phone connects, plus what the user touched during that minute (the transfer, media). Features that need a button press are present as capability records only. Most payloads are not decoded.

## 1. What each side advertises

A stock phone with Galaxy Wearable's plugin publishes about 50 capability records for `com.samsung.wearable.watch6plugin`, about 20 for Google Play services, and a few for other packages. The watch's Samsung extension (`com.samsung.android.wcs.extension`) publishes about 90. A present capability has payload `s` or `d` (static or dynamic); a capability is removed by deleting its record ([media-bridge.md](../samsung/media-bridge.md)). OpenBridge publishes two of them today: `wcs_extension_for_wearable` and `adaptive_media_bridging`.

The names tell the feature list of the plugin: `c_alarm`, `c_calendar`, `c_callservice`, `c_gallery`, `c_reminder`, `c_runestone`, `c_timer`, `c_worldclock`, `camera_controller_for_watch`, `contacts_sync_phone`, `enter_wifi_password`, `w_apps_find_my_phone`, `w_apps_find_my_watch`, `w_apps_media_controller`, `w_apps_music_transfer`, `w_apps_netsettings`, `w_apps_safety_assistance`, `w_media_control`, `w_module_watchface`, `w_watchface_home_for_mobile`, `watch_face_editing_transfer`, `watch_self_diagnostics`, `water_message_phone`, `samsung_weather`, `message_backup_restore_phone`, `blocked_number_phone`, `3p_oauth_provider`, `bixby_plugin_support_cp_handover_capability`, and the media ones. The full list with both sides is in the inventory file under `/capabilities/`.

## 2. The features, by what the wire shows

"Data layer alone" means the stock exchange used plain data-layer messages (RPCs or data items) and no path that names an account, a store or a server. It does not mean the payload is decoded.

| Feature | Carrier in the capture | Amount | Data layer alone | Size for OpenBridge |
| --- | --- | --- | --- | --- |
| Watch settings, the whole set the stock app mirrors | data items `wear://<watch>/w_module_sec_watch_setting/<section>/<key>` (147 from the watch, 3 from the phone) and `.../w_module_sec_watch_setting_accessibility/<key>` (78) | 228 items | yes. Each is a typed setting in the "protogen" form (`from` watch or phone, `key`, `time`, `type`, one typed value), see section 3 | small per key; the value forms have to be read per section |
| Sound mode, volumes, ringtones, vibration | `.../sound_settings/sound_mode`, `.../volume/{media,ringtone,notifications,system,bixby,ai_assistant,accessibility}`, `.../notification_sound/*`, `.../ringtone/*`, `.../vibration_*`; and Google's `wear://<watch>/protogensettings/modes/{mode_ringer,use_mode_ringer,audio_volume_muted}` | about 35 items | yes | small |
| Display | `.../display/{always_on_display,auto_low_brightness,bold_font,brightness,font_size,screen_time_out/*,wake_on_*,touch_sensitivity,outdoor_mode}`; `protogensettings/display/{always_on_display,font_scale,screen_off_timeout_ms,tilt_to_wake,touch_to_wake}` | about 20 items | yes | small |
| Do-not-disturb sync | `.../phone/dnd/sync_do_not_disturb/enabled`, written by both sides | 2 items | yes | small: one boolean |
| Calls and texts | `wear://<node>/c_callservice/{info,notification_setting,phoneaccount,reject_msg_list}`; capabilities `c_callservice/capability`, `call_v2_capability`, `calling_answer_from_watch_and_phone`, `blocked_number_*` | 5 items | the reject messages and the notification setting: yes. Answering a call from the watch was not captured | small for the settings; unknown for the call control |
| Quick replies | RPC `/wcs_extension/internal/text_template`, JSON `text_template_sync` with `quickResponseMessage` and `emojiResponseMessage`; `protogensettings/notification_settings/{smart_replies_enabled,notification_cooldown_enabled}` | 12 RPC, 2 items | yes | small: JSON lists |
| Notification settings of the bridge | RPC `/wcs_extension/sysui/notification/settings` (`notification_settings`, `notification_settings_feature_exchange`, `notification_allowed_packages`, `phone_setting_top_priority_features`, `set_watch_bixby_enable_state`); data items `/wcs_extension/sysui/notification/switch/{app_settings,common_settings,alert_settings}`, `/bridge_mode/bridge_mode/<package>`, `/muted_apps`, `dynamic_ringer/*` ([notification-bridge.md](../samsung/notification-bridge.md) section 7) | 17 RPC, 9 items | yes | small to medium: the stock per-app switches are `app_settings` |
| Find my watch, find my phone | capabilities `w_apps_find_my_watch/find_my_watch_for_mobile` and `w_apps_find_my_phone/find_my_phone_for_mobile`, both sides | records only | probably; the message is unknown | unknown until one press is captured |
| Battery | RPC `/battery/refresh`, `/batterystate/rpc/batterystate_request` and `_response`, `/c_battery/{refreshBatteryInfo,syncBatteryInfo}`, `/indicator_battery` (JSON `get_battery_status_data` and the phone's level), `/w_stf` (JSON `stf_battery_rsp`, the watch's level), `/c_devicecare/battery/base_info`; data items `/batterystate/data/batterystate`, `/c_devicecare/battery/{base_info,change,low_power_additional,setting}` | 25 RPC, 8 items | yes | small. OpenBridge's capture of 01:45 has none of it, so what makes the watch send its level is not known |
| Tiles | data items `/tiles/data/configs/<node>`, `/tiles/data/providers`; RPC `/wcs_extension/sysui/widget` (`addable_tile_info`) | 4 | yes | small to read the list; the tile payloads are 2 to 11 KB |
| Watch face | RPC `/w_module_watchface/msg`, `/w_watchface_home/watchface/msg`, `/update_watch_face_data_items/`, `/wearservices/sync/available_watchface`; data items `/w_module_watchface/device_msg/<node>/{resultXml,imageResource}`, `/active/data/active_watch_face`, `/favorites/data/favorite/<n>`, `/fallback/data/fallback_watch_face/...`, `/watch_face/<package>/<service>`, `/complication_providers/data/provider_app/<package>` | 28 RPC, about 45 items | the current face and the list of faces: yes. The face store: no (Samsung account and cloud, `supports_cloudsync`, `wearservices/feature/spec`) | medium: XML and image resources, brotli (`brotli_compressed_user_style_schema`) |
| Apps | RPC `/wcs_extension/internal/packages` (`wappslist`, `app_changed`); data items `/installed_apps/data/installed_apps/<package>` (about 120), `/friendlyappnames/<package>` | 2 RPC, about 135 items | reading the watch's app list: yes. Installing: no (store) | small to read |
| Software update | RPC `/wfota` (`menu`) | 1 | the menu travels over the data layer; the update itself comes from Samsung's servers | unknown |
| Accounts, pairing, cloud | data items `/accounts/data/wear_installed_accounts`, `/phone_installed_apps/<account>`, `/pairing/public_key`, `/peers`, `/playconnect_handshake`, `wear://cloud/*`; capabilities `%2Faccount%2Fcapability%2Fwatch%2Faccount_apis`, `3p_oauth_provider`, `w_cmc_*` | about 12 | no (account) | shown as not available |
| eSIM | RPC `/watch_esim`, `/wcs_extension/internal/sim`, `/camera_controller_ooe`; data items `/esim/data/{active_carriers,primary_carrier_info}` | 5 | no (carrier) | shown as not available |
| Media control | [media-bridge.md](../samsung/media-bridge.md) | 3 RPC | yes | first version done |
| Weather | capabilities `samsung_weather`, `samsung_weather_capability` | records only | unknown | unknown |
| Contacts and calendar | capabilities `contacts_sync_phone`, `%2Fc_calendar%2Fcapability`, `calendar_event_handler`, `sync_photos_for_all_contacts_v2`; `/contacts3/node_migration_done`, `/protogensettings/sync/calendar_sync` | records only | needs the phone's contacts and calendar | large |
| Health | capability `samsung_health_wearable_interaction_protocol` (Samsung Health); Google's `RECEIVE_WEAR_DATA_CAPABILITY` ([google-fitness-sync.md](../health/google-fitness-sync.md)); `shealthmonitor/capability_{bp,ecg,ihrn,sleep}` | records only | see plan section 3a | large |
| Location | capabilities `LOCATION_CAPABILITY` (phone), `LOCATION_REQUESTOR_CAPABILITY` (watch); RPC `com/google/android/location/fused/wearable/LOCATION_REQUESTS_REFRESH`; `protogensettings/location/*` | 5 | needs the phone's location | medium |
| Alarm, timer, world clock, reminder, camera remote, gallery | capabilities `c_alarm/capability`, `c_timer`, `c_worldclock`, `c_reminder`, `camera_controller_for_watch`; `/c_alarm/*`, `/c_gallery/*`, `/c_worldclock/*`; RPC `/camera_controller_oobe` | about 10 | partly | medium |

## 3. How a watch setting travels

A setting is one data item per key under `wear://<watch>/w_module_sec_watch_setting/`. The payload is the "protogen" typed form that `PluginHandshake.kt` already writes for `/timezone/rpc`: repeated entries of a typed value, and here also `from` (watch or phone), `key`, `time` (ms) and `type`. Two from the capture, decoded with `tools/datalayer_trace.py --payload`:

```
/w_module_sec_watch_setting/sound_settings/sound_mode
  1: { stringMode: { 1: 2, 2: { 1: "mute" } } }      type 2, a string
  from: { 1: 2, 2: { 1: "watch" } }
  key:  { 1: 2, 2: { 1: "stringMode" } }
  time: { 1: 5, 2: { 1: <ms> } }                    type 5, an int64
  type: { 1: 6, 2: { 1: 0 } }

/w_module_sec_watch_setting/phone/dnd/sync_do_not_disturb/enabled
  1: { booleanIsChecked: { 1: 8, 2: { 1: 0 } } }      type 8, a bool
  from: { ... "watch" }                               the same item with from "phone" was written by the S21
  key:  { ... "booleanIsChecked" }
  time: { ... }
  type: { 1: 6, 2: { 1: 0 } }
```

So a phone changes a setting by writing the same data item with `from: phone`, as the S21 did for `disconnection_alert/sa_place_address` and `dnd/sync_do_not_disturb/enabled`, and `notification_setting`, `vibrate_on_action`, `combined_location`, `network_location_opt_in`, `calendar_sync`, `is_24_hour_format`. The type codes are those of the protogen settings (2 string, 5 int64, 6 int32, 8 bool; `PluginHandshake.setting`).

Quick replies are JSON on both sides: the phone sends `{"data":{"emojiResponseMessage":[...],"quickResponseMessage":["WDS_IME_MBODY_YES_M_TEMPLATE_ABB", ...]}}` and the watch answers with its own `quickResponseMessage`.

The reject messages for calls are a typed list: `c_callservice/reject_msg_list` holds `reject_msg_list` with entries such as "Please text me." and "Can you call back later?".

## 4. What this changes in the plan

- Stage 3 (watch settings) is smaller than it looked: sound mode, display and do-not-disturb are plain typed data items, and quick replies are one JSON RPC. None needs an account. The work is to read the value form of each key and to write it back with `from: phone`. Find my watch needs one capture with the button pressed. Battery needs the device, or a stock capture longer than a minute.
- Stage 4: the current watch face, the list of faces and the app list are readable over the data layer; the stores (faces, apps), accounts and eSIM are not. They open on the watch or are shown as not available, as the plan's default says.
- The inventory of the stock app's screens, with sizes per screen, is still to be done from the decompiled Galaxy Wearable (`analysis/jadx-watchmanager`).

The order for stage 3, smallest and best evidenced first: do-not-disturb sync (one boolean), sound mode, display, quick replies, the reject messages, find my watch, battery. Details are in `docs/redesign/plan.md`.
