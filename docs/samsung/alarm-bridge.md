# Alarm sync (the plugin's `c_alarm` module)

First recorded 2026-12-06 on the Ubuntu VM for the Kotlin app. Rewritten on 2026-12-23 for the Rust app. Sources: the stock phone plugin 2.2.13 (`downloads/com.samsung.wearable.watch6plugin.apk`, `classes4.dex`, package `com.samsung.android.companionapps.alarm`, decompiled again on 2026-12-23 with jadx 1.5.7), the stock capture of 2026-11-27 (`captures/2026-11-27_stock-transfer/hci.log`), the dump of the watch's wearable service (`captures/2026-11-28_companion-identity/run3/watch-wearable-service-now.txt`), the watch's `WearServices.apk` (pulled 2026-11-29, `analysis/watch/jadx/WearServices`) and the source of the phone's alarm app, Clock You (`github.com/you-apps/ClockYou`, GPL-3.0, tag `v13.0`). The Clock of the watch (`com.samsung.android.watch.alarm`, `/system/priv-app/AlarmWatch/AlarmWatch.apk`) is not pulled: what it does with what the phone sends is read from the plugin's code, and no alert was ever captured. Nothing of sections 5, 6 and 10 ran on the watch.

## 1. It is a stock feature

The stock plugin mirrors the alarms of the phone's Samsung Clock (`com.sec.android.app.clockpackage`) on the watch, and the watch's Clock shows an alert when one rings on the phone, which the user can dismiss or snooze from the watch. The evidence:

- The plugin advertises the capability `/c_alarm/capability` and the watch's extension `/w_alarm/capability` (capture, packets 1819, 1913 and 2020).
- The plugin's module reads Samsung Clock's alarm table through `content://com.samsung.sec.android.clockpackage/alarm`, writes one data item per alarm under `/c_alarm/item/<id>`, and follows its change with a content observer (`AlarmDataUtil`, `DataLayerUtil`).
- Samsung Clock tells the plugin when an alarm starts, is muted, is snoozed and stops (`AlarmActionReceiver`), and the plugin sends each to the watch.
- The watch sends back what the user does with the alert (`AlarmSyncService`): `/w_alarm/dismiss` and `/w_alarm/snooze`.

## 2. Who talks to whom

| Side | App | Role |
| --- | --- | --- |
| Phone | `com.samsung.wearable.watch6plugin`, module `c_alarm` | Reads Samsung Clock, publishes the alarms and the alerts |
| Phone | `com.sec.android.app.clockpackage` | The alarms themselves, reached by its provider and its broadcasts |
| Watch | `com.samsung.android.wcs.extension` | Publishes `/w_alarm/capability`; the companion the watch's service knows |
| Watch | `com.samsung.android.watch.alarm` (`AlarmWatch.apk`, "Alarm") | The Clock: gets every message of the companion under the `c_alarm` prefix |

The watch's wearable service reroutes the companion's messages by prefix to Samsung's apps ("OEM Home apps"). Its dump of 2026-11-28 has `c_alarm=[com.samsung.android.watch.alarm]` under "Prefix-to-Packages map for OEM Home apps" (line 658) and `Companion: AppKey[com.samsung.android.wcs.extension, 9ca5170f...]` (line 550). This is how OpenBridge's `media_update` reaches the watch's media app, which ran on the watch on 2026-11-29, and how `/c_alarm/started` should reach its Clock.

On the wire the watch's alarm items and messages carry the package of its extension, `com.samsung.android.wcs.extension`.

## 3. What the capture holds

```
1819 18:43:02.095 P->W set_data_item wear://b289a3f5/capabilities/com.samsung.wearable.watch6plugin/<digest>/%252Fc_alarm%252Fcapability  s
1913 18:43:02.555 W->P set_data_item wear://2a83c3b1/capabilities/com.samsung.android.wcs.extension/<digest>/%252Fc_alarm%252Fcapability  s
1965 18:43:02.827 W->P set_data_item wear://2a83c3b1/c_alarm/clockpackage_info  119 B
1965 18:43:02.827 W->P set_data_item wear://2a83c3b1/c_alarm/resp_china          255 B
1967 18:43:02.827 W->P set_data_item wear://2a83c3b1/c_alarm/resp_korea_japan     226 B
1982 18:43:02.925 W->P set_data_item wear://2a83c3b1/c_alarm/noti_map             51 B
2020 18:43:03.395 W->P set_data_item wear://73be8fe4/capabilities/com.samsung.android.wcs.extension/<digest>/%252Fw_alarm%252Fcapability  s
3584 18:43:11.192 P->W set_data_item wear://b289a3f5/c_alarm/noti_map             51 B
3992 18:43:14.342 W->P rpc #14 /w_alarm/resetweardb  26 B  "Clearing DB At Plugin Side"
7018 18:43:31.313 W->P rpc #38 /w_alarm/resetweardb  26 B
```

`<digest>` is `9ca5170f381919dfe0446fcdab18b19a143b3163`, Samsung's certificate, on both sides. Decode it again with `python3 tools/datalayer_trace.py --snoop captures/2026-11-27_stock-transfer/hci.log --time-offset -1 --path alarm --payload`.

- `noti_map`, both sides byte for byte: a DataMap with one string, `noti_data` = `{"noti_map":{"73be8fe4":true}}`. `73be8fe4` is the watch's node id. The plugin builds it from its per-watch switch for the Clock (`isAppEnabled(node, 0, "com.sec.android.app.clockpackage")`): true means the phone's alarms alert on that watch. The phone's item is signed `com.samsung.wearable.watch6plugin`.
- `clockpackage_info`, the watch's own: `install` false, `v` -1, `long_v` -1, `last_sync_t` 1793717675398, `water_p_cap` 2.
- `resp_china` and `resp_korea_japan`: holiday lists of the watch's calendar, both empty here (`{"work":"[]","holiday":"[]"}`), with the support flags false. Not read further: they are for alarms that skip holidays.
- `/w_alarm/resetweardb`, at each connection of the watch: the plugin answers by emptying its table of the alarms the watch created.

Two settings of the watch's Clock are in the capture too, as ordinary watch settings: `advanced/gestures/quick_action/alarm_alerts/setting` (`dismiss`) and `advanced/disconnection_alert/dont_get_alarm` (false).

The capture holds no `/c_alarm/item/*` and no alert. The S21 wrote only `noti_map` under `/c_alarm/`. By the plugin's code, that item goes out when the watch's capability appears and when the plugin starts, and the alarm items go out in the second of these runs. The plugin's `init` returns early while the setup of the watch is not finished and while Samsung Clock is not installed (`AlarmCompanion.Companion.init`, "OOBE Not finished return"), so the missing items say nothing about the alarms of the S21. No alarm rang in the capture. Sections 4 to 6 come from the plugin's code alone.

## 4. The records of the phone

All data items under the phone's node, `wear://<phone>/c_alarm/...`, signed by the plugin.

| Path | DataMap | Written |
| --- | --- | --- |
| `/c_alarm/clockpackage_info` | `install` (bool), `v` (int), `long_v` (long), `last_sync_t` (long), `water_p_cap` (long, 2) | `ClockPackageInfo`: whether Samsung Clock is installed and its version codes. At every plugin start (`AlarmCompanion$Companion$init$1`) and at a package change of Samsung Clock |
| `/c_alarm/noti_map` | `noti_data` (string): `{"noti_map":{"<watch node>":true or false}}` | At init, when the watch's capability changes, when the per-app switches change. All false when Samsung Clock is removed |
| `/c_alarm/item/<id>` | `alarmItem` (string): the alarm as JSON (section 5) | One per alarm of Samsung Clock, on any change of the table |
| `/c_alarm/groupItem/<id>` | `groupEntity` (string): `{"group_id","group_Name","group_Sort_Order"}` | Alarm groups, with a recent Samsung Clock |
| `/c_alarm/sort_order` | `sortOrder` (int), `extras` (string, optional) | The order of the list on the phone |

`initAlarmData` runs one second after the plugin starts with a clock package installed: `noti_map`, then every alarm deleted, then every alarm written. After that a content observer diffs the table against the data layer (`refreshAlarmDataHelper`).

The phone's `trusted_packages` names the plugin and the watch's extension only, as OpenBridge publishes it. Alarms need no trust rule of their own.

## 5. The alert

Messages of the phone to each connected watch whose `noti_map` entry is true, as text. The plugin sends them with `MessageClient.sendMessage` (`DataLayerUtil.sendMessageAlarmStartedAndInsertRecord$lambda$1`, `sendMessageToNode`), so the watch answers nothing.

| Path | Payload | When |
| --- | --- | --- |
| `/c_alarm/started` | `{"alarmItem": {...}, "wearingState": <bool>}` | Samsung Clock's `ALARM_STARTED_IN_ALERT`, with `alertAlarmID`. Sent once per `alertTime` |
| `/c_alarm/stopped` | `{"msgId":"alarm-alert-ind","id":-1}` | `ALARM_STOPPED_IN_ALERT` |
| `/c_alarm/muted` | `Muted` | `ALARM_MUTED_IN_ALERT` |
| `/c_alarm/snoozeChanged` | the minutes, as text (the intent's `dynamicSnoozeDuration`, 5 by default) | `ACTION_ALARM_SNOOZED_CHANGED_IN_ALERT`, when the user changes the snooze length on the phone's alert |

`wearingState` is whether the watch is worn. The plugin asks the phone's companion service, which knows it from the watch's extension; it sends true when it cannot know (`getWatchWearingState(node, true)`).

The `alarmItem`, the plugin's `AlarmItemModel`, every field a JSON number but the name:

| Key | Meaning in the plugin |
| --- | --- |
| `id` | the alarm's id in Samsung Clock |
| `alarmName` | its label |
| `alarmTime` | hour and minute as one number: 7:05 is 705 |
| `bedAlarmTime` | the bedtime of a bedtime alarm, else -1 |
| `active` | 1 when the alarm is on |
| `snz` | whether it snoozes (inferred from the plugin's field name, `mSnoozeActive`) |
| `alertTime` | the time of the next alert, in ms. -1 for a one-time alarm, as the plugin's own check allows |
| `snzDuration`, `snzRepeat`, `snzCount` | snooze length, times allowed, times done by the plugin's names. The watch reads them as codes: section 11 |
| `alarmSoundType` | the sound |
| `dailyBr` | bits: 131072 a bedtime alarm, 262144 a wake-up alarm |
| `rep` | the repeat. `rep & 15 == 1` is an alarm for one day |
| `order` | the place in the list |
| `currentTime` | the phone's clock, in ms |
| `group_id` | its alarm group, else 0 |

The plugin's reader takes every number as required (`getInt`, `getLong`), so a writer sends all of them. The plugin sends -1 for a bedtime time it has not and 0 for a sound type, briefing and group it has not.

## 6. What the watch sends

Messages of the watch's extension on `/w_alarm/...`, handled by the plugin's `AlarmSyncService`.

| Path | Payload | The plugin |
| --- | --- | --- |
| `/w_alarm/dismiss` | none | `ALARM_STOP` to Samsung Clock with `bDismiss` true: the ringing alarm stops on the phone |
| `/w_alarm/snooze` | none | the same with `bDismiss` false: it snoozes |
| `/w_alarm/update` | an `alarmItem` | `DIRECT_EDIT_ALARM`: the time and the switch of that alarm change on the phone |
| `/w_alarm/delete` | the id, as text | `DELETE_ALARM`. Then, when the phone has no such alarm, `/c_alarm/del_item` with the id to that watch |
| `/w_alarm/edit` | an `alarmItem` | opens the alarm's editor on the phone |
| `/w_alarm/set` | an alarm group id, as text | a new alarm in that group, editor open on the phone |
| `/w_alarm/addwear`, `/w_alarm/editwear` | an `AlarmItemWatch` | an alarm created or changed on the watch, kept in the plugin's own table for that watch |
| `/w_alarm/deletewear` | the id, as text | removes it from that table |
| `/w_alarm/resetweardb` | `Clearing DB At Plugin Side` | empties that table for the watch |
| `/w_alarm/for_clock` | a text of the watch's Clock | forwarded to Samsung Clock (`FORWARD_TO_CLOCK`, extra `message`) |
| `/w_alarm/noti_set` | none | opens the plugin's notification settings |
| `/w_alarm/req_china`, `/w_alarm/req_korea_japan`, `/w_alarm/install_calendar`, `/w_alarm/req_china_holiday_update` | none | the holiday calendars |

The other way, `/c_alarm/for_watch`, carries a text of Samsung Clock to the watch (`FORWARD_TO_WATCH`). The content of these two is Samsung Clock's own and is not read.

One data item comes from the watch: `/w_alarm/alarmwatch_info` under the watch's node, a DataMap with `info` (a string). The plugin hands it to Samsung Clock with the watch's name (`WatchInfoUtil`). It tells the phone which alarms live on the watch. Its content is not read.

`AlarmItemWatch` (an alarm of the watch as the plugin keeps it): `id`, `active`, `currentTime`, `alertTime`, `alarmTime`, `alarmName`, `repeatType`, `snzCount`, `alarmSoundUri`, `vibrationPattern`, `featureMask`, `alarmSoundTone`, `snzDuration`, `snzRepeat`.

Not built and not needed for an alert: all of this section but `dismiss`, `snooze` and `resetweardb`.

## 7. What the watch does with it

Not known. The plugin's design says what the watch receives, not what it makes of it. Two facts bound it: the alert message carries the whole alarm, and `/w_alarm/dismiss` names no alarm. So the plugin is written for a watch that shows one alert, described by the message. Whether the Clock needs the alarm as an item too, and whether it rings a phone alarm by itself from the items when the phone is away, can be read in `AlarmWatch.apk` once it is pulled.

Three facts from the watch's own files about a bridged notification:

- `WearServices` `InterruptionAlertingFilter.shouldMuteNotification` answers "not muted" for a bridged item whose category is `alarm` or `call`, whatever the interruption filter is. That is the only filter that spares the category: `GroupAlertBehaviorFilter`, the off-body filter and the audibility filter still apply.
- `GroupAlertBehaviorFilter` mutes an item of the group `silent` with alert behavior 1, which is what androidx writes for `NotificationCompat.Builder.setSilent`.
- `WatchBridgedItemsController` replaces the vibration pattern of a notification that vibrates by its defaults (`shouldVibrate`). Samsung's `WNotiFeedback.playFeedback` plays the pattern chosen in the watch's settings, once, and nothing in mute mode. So a bridged alarm card gives one short vibration, and it may not wake somebody.

A bridged notification is a path that ran on the watch on 2026-11-29 (mirrored notifications seen, a dismissal from the watch seen).

## 8. What the phone shows when an alarm rings

Clock You 13.0 (version code 26), read in its source at tag `v13.0` (`util/services/AlarmService.kt`, `util/NotificationHelper.kt`, `util/AlarmHelper.kt`, `res/values/strings.xml`). The Pixel had 12.1 on 2026-11-28, with the same notification.

- A ringing alarm is the notification of a foreground service: id 5, channel `alarm_silent` (importance max, no sound, because the app plays the sound itself), category `alarm`, priority max. It is not ongoing and it cancels itself when tapped.
- Its title is `<label> alarm at <time> is ringing` (`ringing_named_alarm`) or `Alarm at <time> is ringing` (`ringing_alarm`). The time is formatted by the user's setting and language.
- Its actions are Snooze (only when the alarm has snoozing on), then Dismiss (`snooze`, `dismiss`). Its delete intent is Dismiss, so removing the notification dismisses the alarm.
- It carries a full-screen intent when the alert screen is not in front. The service posts the notification again when that screen shows and hides, the second time with `setSilent`: that is the same ring.
- Snooze stops the ring and moves the alarm by the alarm's own snooze minutes (`alarm.snoozeMinutes`), so the notification is gone during the snooze.
- After 10 minutes (`ALARM_TIMEOUT_MINUTES`) the alarm gives up by itself.
- Clock You's timers also post with the category `alarm`, on `timer_finished_silent`, with three actions. An alarm before its time (`pre_alarm`) posts on another channel.
- Clock You keeps its alarms in a Room database and exports the standard intents `SET_ALARM`, `SET_TIMER`, `SHOW_ALARMS` and `SHOW_TIMERS` only. Its list cannot be read from another app, which is why OpenBridge tells the watch only what rings. The system tells any app the next alarm's time (`AlarmManager.getNextAlarmClock`), which is one alarm and no label.

The Clock of the Android images (`com.google.android.deskclock`) was recorded on an emulator on 2026-12-23: section 10, "DeskClock". It is not in the table of 0.4.5.

A defect of Clock You seen in the Pixel's log (`2026-11-21_H2-first-contact/logcat.log`, 07:05:00.505, and `2026-11-28 12:00:56`): its `AlarmReceiver.onReceive` died with `SharedPreferences in credential encrypted storage are not available until after user (id 0) is unlocked`. The receiver is direct-boot aware and ran before the first unlock. Not checked again in 13.0.

## 9. Open questions for the first run on the watch

1. Does the watch's Clock show an alert for a `started` whose alarm it has no item for, and does it close it on `stopped`? Check: Alarms on, connect, let an alarm ring on the phone with the frame log on, and read `files/sessions/*.frames.csv` for `/c_alarm/started` and the watch's `logcat -d` for the process of `com.samsung.android.watch.alarm`.
2. Does the Clock use `install`, `v` and `water_p_cap` of `clockpackage_info` to decide anything? The stock phone's own item was never captured.
3. Does the watch offer Snooze from `snz`? What does it do with `snzDuration` when the user snoozes there: does it re-alert by itself after that time? And what does it do when the user dismisses there: does it send `/w_alarm/update` to switch the alarm off?
4. Does the watch ring a phone alarm from the items when the phone is away? That decides whether the list sync is a convenience or the point.
5. Pull `AlarmWatch.apk` from the watch (`/system/priv-app/AlarmWatch/AlarmWatch.apk`) and read it, as the media controller was read. It answers 1 to 4 without a device run.
6. With the alarm also bridged as a notification (section 10): does the watch show two alerts, the Clock's and the card, and do both clear when one is dismissed? Could the watch remove the card by itself, which OpenBridge would read as a dismissal?

The list of the phone's alarms on the watch needs a source on the phone that Clock You does not offer. Three ways: a fork of Clock You that shares its table, alarms of OpenBridge's own, or leaving the list alone and keeping the alert only.

## 10. The implementation of 2026-12-23

Plan of 2026-12-23, reviewed the same day by a second model (Opus 5.6), then written for the Rust app. The review found five blockers (B1 to B5) and nine points to fix (S1 to S9); each is in the text below with its mark. This section is the record of what OpenBridge sends.

### Goal and base

When an alarm rings on the phone, the watch alerts. Dismissing or snoozing on the phone, on the watch's Clock or on the watch's notification stream ends or snoozes the same alarm everywhere. The base is `main` at 0.4.4 (`894084b`). The release is 0.4.5, version code 11.

### Decisions

1. One switch, "Alarms" on the home page (`alarms_enabled`, on by default). It turns the whole feature on and off.
2. Two ways to the watch, both under that switch, with the phone as the only source of truth:
   - The stock alert: `/c_alarm/started` when an alarm starts to ring and `/c_alarm/stopped` when none rings any more. `/w_alarm/dismiss` and `/w_alarm/snooze` from the watch act on the phone (section 6).
   - The alarm's notification as a bridged notification, forced to alert, with its Snooze and Dismiss actions. The watch's notification stream is a path that ran on this watch (section 7).
3. Two Developer switches (S9), both on by default: "Stock alarm alert" (`alarm_alert`) for the first way and "Alarm as a notification" (`alarm_notification`) for the second. The stock alert is the path nobody has seen, and turning it off must not cost the card.

Why both. The stock alert gives the watch's own alarm screen, which is what a Samsung phone gets. Its watch side is the one thing nobody has seen. The card is on paths that ran on the watch: a mirrored notification was seen on 2026-11-29, a dismissal from the watch was seen the same day, and an action from the watch ran between two emulators on 2026-12-22. Each clears the other, because every way of ending the alarm on the phone removes its notification: the card's item is deleted and `stopped` is sent in the same moment.

Not in this change: the list of the phone's alarms on the watch (section 9), timers, `muted`, `snoozeChanged`, and the two "as the watch would" buttons of the first plan (dropped on review: the fake watch of the tests covers that check).

### What counts as a ringing alarm (B5)

A table of known apps (`crates/datalayer/src/alarm/rule.rs`). An app is in it once its source was read or its posts were recorded on an emulator. Each line gives the package, the channel of a ringing alarm, and where its Snooze and Dismiss actions are.

| App | Package | Channel | Actions of a ringing alarm |
| --- | --- | --- | --- |
| Clock You 13.0 | `com.bnyro.clock` | `alarm_silent` | Snooze then Dismiss, or Dismiss alone when the alarm has no snooze |

- The notification must have the category `alarm`, and none of its actions takes text.
- The rule of the table overrides the flags that keep other notifications on the phone: ongoing, foreground service, local-only (S8).
- No other app counts, whatever its category. A notification of the category `alarm` of another app follows the normal rule of the bridge, so it behaves as before this change. A generic rule was rejected on review: from memory a ringing timer of the Google Clock has the category `alarm` with Stop and "+1 min", and "the last action is Dismiss" would have added a minute where the user asked to dismiss.
- The alarms ring in the order they started. The first is the one the watch is told of. When it ends and another still rings, the watch is told of that one.
- When the notification listener binds, and each time the shell lists the notifications again, the alarms that ring are read from the active notifications, in the order of their post time. The list is the truth: a ring that is not in it ended. An alarm of the list that is a ring already (same key, label and time) stays that ring, so the watch is not told of it again and its card is not sent again.

### A ring (B4, S5)

Each ring has a number, counted from 1 while the process runs. It keeps the key of its notification, the index of its snooze action when it has one, that of Dismiss, the label, the time, the time of its first post and the card to send.

- Clock You posts every alarm with the id 5, so every alarm has the same key. A post of a key that rings is the same ring when the label and the time are those of the ring: a repost, as when its alert screen shows or hides. A post with another label or time is a new ring and gets a new number.
- The alarm item and the card carry the time of the first post of the ring.
- What comes from the watch, and the check 1.5 s after a dismissal, applies to the first ring at that moment. So a late request never ends a later alarm.

### The label and the time (S6)

Clock You's title is `<label> alarm at <time> is ringing` or `Alarm at <time> is ringing`. The parser removes ` is ringing`, then reads what is before the last ` alarm at ` as the label. The time accepts `h:mm` and `hh:mm`, with `AM` or `PM` in any case. When the title has another language, the label is the whole title and the time is that of the first post in the phone's zone.

### What goes on the wire

All of it is signed like the stock plugin, `com.samsung.wearable.watch6plugin`.

1. The capability `/c_alarm/capability` joins the companion records when Alarms is on, as Samsung Health's does.
2. After the watch's `SyncStart`, once per connection (S3): `/c_alarm/clockpackage_info` (`install` true, `v` and `long_v` the version code of Clock You when it is installed, else -1 and `install` false, `last_sync_t` now, `water_p_cap` 2; the fields in the order of the DataMap, which is alphabetical) and `/c_alarm/noti_map`, the bytes of the S21's item with the watch's node from `peer_node_id`.
3. `/c_alarm/started` when an alarm starts to ring, and once more on each link that comes up while one still rings.
4. `/c_alarm/stopped` when no alarm rings any more and the watch was told `started`.
5. `alarmItem` of the first ring, with the fields the plugin's reader requires: `id` the notification's id, `alarmName` the label, `alarmTime` hour and minute, `active` 1, `snz` 1 when the ring has a snooze action, `alertTime` the first post of the ring and `currentTime` now, `rep` 1, and -1 or 0 where the plugin sends that. `wearingState` is true, the value the plugin sends when it cannot know.

The snooze fields and `dailyBr` were guesses until 0.5.2, and wrong: section 11 has the values and their source. `rep` 1 passes the plugin's one check `rep & 15 == 1`.

### What comes from the watch

- `/w_alarm/dismiss` (S1): run the Dismiss action of the first ring. An action is the app's own dismissal, which also stops its sound. A cancel of the notification would only hide it when the app has no delete intent. The engine waits 1.5 s (`Timer::AlarmDismiss`) and asks the worker again: the same ring is still the first, so its notification is still there, and it is cancelled now. Nothing is deferred (B4).
- `/w_alarm/snooze`: run the snooze action of the first ring. A ring without one cannot be snoozed from its notification, and the log says so.
- A swipe on the card (S2): the publisher hands the dismissal to the host with the key. The key of a ringing alarm takes the dismiss path above; any other key is a plain cancel, as before. For a notification of a foreground service the plain cancel would remove the card and leave the phone ringing.
- Every dismissal names its path in the log: the Clock of the watch, the card, the phone (the notification went), a switch. On the real watch it is the only way to tell which of the two ways did what.
- `/w_alarm/resetweardb` and every other message of `/w_alarm/`: one log line each, with the path and the text. They tell what the watch's Clock made of what it got.
- The actions run on the engine's notification worker, never on the connection's reader thread: the listener queues a job there.

### The bridged card (B3, S4)

- The ringing alarm's notification goes through the notification bridge although it is a notification of a foreground service. The Alarms switch alone decides. The Notifications switch and the per-app switches do not apply to it.
- On the card: no group, `group_alert_behavior` 0, `only_alert_once`, `flags` 0, `vibrate` true, no pattern and no sound. Clock You's second post is `setSilent`, which androidx writes as the group `silent` with alert behavior 1, the combination the watch mutes (`GroupAlertBehaviorFilter`, section 7); the first post is not silent, so the repost could have alerted a second time or not at all. A repost of the same ring does not go to the watch again, because the card of a ring is always built from its first post.
- The watch vibrates once for it, with the pattern of its own settings (section 7). The release notes say that the card alone may not wake somebody.
- `flags` 0, so the watch shows a card the user can swipe away, which dismisses the alarm as a swipe on the phone does.
- When the alarm ends, snoozes or is dismissed on the phone, its notification goes and the card's item is deleted, as for every bridged notification.
- The shell keeps the actions of a ringing alarm's notification whether or not the card is sent, because the snooze of the watch runs one of them.

### One thread, one order (B1, S3)

- The engine's notification worker is the only thread that changes the rings and sends `started` and `stopped`. It also handles the four reports of the shell (`listenerConnected`, `listenerGone`, `notificationPosted`, `notificationRemoved`), in order, so a report and a message cannot pass each other.
- The two records of the connection (point 2 above) are sent on the reader thread, by the alarm listener, which stands before the notification publisher in the `Router`. The publisher starts sending on its own thread once it has the same `SyncStart`, and both take their sequence ids from one counter: after the publisher, the ids of the records could go out after a higher one, and the watch keeps only the highest id of a node.
- `on_sync_start` of the alarm listener queues one job on the worker: "this link is up". The job reconciles the state of that moment: a ring and the alert on, so `started`; no ring and the watch was told, so `stopped`. A `SyncStart` repeated on the same connection queues nothing.
- The job carries the connection of that `SyncStart`. The session hands out its connection only after its own thread heard of the handshake, and the job can run first: an engine test lost the alert of a ring that was there before the link. `send` takes the session's connection, and that one while the session has none.
- `Bridge::switched` sends the capability and the records from the worker. It wraps them in `Publisher::in_order`, which holds the lock of the publisher while records go out, so no record takes an id between two cards flushed from another thread.
- RPC ids are handed out in queue order and the watch drops a lower id. With two threads sending, `stopped` could have gone out before a `started` queued earlier, and the watch would alert with nothing to end it.

### An alarm that ends while the link is down (B2), a listener that goes away (S7)

- "The watch was told `started`" is kept in the settings (`alarm_started`). It is written before `started` goes out and cleared after `stopped` went out. So a crash between the two leaves either a `stopped` too many on the next link, which is harmless, or a `started` again on the next link while the alarm still rings.
- The link comes back: the job above sends `stopped` when the flag is set and no ring is left. A ring that still goes on sends `started` again.
- OpenBridge is killed during a ring: the flag is still set at the next start. The worker decides nothing before the first `listenerConnected`, `listenerGone` or post of the process, because until then it does not know what rings. (A post comes from the bound listener, like its list.) Then the listener lists the notifications: the alarm still rings, so `started` on the new link; or it ended, so `stopped`.
- The listener is unbound during a ring (access revoked, the process of the listener killed): the rings are cleared and `stopped` is sent when the watch was told. Otherwise `started` would go out at every reconnect.

### The switches while connected (S8)

- Both changes of the switch are one job on the worker, in the order of the switches. Off comes first in a quick off and on, so the link ends with the records of "on" and not with a `noti_map` false after them.
- Alarms off: `stopped` when the watch was told, the cards are removed on the watch, then `noti_map` with `false` on the current connection, as the plugin does when the Clock is removed.
- Alarms on: the capability and the two records go out on the current connection, then the shell lists the notifications again. Otherwise they would wait for the next connection. The listing reaches the worker after the job, so the cards of the alarms come after the records.
- Notifications off: `publisher.clear()` keeps the entries of the rings. For every other notification it forgets, as before, what is on the watch.
- Stock alarm alert off: `stopped` when the watch was told. On: `started` when a ring goes on.
- Alarm as a notification off: the cards are removed on the watch, the rings stay. On: the card of each ring goes out.
- In `Source`, `listener_connected`, `posted` and `removed` all take the alarm path when the bridge is off. The rule of each notification is "the normal rule, or the rule of the table".

### Where the code goes

- `crates/datalayer`, a module `alarm` next to `notifications`: `messages.rs` (the paths, the JSON, the two DataMaps, the capability), `rule.rs` (the table, the title), `rings.rs` (what rings, the flag, the decisions) and `bridge.rs` (`Alarms`, which the worker drives, the `Listener` of the connection and the `Host` for what the watch asks). It has no Android class, like the rest of the crate.
- `crates/datalayer`, `notifications`: `wanted` takes the category, `Channel` gains `id`, `item` takes whether it is an alarm, `Source` holds the `Alarms` and asks it before it decides, `Publisher::clear` takes the paths to keep. `companion::Profile` gains `alarm()` and `CompanionAdvertiser` a way to advertise one capability on the current connection.
- `crates/app`: `Switch::Alarms` and the two Developer switches, `Event::AlarmsChanged`, `Event::AlarmDismiss`, `Timer::AlarmDismiss`, the alarm listener before the publisher in the `Router`, the `Host` over `Platform.cancelNotificationNow` and `runAction`, the view of the home line, and the log lines.
- `android`: `Native.wantsNotification` gains `category`, `NotificationReader` writes `channel.id`, `Notifications.cancelNow` never defers, `Apps.info` writes `versionCode`.
- `crates/app`: the flag lives in the settings group `openbridge_alarms`.
- `ui`: the row "Alarms" on the home page, with the line "Off", "Needs notification access", "Ringing: Work at 7:05" or "On". The row is a switch as a whole, since it has no page, and its line wraps: the label of an alarm can be long. `FeatureRow` has a branch per role, because the accessibility role of an element has to be a constant. On the Developer page: the two switches.

### Tests

1. Unit tests, without a device:
   - `alarm::messages`: `noti_map` is the capture's 51 bytes with the node changed, and with `false`. `clockpackage_info` has the five fields and types of the watch's item, in its order. `started` and `stopped` are the JSON of the plugin's `AlarmJsonDataModel`. The title parser takes the named alarm, the nameless one, 12-hour times, and falls back on another language.
   - `alarm::rule`: Clock You's alarm counts with the flags of a foreground service; its timer and an unknown app with the category `alarm` do not; an alarm without snooze has Dismiss alone.
   - `alarm::rings`: the order of the rings, a repost is the same ring, the same key with another label is a new one, the number of a ring is never reused, and what was asked for an older ring does nothing.
   - `alarm::bridge` against the recording fake of `crates/transport`: nothing before `SyncStart`; the two records once, also on a repeated `SyncStart`; `started` then `stopped`; a second alarm takes over with a `started` and no `stopped` between; `started` again after a reconnect; the switch off sends `stopped` and `noti_map` false; `dismiss` and `snooze` reach the host and nothing is answered on the wire; a ring that ends while the link is down sends `stopped` on the next link; a start on the flag waits for the listener; a listener that goes away sends `stopped`.
   - `notifications`: an alarm notification is wanted with the bridge off, its item has no group, alert behavior 0, only alert once, flags 0 and vibrates on a silent channel; a repost is not sent again; its actions are kept; `clear` keeps the alarm entry; the existing test that counts the first items by position is updated for the two records.
   - `alarm::bridge`: a list that comes again changes nothing on the wire; a ring is told on the connection of its `SyncStart` while the session does not know it yet; a post before the first list is a report of the listener.
   - `crates/app`: the engine tests send the four reports and read the wire and the `Platform` calls: the records at the handshake, then `started` with the label and the time and the card; the dismiss of the watch runs the Dismiss action and the end on the phone sends `stopped` with no cancel; a dismiss that changes nothing cancels at once; a swipe on the card; snooze and the next ring as a new `started`; an alarm without snooze; a repost says nothing; the Notifications switch off with Alarms on keeps the card; each switch changed during a ring; a ring before the link and its end during a dropped link; a restart on the same database with the flag set; the line "Needs notification access".
   - A unit test forces the order of B1: a `notificationPosted` job and a `SyncStart` that arrive together end with `started` before `stopped` on the wire.
2. Two emulators on the Ubuntu VM (`appolon-truenas-vm`), which ran both on 2026-12-23. The phone emulator (`ob_phone`) has OpenBridge 0.4.5, the release APK built on the VM (x86_64, R8), Clock You 13.0 (version code 26) and the Clock of the image. The watch emulator (`ob_watch`) runs the shim of `tools/emulator-shim/`: a small Java service, built without Gradle, that listens on the data-layer service and hands each socket to the fake watch of `crates/datalayer/examples/fakewatch.rs` over `adb reverse`. The fake watch plays the Clock of the watch: it logs every item and RPC it gets, and sends `dismiss`, `snooze`, an action or a swipe on request over a control socket. The pairing is in the README of the shim. The Internet switch stays off.
   Everything below ran on the release APK, because `wantsNotification` changed its signature and that is what a release build can break. Each alarm was made in Clock You with a name, which is the label on the wire:
   - "Walk" at 5:04, snooze on: the card ("Walk alarm at 5:04 AM is ringing", Snooze, Dismiss) and `started` with `alarmName` Walk, `alarmTime` 504 and `snz` 1. Snooze from the watch ran Snooze on the phone ("Alarm snoozed from the watch"), the card was deleted, `stopped` went out. The alarm rang again ten minutes later: a new `started` and a new card.
   - Dismiss from the watch: "Alarm dismissed from the Clock of the watch", the card deleted, `stopped`.
   - Locked and unlocked during a ring: one `started`, one card.
   - "Run", no snooze: `snz` 0 and a card with Dismiss alone. Snooze from the watch: one log line, nothing on the wire and nothing on the phone. Dismiss pressed on the phone's notification: the card deleted, `stopped`.
   - "Lace", the fake watch stopped during the ring: the alarm ended on the phone while no link was up. On the next link the records, then `stopped`, and no `started`.
   - "Kite", OpenBridge killed during the ring: Android restarted the service at once. On the new link the records, `started` and the card again.
   - "Pine": Alarms off during the ring, `stopped`, the card deleted, `noti_map` false. Alarms on: the capability, the records, `started` and the card again. A swipe on the card: "Alarm dismissed from the card", `stopped`.
   - "Sage": notification access revoked during the ring ("the notification listener is gone"), the card deleted, `stopped`. Dismiss from the watch: one log line, nothing on the phone. Access granted again: `started` with the `alertTime` of the first post, and the card again. Stock alarm alert off: `stopped`, the card stays. On: `started`, no second card. Alarm as a notification off: the card deleted, the ring stays. On: the card again, no `started`. Then left to ring: Clock You gave up after ten minutes, the card was deleted and `stopped` went out. Clock You posts "<label> alarm at <time> was missed" then, which went to the watch as any notification does.
   - "Yew": Notifications off with Alarms on, nothing on the wire and the card stays. Notifications on: the two other notifications of the phone were sent again, the card was not. Dismiss from the watch ended the alarm.
   - The Clock of the image: "DeskClock" below.
   - Seen on the phone: the row with "Needs notification access", "On", "Off" and "Ringing: Walk at 5:04", and the group "Alarms" with its two switches on the Developer page.

Not testable before the user is back (2026-12-27): what the watch's Clock does with `started` and `stopped`, the vibration, the muting and the look of the card. The release notes say so, and section 9 is the list for the first run on the watch.

### DeskClock

Recorded on the phone emulator on 2026-12-23, from `dumpsys notification --noredact`, while OpenBridge 0.4.5 was connected to the fake watch. The app is not in the table of 0.4.5.

- A ringing alarm: id 2147483645 (`Integer.MAX_VALUE` - 2), no tag, channel `Firing` ("Firing alarms & timers", importance high, no sound and no pattern, because the service plays its own sound), category `alarm`, color 0xff2f4578. Flags: ongoing, only alert once, no clear, foreground service, high priority, local only. Title "Alarm" (the label when the alarm has one), text "Wed 6:23 AM • Swipe to stop". Two actions, "Snooze" and "Stop", both broadcasts of the app. The delete intent is the broadcast of "Stop", so a swipe stops the alarm. A full-screen intent and a content intent, both to the alarm screen.
- A ringing timer: id 2147483640, the same channel, flags and category, a custom view (title and text null, private on a locked phone). Two actions: "Stop", which is also the delete intent, then "Add 1 min".
- OpenBridge sent neither to the watch. The app is not in the table, and its flags keep a notification on the phone under the normal rule. The two notifications it posts while an alarm is set went to the watch as any notification, and were deleted when the alarm fired: "Upcoming alarm" (id 1, "Wed 6:23 AM") and one without title or text (id 2147483646).
- For a line in the table, one day: the alarm would be told by its id, since the channel is that of the timers too. Its label is the title and its time is in the text, in the format of the device. The timer has to stay out, or a rule has to read the names of the actions: its last action adds a minute.

### Release

`cargo test --workspace`, `cargo clippy --workspace --all-targets -- -D warnings`, `python3 -m unittest tools/test_datalayer_trace.py`. Then the version 0.4.5 and the code 11, `docs/releases/0.4.5.md`, the first paragraph of `HANDOFF.md`, `docs/rust/contracts.md`, and this page. Push `main` to `origin` and `github`, watch the run, and check the APK's hash and certificate.

## 11. How the watch reads the snooze fields (2026-12-29)

The user reported that the alarms do not work, without saying what fails. The phone's side was read again and agrees with Clock You: package, category, the channel `alarm_silent` and the order of the actions are the same in 12.1, in 13.0 and in its `main` of 2026-12-28. The message has the form of the stock plugin. Its snooze fields did not have values the watch's Clock knows.

Source: LibreWrist (`github.com/LibreStatic/LibreWrist`, read at `435ea37`), a public project that patches `AlarmWatch.apk` 1.3.05.5 and hands the same `started` JSON to the same alert service (`CAlarmService`). Its authors report it verified on an SM-R920. The values are in `AlarmFork.java`, and commit `932ba91e` corrected the missing snooze there. This is their reading: `AlarmWatch.apk` itself was not read here, and the version on the user's watch is not known.

| Field | 0.4.5 to 0.5.2 | Now | What the Clock does with it |
| --- | --- | --- | --- |
| `snzCount` | 0 | 1, or 0 for an alarm without snooze | The snoozes left. 0 hides the Snooze button. With more than 1 the alert ends at second 58 of its minute, with 1 it goes on for about 5 minutes |
| `snzDuration` | 5 | 1010 | From 1000 on, 1000 and the minutes. 5 is not 5 minutes |
| `snzRepeat` | 0 | 4 | An index plus 2 into 3, 5, forever. 0 is not in the list |
| `dailyBr` | 0 | 1 | Not known. 1 is what LibreWrist sends |

What follows for the user's report:

- The missing Snooze button is explained by `snzCount` 0.
- Whether the Clock showed no alert at all because of `snzDuration` 5 or `snzRepeat` 0 is not known. LibreWrist's alert rang with a duration of 0, a repeat of 3 and a count of 0.
- The watch stops its alert after about 5 minutes by itself and reports nothing. Clock You rings for 10 minutes by default.

Run on two emulators on 2026-12-29 with the debug APK of CI (`729412d`) and Clock You 13.0: the alarm "Work" rang, `started` went out with the values above, a snooze from the watch moved the alarm by 10 minutes and gave `stopped`, the second ring gave a new `started`, and a dismissal from the watch ended it. The fake watch does not judge the values. In the second ring `alarmTime` is still 1400 while `alertTime` is 14:10. LibreWrist always sends the two equal, so look at the alert after a snooze on the real watch.

If it still fails, "Send the log" tells the two halves apart. With `Alarm alert sent to the watch`, the phone did its part, and the Clock of the watch is the place to look. Without it, the alarm was not recognised or there was no link.

## Sources

- The plugin, `classes4.dex`, decompiled on 2026-12-23: `sync/DataLayerUtil` (the paths, the records, the diff), `sync/AlarmSyncService` (the watch's messages), `receiver/AlarmActionReceiver` (the Clock's broadcasts), `model/AlarmItemModel`, `model/AlarmItemWatch`, `model/AlarmJsonDataModel` (`AlarmAlertNotification`, `AlarmAlertStopNotification`, `NotificationSettings`), `model/ClockPackageInfo`, `util/AlarmDataUtil` (the provider, the observer), `util/AlarmConstants` (the broadcasts), `AlarmCompanion` and `receiver/PackageAddRemReceiver` (the life cycle).
- The capture of 2026-11-27, decoded with `tools/datalayer_trace.py --path alarm --payload`.
- The watch's wearable service, `dumpsys` of 2026-11-29: `MessageReroutingManager` and the capability lists.
- The watch's logcat of 2026-11-29 00:02 (`captures/2026-11-28_companion-identity/watch-logcat-run3.log`): `AlarmWatch.apk` at `/system/priv-app/AlarmWatch`, and the receiver `com.samsung.android.watch.alarm.receiver.AlarmReceiver`.
- The watch's WearServices: `notification/alerting/filter/InterruptionAlertingFilter.java`, `notification/alerting/filter/GroupAlertBehaviorFilter.java`, `notification/bridger/WatchBridgedItemsController.java` (`notification_flags`, `shouldVibrate`, `has_sound`), and `SecClockworkSysUi` `wnotification/feedback/WNotiFeedback.java`.
- Clock You at `v13.0`: `AndroidManifest.xml`, `app/build.gradle.kts`, `util/services/AlarmService.kt`, `util/services/TimerService.kt`, `util/AlarmHelper.kt`, `util/Preferences.kt`, `util/NotificationHelper.kt`, `res/values/strings.xml`.
