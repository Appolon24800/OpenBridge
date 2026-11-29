# Health and sport metrics recorded by the Galaxy Watch6 Classic

Written 2026-11-29 from the decompiled apps of the watch (SM-R960, Wear OS 6). No message of any
sync protocol was captured. Every statement comes from code, except the lines marked "inferred" and the
lines that quote the watch's logcat, its WearableService dump and the dump of its Play services. The
two doors were settled the same day from those dumps and from the sync code: section 7.3 and
[samsung-health-sync.md](samsung-health-sync.md).

Paths are relative to the sources root named by the prefix:

| Prefix | Root |
| --- | --- |
| `SH/` | `analysis/watch/jadx/SamsungHealthWear/sources` (Samsung Health 7.1.4.001, `com.samsung.android.wear.shealth`) |
| `HP/` | `analysis/watch/jadx/HealthPlatform/sources` (Samsung Health Platform, `com.samsung.android.service.health`) |
| `HS/` | `analysis/watch/jadx/HealthServices/sources` (Google Health Services, `com.google.android.wearable.healthservices`) |
| `GMS/` | `analysis/watch/jadx/GmsCore-full/sources` (Play services 26.45.31) |
| `L:` | `captures/2026-11-29_health-sync/watch-logcat-1639.txt`, line number (watch logcat, 2026-11-29 14:30 to 16:39) |
| `D:` | `captures/2026-11-29_health-sync/watch-wearable-service-1640.txt`, line number (WearableService dump, 2026-11-29 16:40) |
| `M:` | `analysis/watch/jadx/SamsungHealthWear-manifest.txt`, line number (aapt2 manifest of Samsung Health) |
| `G:` | `captures/2026-11-29_health-sync/watch-gms-services-1640.txt`, line number (dump of the watch's Play services, 2026-11-29 16:40) |

"Doors" are the ways a metric can reach the phone. Door 1 is Google's fitness sync
([google-fitness-sync.md](google-fitness-sync.md)). Door 2 is Samsung Health's own sync over the capability
`samsung_health_wearable_interaction_protocol` ([samsung-health-sync.md](samsung-health-sync.md)). A row
is door 2 when its data type is in the registry of that sync with the flag that sends it. OpenBridge
implements the phone side of door 2 since 2026-11-29; it has not run on the watch yet.

## 1. Summary

1. All measurements of Samsung Health live in one SQLite database inside the watch's Samsung Health app.
   The app exposes it through its own provider (`com.samsung.android.wear.shealth.healthdataprovider`,
   `M:237-242`). The Samsung Health Platform (`com.samsung.android.service.health`) is not the store. It is
   the sensor service that feeds it (section 2.2).
2. The database has one table per data type. The tables fall in two families. Tables named
   `com.samsung.wear.*` hold raw samples and working data and stay on the watch (section 3.10). Tables named
   `com.samsung.shealth.*` and `com.samsung.health.*` hold hourly or daily bins, sessions, goals and
   settings. The version manifest of the sync module lists 105 of the second family
   (`SH/defpackage/ry6.java:217-321`) and none of the first.
3. Sensors reach Samsung Health through two front-ends. Samsung's Health Platform delivers heart rate,
   stress, steps, sleep, SpO2, respiration, HRV, skin temperature, stairs and more as Samsung sensors.
   Google's Health Services (WHS) delivers floors, background heart rate, the user activity state used for
   sleep detection, and the live metrics of workouts (section 2.2).
4. Samsung Health, Health Platform and Health Services contain no reference to Google's fitness API
   (`com.google.android.gms.fitness`: 0 file in each source tree). No code on disk writes a Samsung
   measurement into the Google fitness store. The dump of the watch's Play services confirms it (section
   7.3): that store holds step count only, recorded by Play services itself, under the account `none`,
   which its sync ignores. Door 1 carries nothing from this watch.
5. The sync module keeps a marking table with one entry per data type whose model returns true for
   `g()` (`SH/defpackage/fd2.java:123-131`, `SH/defpackage/gd2.java:62-64`). All `com.samsung.wear.*`
   tables return false (`SH/defpackage/op8.java:11-15`), and so do 22 other tables (section 3.10).
   The sync reads that table and nothing else (the run at `SH/defpackage/nf4.java:267-281`), so its data
   types are the ones door 2 sends to the phone: 91 of the 142 registered.
6. ECG, blood pressure with cuff calibration and irregular heart rhythm notifications belong to the
   Samsung Health Monitor app (`com.samsung.android.shealthmonitor`). Its APK is on disk but was not
   decompiled, so its store was not read (section 6).

## 2. Where the data lives

### 2.1 The Samsung Health database

| Fact | Evidence |
| --- | --- |
| One table per data type. Common columns: `_id`, `_sync_status` (on some tables), `_last_modified_time`, `datauuid`, `create_time`, `update_time`, `pkg_name`, `deviceuuid`, optional `custom` BLOB, `start_time`, `time_offset`, `end_time`. | `SH/defpackage/z01.java:136-163` |
| The registry that maps each data type to its columns, value ranges and table shape. | `SH/defpackage/id2.java:43-849`, completed by `SH/defpackage/yr0.java:47-82`, `SH/defpackage/lh1.java:512-726`, `SH/defpackage/nr1.java:1076-1132`, `SH/defpackage/cf2.java:118-140`, `SH/defpackage/ub0.java:159-378` |
| Table DDL per shape: `bb` (30 shapes), `lt3` (30), `lbb` (24), `v5` (24), `m6`, `dz0`, `wbf`, `np8`, `mp8`. | `SH/defpackage/bb.java:21-403`, `SH/defpackage/lt3.java:23-139`, `SH/defpackage/lbb.java:17-110`, `SH/defpackage/v5.java:53-158`, `SH/defpackage/m6.java:10`, `SH/defpackage/dz0.java:13-24`, `SH/defpackage/wbf.java:21-123`, `SH/defpackage/np8.java:19-98`, `SH/defpackage/mp8.java:15-41` |
| Every delete of a row is copied into a `delete.info` table. | `SH/defpackage/z01.java:171-183`, `SH/defpackage/rsb.java:58` |
| Writes go through `yy6` (log tag `SHW - Data.HealthDataResolver`, methods `insertSync`, `insertOrUpdateSync`, `deleteSync`). | `SH/defpackage/yy6.java`, `L:31941`, `L:57279` |

### 2.2 Sensor front-ends

Samsung Health builds its sensors in one factory. Each sensor module logs whether it uses the Samsung
sensor manager ("SEM" or "SSM"), WHS, or an emulator (`SH/defpackage/lz1.java`).

| Sensor used by Samsung Health | Source chosen by the module | Evidence |
| --- | --- | --- |
| Pedometer (steps) | SEM step sensor | `SH/defpackage/lz1.java:256-265`, event `SemPedometerSensorEvent` in `SH/defpackage/cba.java:159` |
| Continuous heart rate | real sensor (Samsung `SemHrSensorEvent`) | `SH/defpackage/lz1.java:605-612`, `SH/defpackage/re7.java:61` |
| Background heart rate | WHS background sensor or SSM sensor | `SH/defpackage/lz1.java:587-589` |
| Daily heart rate, heart rate alerts | Samsung `SemDailyHrSensorEvent` (sensor type 25) | `SH/defpackage/ve7.java:58`, `SH/defpackage/ue7.java:51`, `HP/com/samsung/android/hardware/sensormanager/SemSensor.java:22` |
| On-demand heart rate | SEM HR sensor | `SH/defpackage/lz1.java:567-574` |
| Sleep detection | WHS sleep sensor when the flag `use_whs_sleep_sensor` is on, else a Samsung sensor wrapped for WHS | `SH/defpackage/lz1.java:644-657` |
| Sleep analysis (stages) | Samsung sleep analyzer | `SH/defpackage/lz1.java:661-666` |
| Stress, on demand and continuous | real sensor (Samsung `SemStressSensorEvent`) | `SH/defpackage/lz1.java:774-791`, `SH/defpackage/jkd.java:75` |
| Stairs and floors | WHS sensor or SSM sensor | `SH/defpackage/lz1.java:2431-2443` |
| SpO2 continuous | Samsung sensor | `SH/defpackage/lz1.java:2069` |
| HRV | Samsung sensor type 57 when the platform lists it, else a dummy sensor | `SH/defpackage/lz1.java:2092-2099`, `HP/com/samsung/android/hardware/sensormanager/SemSensor.java:36` |
| Skin temperature | Samsung sensor | `SH/defpackage/lz1.java:2113-2121` |
| Respiration rate | Samsung sensor | `SH/defpackage/lz1.java:2488-2498` |
| Mean arterial pressure (MAP) | Samsung sensor | `SH/defpackage/lz1.java:2356` |
| Movement | Samsung sensor | `SH/defpackage/lz1.java:2697-2707` |
| Workout metrics | WHS exercise client, or SSM for some sensors | `SH/defpackage/lz1.java:983-1111` |
| Hearing (sound level) | "Not supported" or emulator | `SH/defpackage/lz1.java:1953-1982` |
| AGE index | "Not supported" | `SH/defpackage/lz1.java:2828` |

The Samsung Health Platform lists the trackers it serves to its clients: `HEART_RATE`, `ECG`, `PPG_GREEN`
(with accelerometer), `SPO2`, `BIA`, `SWEAT_LOSS`, `SKIN_TEMPERATURE`, `PPG_CONTINUOUS`, `PPG_ON_DEMAND`,
`EDA_CONTINUOUS`, `MFBIA_ON_DEMAND` (`HP/com/samsung/android/service/health/tracking/tracker/capability/TrackerCapability.java:28`).
The sensor type numbers of the platform are in `HP/com/samsung/android/hardware/sensormanager/SemSensor.java:5-78`.

The Samsung Health Platform does not store health data. Its 3299 classes hold the tracking service, the
sensor manager, settings and the client library. A search for `com.samsung.shealth` literals over `HP/`
returns nothing.

### 2.3 What Samsung Health asks from Google Health Services

| Registration | Data requested | Evidence |
| --- | --- | --- |
| Passive listener, callback | `DataType.FLOORS` and user activity info | `SH/defpackage/pof.java:32`, `SH/defpackage/pof.java:93-110` |
| Passive listener, data handling | `DataType.HEART_RATE_BPM`, one Samsung-private interval type `health_services.device_private.65539`, `DataType.FLOORS` | `SH/defpackage/wsb.java:792-817`, `SH/defpackage/pnf.java:17` |
| Passive listener, service | user activity state for sleep (`WhsDataPassiveService`) | `SH/com/samsung/android/wear/shealth/whs/common/service/WhsDataPassiveService.java:38-52`, `SH/defpackage/wsb.java:843-851` |
| Exercise | Running: `ABSOLUTE_ELEVATION` and its stats, `CALORIES_TOTAL`, `DISTANCE`, `DISTANCE_TOTAL`, `STEPS_TOTAL`, `LOCATION`, `PACE`, `SPEED`, `STEPS_PER_MINUTE`, `ELEVATION_GAIN_TOTAL`, `ELEVATION_LOSS_TOTAL`, seven private types, plus `HEART_RATE_BPM` and `VO2_MAX`. Walking and hiking: the same without `VO2_MAX`. Treadmill running: without location and elevation. Biking: without steps. Pool swimming: `CALORIES_TOTAL`, `DISTANCE`, `SWIMMING_STROKES`, `RESTING_EXERCISE_DURATION`, `PACE`, `SWIMMING_LAP_COUNT`. Open water: `CALORIES_TOTAL`, `DISTANCE_TOTAL`, `SWIMMING_STROKES_TOTAL`, `LOCATION`, `SPEED_STATS`. `HEART_RATE_BPM` and `VO2_MAX` are removed when the flags `use_whs_hr_exercise_sensor` and `use_whs_vo2_max_sensor` are off. | `SH/defpackage/cof.java:25-55`, `SH/defpackage/bof.java:328-360` |

Samsung-private WHS data types carry ids 65537 to 65543 and 131073 to 131080
(`SH/defpackage/pnf.java:9-28`). Their meaning was not read. WHS passes the number through to its tracker
(`HS/defpackage/bpy.java:539-547`).

### 2.4 Google fitness store and Play services health tracking store

The Google fitness store is the database of the fitness code of Play services
(`docs/health/google-fitness-sync.md`, section 3.1). Play services also has a second store for health
tracking, a Room database with the tables `exercise_metrics`, `exercise_sessions`, `passive_metrics`,
`passive_registrations`, `trajectory_sessions`, `trajectory_files`
(`GMS/com/google/android/gms/health/tracking/storage/HealthTrackingRoomDatabase_Impl.java:42`). Section 7
says what is known about their content.

### 2.5 Samsung Health Monitor

The app `com.samsung.android.shealthmonitor` advertises the capabilities `capability_bp`, `capability_ecg`,
`capability_ihrn` and `capability_sleep` on the watch (`D:1513-1518`). Its trusted peer is the same package
on the phone, under the Samsung certificate (`D:451`). The platform tracker that feeds it exposes ECG values
`LEAD_OFF`, `SEQUENCE`, `PPG_GREEN`, `ECG_MV`, `MAX_THRESHOLD_MV`, `MIN_THRESHOLD_MV`
(`HP/com/samsung/android/service/health/tracking/data/ValueKey.java:29-36`). The APK
`analysis/watch/apk/SamsungHealthMonitor.apk` was not decompiled. Its tables, fields and phone protocol are
unknown.

## 3. Inventory

Column "How recorded" uses these words. Continuous raw: one row per sample or per minute. Bin: an
aggregate over an hour or another fixed window, stored with a JSON list of finer buckets in `binning_data`.
Daily: one row per day. Session: one row per sleep, workout or measurement session. Event: one row per
alert. Units are marked "inferred" when the code shows only a range or a column type.

`binning_data` JSON rows were read for these types: heart rate `{start_time, end_time, heart_rate,
heart_rate_min, heart_rate_max}` (`SH/com/samsung/android/wear/shealth/tracker/heartrate/ContinuousHrBinningMessageBuilder$Companion$HrBinningData.java`);
stress `{start_time, end_time, score, score_max, score_min, flag, level}`
(`SH/com/samsung/android/wear/shealth/data/healthdata/contract/Stress.java:36-55`); HRV `{start_time,
end_time, sdnn, rmssd}` (`SH/com/samsung/android/wear/shealth/tracker/hrv/HrvDao$HrvBinningData.java`);
skin temperature `{start_time, end_time, mean, min, max}`
(`SH/com/samsung/android/wear/shealth/tracker/temperature/sleep/SleepSkinTemperatureBinningMessageBuilder$SleepSkinTemperatureJsonData.java:18-24`);
training load `{time_in_millis, training_load, accumulated_training_load, recovery_time}`
(`SH/com/samsung/android/wear/shealth/tracker/trainingload/HourlyTLBinningMessageBuilder$Companion$TLBinningData.java`);
movement `{startTime, endTime, activityLevel}` (`SH/com/samsung/android/wear/shealth/tracker/movement/MovementBinningData.java`);
respiration `{startTime, endTime, respiratoryRate}`
(`SH/com/samsung/android/wear/shealth/tracker/respiration/sleep/SleepRespirationBinningData.java`).

### 3.1 Heart rate

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| A1 | Heart rate, continuous sample (`heart_rate`, `min_heart_rate`, `max_heart_rate`) | bpm, inferred | continuous raw, about one row per minute | SH `com.samsung.wear.heart_rate.continuous_raw` | none known (local table) | DDL `SH/defpackage/np8.java:57`, `SH/defpackage/ub0.java:274-280`; insert `SH/defpackage/vs1.java:136`; `L:57194-57219`; rows older than the current hour are deleted after the bin is built `SH/defpackage/vs1.java:340`, `L:57279` |
| A2 | Heart rate, hourly bin (`heart_rate` average, `min`, `max`, `heart_beat_count`, `binning_data`, `tag_id` 21313) | bpm, inferred | bin, one per hour | SH `com.samsung.shealth.tracker.heart_rate` | door 2 | columns `SH/defpackage/bb.java:95-108`; written by `ContinuousHrSyncDataManager` `SH/defpackage/vs1.java:277-328`; `L:57218-57274` |
| A3 | Daily resting heart rate (same table, daily resting tag) | bpm, inferred | daily, computed from candidates | SH `com.samsung.shealth.tracker.heart_rate`, candidates in `com.samsung.wear.heart_rate.resting_candidate` | door 2 | candidates `SH/defpackage/np8.java:61`, `SH/defpackage/ub0.java:282-287`; `DailyHrDataManager` and `RestingHrController` `SH/defpackage/wsb.java:129-357`; `L:57190-57248` (tag `DAILY_RESTING_AUTO`) |
| A4 | Heart rate while sleeping (`heart_rate`, `rri`) | bpm and ms, inferred | continuous raw during sleep | SH `com.samsung.wear.heart_rate.while_sleep_raw` | none known (local table) | `SH/defpackage/np8.java:65`, `SH/defpackage/ub0.java:289-295`; writer `SleepHrDataController` `SH/defpackage/bnc.java:91` |
| A5 | Heart rate alert (`heart_rate`, `threshold`, `min`, `max`, `binning_data`, `tag_id`, `source`) | bpm, inferred | event | SH `com.samsung.shealth.alerted_heart_rate` | door 2 | `SH/defpackage/bb.java:24-37`; DAO `HeartRateAlertTableDao` in `SH/defpackage/ha8.java` |

### 3.2 Stress

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| B1 | Stress, continuous sample (`score`, `max_score`, `min_score`, `flag`, `level`) | score 0 to 100, inferred | continuous raw, one row per minute or more | SH `com.samsung.wear.stress.continuous_raw` | none known (local table) | `SH/defpackage/np8.java:97`, `SH/defpackage/ub0.java:368-376`; insert `SH/defpackage/bt1.java:123`; `L:31957`, `L:39318`, `L:49903`; sensor values every second `L:28986` |
| B2 | Stress, hourly bin (`score`, `min`, `max`, `algorithm`, `binning_data`, `tag_id` 10011) | score 0 to 100 | bin, one per hour | SH `com.samsung.shealth.stress` | door 2 | `SH/defpackage/bb.java:330-343`; `StressDataManager` `SH/defpackage/dt1.java:163-186`; raw rows deleted `SH/defpackage/dt1.java:201` |
| B3 | Stress, on-demand measurement | score 0 to 100 | session, started by the user. Inferred: same table, other tag; the row can carry a JSON `{heartrate, spo2}` | SH `com.samsung.shealth.stress` | door 2 | `SH/com/samsung/android/wear/shealth/data/healthdata/contract/Stress.java:17-29`, `:166-175` |
| B4 | Stress histogram (`base_hr`, `decay_time`, `histogram` BLOB) | not read | daily, inferred | SH `com.samsung.shealth.stress.histogram` | door 2 | `SH/defpackage/id2.java:165-172`, `SH/defpackage/lbb.java:98` |
| B5 | Stress alert | none | event | SH `com.samsung.shealth.alerted_stress` | door 2 | `SH/defpackage/bb.java:39-44` |

### 3.3 Steps, activity and energy

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| C1 | Step count bin (`count`, `run_step`, `walk_step`, `distance`, `speed`, `calorie`, `duration`, `sample_position_type`) | steps; m and m/s, inferred from the ranges; kcal, inferred | bin from the pedometer sensor | SH `com.samsung.shealth.tracker.pedometer_step_count` | door 2 | `SH/defpackage/id2.java:770-783`, `SH/defpackage/lt3.java:135`; writers `SH/defpackage/osa.java:173`, `SH/defpackage/sm.java:123`; `StepsDataTracker` `L:29960`; pedometer event `L:53064-53070` |
| C2 | Daily step summary (`step_count`, `walk_step_count`, `run_step_count`, `speed`, `calorie`, `distance`, `healthy_step`, `active_time`, `binning_data`, `recommendation`) | steps, m, kcal, inferred | daily | SH `com.samsung.shealth.tracker.pedometer_day_summary` | none known (not in the marking table, `SH/defpackage/lt3.java:591-592`) | `SH/defpackage/id2.java:742-761`, `SH/defpackage/lt3.java:127` |
| C3 | Daily activity summary (`active_time`, `run_time`, `walk_time`, `others_time`, `calorie`, `distance`, `step_count`, `score`, `goal`, `target`, `longest_active_time`, `longest_idle_time`, `move_hourly_count`, `exercise_time`, `dynamic_active_time`, `floor_count`) | ms for durations, inferred from the range 0 to 86400000 | daily | SH `com.samsung.shealth.activity.day_summary` | none known (not in the marking table, `SH/defpackage/gd2.java:62-64`) | `SH/defpackage/id2.java:60-91`, `SH/defpackage/m6.java:10` |
| C4 | Daily activity, local copy (`active_calorie`, `exercise_calorie`, `active_time`, `exercise_time`, `dynamic_active_time`, `move_hourly_count`, `floor_count`, `step_count`, targets, goal status) | kcal, ms, inferred | daily | SH `com.samsung.wear.activity.day_summary` | none known (not in the marking table, `SH/defpackage/bb.java:847-848`) | `SH/defpackage/bb.java:138-165`; writer `DailyActivityWeekDataDao` `SH/defpackage/bb2.java:94` |
| C5 | Calories per day (`active_calorie`, `rest_calorie`, `tef_calorie`, `active_time`, `exercise_calories`, `total_exercise_calories`, `active_calories_goal`) | kcal, inferred | daily | SH `com.samsung.shealth.calories_burned.details` | none known (not in the marking table, `SH/defpackage/v5.java:515-516`) | `SH/defpackage/id2.java:92-106` |
| C6 | Floors climbed (`floor`, `raw_data` BLOB) | floors | bin from the WHS floors or the Samsung stair sensor | SH `com.samsung.health.floors_climbed` | door 2 | `SH/defpackage/id2.java:561-567`, `SH/defpackage/lt3.java:71`; writer `FloorDao` `SH/defpackage/t70.java:120-146`; WHS floors `SH/defpackage/wsb.java:806-812` |
| C7 | Inactivity duration | ms | sensor state, alert only. No history table was found. | none (state only) | none known | `SemInactiveTimeSensorEvent` `SH/defpackage/ay7.java:41`; `InactiveTimeTracker` `SH/defpackage/jy7.java:60-92`; `L:32545` |
| C8 | Movement level (`binning_data`, `comment`) | not read | bin | SH `com.samsung.health.movement` | door 2 | `SH/defpackage/bb.java:247-254`; DAO `MovementDao` `SH/defpackage/fn9.java` |

### 3.4 Sleep

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| D1 | Sleep session (`sleep_score`, `sleep_duration`, `efficiency`, `sleep_cycle`, `movement_awakening`, `physical_recovery`, `mental_recovery`, `factor_01` to `factor_10`, `sleep_type`, `total_rem_duration`, `total_light_duration`, `deep_score`, `rem_score`, `wake_score`, `latency_score`, `total_sleep_time_score`, `sleep_efficiency_with_latency`, `nap_score`, `original_bed_time`, `original_wake_up_time`) | minutes for durations, inferred from the range 0 to 1440 | session | SH `com.samsung.shealth.sleep` | door 2 | `SH/defpackage/lh1.java:529-575`, `SH/defpackage/lbb.java:42`; rows on the watch are written from Samsung Cloud data `SH/defpackage/lgb.java:176-185` |
| D2 | Combined sleep session (same fields plus `combined_id`, `bedtime_detection_delay`, `wakeup_time_detection_delay`) | minutes, inferred | session | SH `com.samsung.shealth.sleep_combined` | door 2 | `SH/defpackage/lh1.java:630-683`, `SH/defpackage/lbb.java:54` |
| D3 | Sleep stage segment (`sleep_id`, `stage` from 40001 to 40004) | code | segment | SH `com.samsung.health.sleep_stage` | door 2 | `SH/defpackage/lh1.java:713-721`, `SH/defpackage/lbb.java:66`. No writer in the watch app was found by the data type literal. Inferred: the stages are computed elsewhere and received. |
| D4 | Sleep status (`sleep_uuid`, `sleep_status` JSON BLOB, `json_version`) | not read | session | SH `com.samsung.shealth.sleep_data` | door 2 | `SH/defpackage/lh1.java:684-694`, `SH/defpackage/lbb.java:46`. No writer found by the data type literal. |
| D5 | Sleep raw record (`sleep_uuid`, `data` BLOB, `version`) | not read | session | SH `com.samsung.shealth.sleep_raw_data` | door 2 | `SH/defpackage/lh1.java:701-709`, `SH/defpackage/lbb.java:58`; writer `SH/defpackage/zpc.java:34-37` |
| D6 | Sleep raw sensor data (JSON with `acc` list and `rri_info` lists) | not read | continuous raw during sleep | SH `com.samsung.wear.sleep.raw` | none known (local table) | `SH/defpackage/np8.java:85`, `SH/defpackage/ub0.java:340-345`; `SleepRawData` `SH/com/samsung/android/wear/shealth/tracker/sleep/data/SleepRawData.java:25-30`; DAO `TSleepLocalRawDataDao` `SH/defpackage/qnc.java` |
| D7 | Heart rate, SpO2 and respiration bins during sleep (`avg`, `min`, `max`; `channel`, `time`; `respiratoryRate`) | bpm, percent, breaths per minute, inferred | bins during sleep | not placed. The classes exist, the table that holds them was not found. | none known | `SH/com/samsung/android/wear/shealth/tracker/sleep/data/SleepHRBinningData.java:19-26`, `SH/com/samsung/android/wear/shealth/tracker/spo2/continuous/Spo2SleepRawDataMessageBuilder$SleepSpo2RawData.java`, `SH/com/samsung/android/wear/shealth/tracker/respiration/sleep/SleepRespirationBinningData.java` |
| D8 | Snoring (`duration`) | ms, inferred | session, inferred | SH `com.samsung.shealth.sleep_snoring` | none known (no writer found, and not in the marking table, `SH/defpackage/lbb.java:557-558`) | `SH/defpackage/lh1.java:710-718`, `SH/defpackage/lbb.java:62` |

### 3.5 Oxygen, respiration, HRV and skin temperature

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| E1 | SpO2, continuous sample (`min_spo2`, `max_spo2`, `avg_spo2`, `channel`) | percent, inferred | continuous raw, one row per minute | SH `com.samsung.wear.spo2.continuous_raw` | none known (local table) | `SH/defpackage/np8.java:93`, `SH/defpackage/ub0.java:359-366`; `insertContinuousOneMinuteData` `SH/com/samsung/android/wear/shealth/tracker/spo2/continuous/a.java:86-100` |
| E2 | SpO2 session (`spo2`, `heart_rate`, `low_duration`, `min`, `max`, `binning` BLOB, `coverage_rate`, `source`, `tag_id`) | percent, inferred | session (sleep session or on-demand measurement) | SH `com.samsung.shealth.tracker.oxygen_saturation` | door 2 | `SH/defpackage/bb.java:256-272`; writer `SH/com/samsung/android/wear/shealth/tracker/spo2/continuous/a.java:379-414` |
| E3 | SpO2 raw bins (`binning_data` compressed JSON, `is_integrated`) | not read | bin | SH `com.samsung.health.oxygen_saturation.raw` | door 2 | `SH/defpackage/bb.java:274-281`; writer `SH/com/samsung/android/wear/shealth/tracker/spo2/continuous/a.java:436-442` |
| E4 | Respiration rate, raw (`data` BLOB) | not read | continuous raw | SH `com.samsung.wear.respiration.continuous_raw` | none known (local table) | `SH/defpackage/mp8.java:26-31`; DAO `RespirationRawDao` `SH/defpackage/q4b.java:39-75` |
| E5 | Respiration rate (`average`, `upper_limit`, `lower_limit`, `is_outlier`, `binning_data`, `pplib_version`) | breaths per minute, inferred | bin, also during sleep | SH `com.samsung.health.respiratory_rate` | door 2 | `SH/defpackage/bb.java:283-295`; writers `SleepRespirationDao` `SH/defpackage/mqc.java` and `SH/defpackage/y2e.java` |
| E6 | HRV, raw (`sdnn`, `rmssd`) | ms, inferred | continuous raw | SH `com.samsung.wear.hrv.raw` | none known (local table) | `SH/defpackage/mp8.java:17-23`; DAO `HrvDao` `SH/com/samsung/android/wear/shealth/tracker/hrv/b.java:142-157` |
| E7 | HRV (`binning_data`, `comment`) | ms, inferred | bin | SH `com.samsung.health.hrv` | door 2 | `SH/defpackage/bb.java:110-117`; writer `SH/com/samsung/android/wear/shealth/tracker/hrv/b.java:82-108` |
| E8 | Skin temperature (`temperature`, `baseline`, `lower_bound`, `upper_bound`, `min`, `max`, `binning_data`, `tag_id`, `stat_m1`, `stat_m2`, `stat_n`) | degrees Celsius, inferred from the range 10 to 50 | bin and sleep session | SH `com.samsung.health.skin_temperature` | door 2 | `SH/defpackage/id2.java:211-227`, `SH/defpackage/lbb.java:26`; writer `SleepSkinTemperatureDao` `SH/com/samsung/android/wear/shealth/tracker/temperature/sleep/b.java:143` |
| E9 | Skin temperature during sleep (`object_temperature`, `ambient_temperature`, `it_temperature`) | degrees Celsius, inferred | continuous raw during sleep | SH `com.samsung.wear.body_temperature.while_sleep_raw` | none known (local table) | `SH/defpackage/np8.java:21`, `SH/defpackage/ub0.java:164-171`; writer `SH/defpackage/jdc.java:82` |
| E10 | Skin temperature session statistics (`stats` BLOB) | not read | session | SH `com.samsung.wear.skin_temperature.session_stats` | none known (local table, no writer found) | `SH/defpackage/np8.java:81`, `SH/defpackage/ub0.java:333-338` |
| E11 | Women's health skin temperature (`day_time`, `temperature`, `temperature_delta`, `excluded`) and its raw rows (`temperature` BLOB, `hr_rri` BLOB) | degrees Celsius, inferred | daily and bin | SH `com.samsung.shealth.cycle.daily_temperature`, `com.samsung.shealth.cycle.daily_temperature.raw` | door 2 | `SH/defpackage/id2.java:269-287`, `SH/defpackage/v5.java:73-78`; writer `SH/com/samsung/android/wear/shealth/tracker/temperature/womenhealth/c.java:70-81` |

### 3.6 Scores and derived values

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| F1 | Energy score (`total_score`, `sleep_score`, `activity_score`, `shr_score`, `shrv_score`, `sleep_balance`, `sleep_regularity`, `sleep_timing`, `active_time`, `mvpa_time`, `mvpa_impulse`, `stable_hr_time_rate`, `max_hr`, ranges and scales) | score, inferred 0 to 100 | daily | SH `com.samsung.shealth.vitality_score` | none known (not in the marking table, `SH/defpackage/wbf.java:223-224`) | `SH/defpackage/wbf.java:59-123`; DAO `VitalityDataDao` `SH/defpackage/kbf.java` |
| F2 | Energy score before and after a nap (`score_before`, `score_after`) | score 0 to 100 | per nap | SH `com.samsung.shealth.vitality.nap_data` | none known (not in the marking table, `SH/defpackage/bb.java:859-860`) | `SH/defpackage/bb.java:384-392` |
| F3 | Daily vitals (`shr_average`, `shrv_average`, `spo2_average`, `respiratory_rate_average`, `skin_temp_average`, each with baseline min and max and a level position) | unit of each vital | daily | SH `com.samsung.shealth.vitals.daily` | none known (not in the marking table, `SH/defpackage/wbf.java:225-226`) | `SH/defpackage/wbf.java:21-45`; DAO `VitalsDataDao` `SH/defpackage/vi7.java`. Inferred: `shr` is sleeping heart rate, `shrv` is sleeping HRV. |
| F4 | Heart health score (`exercise_score`, `mean_arterial_pressure_score`, `sleep_score`, `body_mass_index_score`, `total_score`, `insight`) | score | daily | SH `com.samsung.shealth.heart_health_score` | door 2 | `SH/defpackage/bb.java:81-93`; DAO `SH/defpackage/x67.java` |
| F5 | Vascular load (`data` BLOB) | not read | bin | SH `com.samsung.shealth.vascular_load_raw_data` | door 2 | `SH/defpackage/bb.java:215-221`; writers `SH/defpackage/iy8.java`, `SH/defpackage/tyd.java`; tracker `VascularLoadTracker` `SH/defpackage/o2f.java` |
| F6 | Mean arterial pressure (`type`, `measurement`) | mmHg, inferred | measurement | SH `com.samsung.shealth.mean_arterial_pressure` | door 2 | `SH/defpackage/bb.java:206-213`; writers `SH/defpackage/yef.java`, `SH/defpackage/zx8.java` |
| F7 | MAP sensor samples (`feature`, `sbp`, `dbp`, `map`, `hr`) and session info (`map_session_info` BLOB) | mmHg and bpm, inferred | raw samples | SH `com.samsung.wear.mean_arterial_pressure.map_samples`, `com.samsung.wear.mean_arterial_pressure.map_session_info` | none known (not in the marking table, `SH/defpackage/bb.java:851-854`) | `SH/defpackage/bb.java:175-191` |
| F8 | Blood pressure trend (`origin_device_uuid`, `type`, `systolic_bp`, `diastolic_bp`, `error`, `features`) | mmHg, inferred from the ranges 300 and 250 | measurement | SH `com.samsung.shealth.blood_pressure_trends` | door 2 | `SH/defpackage/bb.java:54-65`; writers `SH/defpackage/iw0.java`, `SH/defpackage/ew0.java` |
| F9 | Training load of a workout (`training_load`, `accumulated_training_load`, `recovery_time`, `binning_data`) | not read; minutes for `recovery_time`, inferred | session | SH `com.samsung.shealth.training_load` | door 2 | `SH/defpackage/bb.java:373-382`; writers `SH/defpackage/bme.java`, `SH/defpackage/mle.java` |
| F10 | Training load per day (`recommend`, `accumulated_training_load`, `recovery_time`, `max_training_load`, `recommend_upper_bound`, `recommend_lower_bound`, `acute_training_load`, `chronic_training_load`) | not read; minutes for `recovery_time`, inferred from the range 0 to 2520 | daily | SH `com.samsung.shealth.training_load.daily` | door 2 | `SH/defpackage/bb.java:345-361` |
| F11 | Raw green PPG samples of the blood pressure trend tracker (`sample_data` BLOB) | not read | continuous raw | SH `com.samsung.wear.local_map_raw_data` | none known (not in the marking table, `SH/defpackage/bb.java:849-850`) | `SH/defpackage/bb.java:167-173`; DAO `LocalMapRawDataDaoImpl` `SH/defpackage/bq8.java:64-159`; row format inferred from `LocalMapSensorData` (`greenValue`, `isAgcStabilized`, `isMovementDetected`, `isWearingDevice`, `utcTimeMs`) `SH/com/samsung/android/wear/shealth/tracker/bptrend/data/local/entities/LocalMapSensorData.java:11-18` |

### 3.7 Body

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| H1 | Weight and body composition (`weight`, `height`, `fat_free`, `fat_free_mass`, `body_fat`, `body_fat_mass`, `muscle_mass`, `vfa_level`, `total_body_water`, `basal_metabolic_rate`, `skeletal_muscle`, `skeletal_muscle_mass`) | kg, percent and kcal, inferred from the ranges | measurement (BIA sensor) or entered by the user (inferred) | SH `com.samsung.health.weight` | door 2 | `SH/defpackage/id2.java:173-191`, `SH/defpackage/lbb.java:110`; writer `SH/defpackage/jpa.java:59`; BIA values `HP/com/samsung/android/service/health/tracking/data/ValueKey.java:14-27` |
| H2 | Height (`height`) | cm, inferred from the range 20 to 300 | entered by the user (inferred) | SH `com.samsung.health.height` | door 2 | `SH/defpackage/id2.java:152-158`, `SH/defpackage/lt3.java:91` |
| H3 | Antioxidant index (`antioxidant`) | 0 to 100 | measurement | SH `com.samsung.health.antioxidant` | door 2 | `SH/defpackage/bb.java:46-52` |
| H4 | AGE index (`day_time`, `score`, `percent`, `measurement_result`, `level_boundary`), raw bins, sensor data (`score`, `algo_version`, `feature`) | score 0 to 500, percent 0 to 100 | measurement and bins | SH `com.samsung.health.advanced_glycation_endproduct`, `com.samsung.health.advanced_glycation_endproduct.raw`, `com.samsung.wear.advanced_glycation_endproduct.sensor_data` | door 2. Inferred: not recorded on this watch, the sensor module logs "Not supported" (`SH/defpackage/lz1.java:2828`). | `SH/defpackage/lh1.java:514-524`, `SH/defpackage/bb.java:394-401`, `SH/defpackage/mp8.java:34-40` |
| H5 | Sound level (`average`, `min`, `max`, `duration`, `over_80db`, `binning_data`) and its daily summary | dB, inferred from the range 0 to 150 | bin and daily | SH `com.samsung.health.sound_level`, `com.samsung.health.sound_level_summary` | door 2. Inferred: not recorded on this watch, the sensor module is "Not supported" or an emulator (`SH/defpackage/lz1.java:1953-1982`). | `SH/defpackage/bb.java:297-328` |

### 3.8 Samsung Health Monitor

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| I1 | ECG (`ECG_MV`, `LEAD_OFF`, `SEQUENCE`, `PPG_GREEN`) | mV | session, Samsung Health Monitor | Samsung Health Monitor app, store not read | none known | capability `D:1516`; values `HP/com/samsung/android/service/health/tracking/data/ValueKey.java:29-36` |
| I2 | Blood pressure with cuff calibration | mmHg, inferred | session, Samsung Health Monitor | Samsung Health Monitor app, store not read | none known | capability `D:1515` |
| I3 | Irregular heart rhythm notification | none | event, Samsung Health Monitor | Samsung Health Monitor app, store not read | none known | capability `D:1517` |
| I4 | Sleep features of Samsung Health Monitor (`capability_sleep`) | not read | not read | Samsung Health Monitor app, store not read | none known | capability `D:1518` |

### 3.9 Google fitness store

The fitness recording code of Play services handles these data types for a Recording subscription: steps and
heart rate from the hardware sensors (`GMS/com/google/android/gms/fitness/sensors/local/LocalSensorAdapter$ConvertingListener.java:115-120`,
`GMS/defpackage/bcfl.java:193-299`), distance, calories and activity in the same broker
(`GMS/defpackage/bcev.java:14-15`, `GMS/defpackage/bcfl.java:87-107`). Part of that method did not decompile
(`GMS/defpackage/bcfl.java:72-88`). The dump of the watch's Play services settles what is recorded
(`G:401-437`, [google-fitness-sync.md](google-fitness-sync.md) section 7): one subscription, for
`com.google.step_count.cumulative`, taken by Play services itself on 2026-06-08, and one data source with
data. Nothing else of this section is recorded on this watch.

| # | Metric | Unit | How recorded | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| J1 | Steps, cumulative and delta (`steps`) | steps | recorded by Play services itself at its init, no app needed (`G:409-411`, `G:437`) | Google fitness store `com.google.step_count.cumulative`, `com.google.step_count.delta`, account `none` | none known: the store's account is `none`, which the sync ignores (`G:404`, `G:1104`) | registry `analysis/health/notes.txt` part E; sensor type 19 in `GMS/com/google/android/gms/fitness/sensors/local/LocalSensorAdapter$ConvertingListener.java:116-119` |
| J2 | Heart rate (`bpm`) | bpm | recorded when an app subscribes | Google fitness store `com.google.heart_rate.bpm` | none known (not recorded on this watch: `G:401-437` lists one subscription, steps) | sensor type 21 in the same file `:117` |
| J3 | Distance (`distance`) | m, inferred | recorded when an app subscribes | Google fitness store `com.google.distance.delta` | none known (not recorded on this watch: `G:401-437` lists one subscription, steps) | `GMS/defpackage/bcfl.java:107`, `GMS/defpackage/bcev.java:15` |
| J4 | Calories (`calories`) | kcal, inferred | derived (inferred: from steps) when an app subscribes | Google fitness store `com.google.calories.expended` | none known (not recorded on this watch: `G:401-437` lists one subscription, steps) | `GMS/defpackage/bcev.java:15`, `GMS/defpackage/bbfw.java:284` |
| J5 | Location (`latitude`, `longitude`, `accuracy`, `altitude`) | degrees and m, inferred | recorded when an app subscribes | Google fitness store `com.google.location.sample`, `com.google.location.track` | none known (not recorded on this watch: `G:401-437` lists one subscription, steps) | `GMS/defpackage/bcfl.java:87-95`, `GMS/defpackage/bcfl.java:299` |
| J6 | Activity segments (`activity`) | code | derived when an app subscribes | Google fitness store `com.google.activity.segment` | none known (not recorded on this watch: `G:401-437` lists one subscription, steps) | `GMS/defpackage/bcev.java:14` |

### 3.10 Tables excluded from the marking table

These models return false for `g()`. Door 2 does not send them to the phone: each run queries the
marking table only (`SH/defpackage/nf4.java:267-281`).

| Data type | Evidence |
| --- | --- |
| every `com.samsung.wear.*` table (`np8` and `mp8` models) | `SH/defpackage/op8.java:11-15` |
| `com.samsung.shealth.insight_message` | `SH/defpackage/bb.java:845-846` |
| `com.samsung.wear.activity.day_summary` | `SH/defpackage/bb.java:847-848` |
| `com.samsung.wear.local_map_raw_data`, `com.samsung.wear.mean_arterial_pressure.map_samples`, `com.samsung.wear.mean_arterial_pressure.map_session_info`, `com.samsung.wear.resource_info` | `SH/defpackage/bb.java:849-856` |
| `com.samsung.shealth.training_load.goal` | `SH/defpackage/bb.java:857-858` |
| `com.samsung.shealth.vitality.nap_data` | `SH/defpackage/bb.java:859-860` |
| `com.samsung.shealth.sleep_snoring` | `SH/defpackage/lbb.java:557-558` |
| `com.samsung.shealth.social.friends`, `social.group_challenge`, `social.leaderboard`, `social.public_challenge`, `social.public_challenge.extra`, `social.service_status` | `SH/defpackage/lbb.java:562-573` |
| `com.samsung.shealth.exercise.periodization_training_program`, `com.samsung.shealth.exercise.periodization_training_schedule` | `SH/defpackage/lt3.java:583-586` |
| `com.samsung.shealth.health_analytics` | `SH/defpackage/lt3.java:587-588` |
| `com.samsung.shealth.hsp.references` | `SH/defpackage/lt3.java:589-590` |
| `com.samsung.shealth.tracker.pedometer_day_summary` | `SH/defpackage/lt3.java:591-592` |
| `com.samsung.health.advanced_glycation_endproduct` | `SH/defpackage/v5.java:513-514` |
| `com.samsung.shealth.calories_burned.details` | `SH/defpackage/v5.java:515-516` |
| `com.samsung.shealth.cycle.prediction` | `SH/defpackage/v5.java:517-518` |
| `delete.info` (internal) | `SH/defpackage/v5.java:519-520` |
| `com.samsung.shealth.activity.day_summary` | `SH/defpackage/gd2.java:62-64` |
| `com.samsung.shealth.vitality_score`, `com.samsung.shealth.vitals.daily` | `SH/defpackage/wbf.java:223-226` |

## 4. Workout metrics

A workout is tracked by WHS on request of Samsung Health (`SH/defpackage/bof.java:328-360`,
`SH/defpackage/lz1.java:983-1111`). Samsung Health writes the result into `com.samsung.shealth.exercise`
and its companion tables. The DDL of the exercise table is `SH/defpackage/lt3.java:31`; its column registry
is `SH/defpackage/id2.java:366`. Units are not in the code. They are inferred from the column names and
ranges.

| # | Metric | Column or field | Unit | Store on the watch | Door | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| G1 | Duration | `duration`, `total_duration` | ms, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; type `DURATION` `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/ExerciseDataType.java:18` |
| G2 | Distance | `distance` | m, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; WHS `DISTANCE`, `DISTANCE_TOTAL` `SH/defpackage/cof.java:48` |
| G3 | Calories | `calorie`, `total_calorie` | kcal, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; WHS `CALORIES_TOTAL` `SH/defpackage/cof.java:48` |
| G4 | Speed | `max_speed`, `mean_speed` | m/s, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31` |
| G5 | Heart rate | `max_heart_rate`, `min_heart_rate`, `mean_heart_rate`, `heart_rate_sample_count`, `heart_rate_deviceuuid` | bpm, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; WHS `HEART_RATE_BPM` `SH/defpackage/cof.java:52` |
| G6 | Cadence | `max_cadence`, `mean_cadence` | steps or strokes per minute, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31` |
| G7 | Power | `max_power`, `mean_power` | W, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31` |
| G8 | Cycling rate | `mean_rpm`, `max_rpm` | rpm, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31` |
| G9 | Altitude | `max_altitude`, `min_altitude`, `altitude_gain`, `altitude_loss` | m, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; WHS `ABSOLUTE_ELEVATION`, `ELEVATION_GAIN_TOTAL`, `ELEVATION_LOSS_TOTAL` `SH/defpackage/cof.java:25-47` |
| G10 | Incline and decline distance | `incline_distance`, `decline_distance` | m, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31` |
| G11 | Calorie burn rate | `max_caloricburn_rate`, `mean_caloricburn_rate` | kcal per hour, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31` |
| G12 | Repetitions and sets | `count`, `count_type`; `reps`, `weight`, `weight_unit`, `duration` in `subset_data` | count, kg as entered | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/SubsetData.java:15-30` |
| G13 | VO2 max estimate | `vo2_max` | ml/kg/min, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; WHS `VO2_MAX` `SH/defpackage/cof.java:53`; delegate `SH/com/samsung/android/wear/shealth/tracker/exercise/instream/Vo2MaxDelegate.java` |
| G14 | Percent of VO2 max over time | `percent_of_vo2max` per live point | percent | SH `com.samsung.wear.exercise.live_data` and `live_data` BLOB | door 2 (through the BLOB; the `com.samsung.wear` table itself is local) | `SH/defpackage/np8.java:33`; `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/LiveData.java:28-29` |
| G15 | Sweat loss | `sweat_loss` | g or ml, not read | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/SweatLossData.java:13-16` |
| G16 | Functional threshold power | `ftp` | W, inferred | SH `com.samsung.shealth.exercise` | door 2 | `SH/defpackage/lt3.java:31`; `SH/com/samsung/android/wear/shealth/tracker/exercise/model/ExerciseFtpData.java` |
| G17 | Live series | `heart_rate`, `cadence`, `speed`, `distance`, `power`, `calorie`, `count` per `start_time`, with `elapsed_time`, `segment`, `interval`, `source_type` | as above | SH `com.samsung.wear.exercise.live_data`, BLOBs `live_data` and `live_data_internal` of `com.samsung.shealth.exercise` and `com.samsung.shealth.exercise.extension` | door 2 (through the BLOBs) | `SH/defpackage/np8.java:33`; `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/LiveData.java:13-38`, `LiveDataInternal.java:15-27`; extension table `SH/defpackage/id2.java:375-385` |
| G18 | Route | `latitude`, `longitude`, `altitude`, `accuracy`, `start_time` per point; `distance`, `duration`, `altitude_gain`, `altitude_loss`, `mean_grade`, start and end coordinates per route | degrees and m, inferred | SH `com.samsung.wear.exercise.route_data`, `com.samsung.shealth.exercise.route`, BLOBs `location_data` and `location_data_internal` | door 2 (through the route table and BLOBs) | `SH/defpackage/np8.java:53`; `SH/defpackage/id2.java:434-454`, `SH/defpackage/lt3.java:55`; `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/LocationData.java:13-26`; repository `SH/defpackage/fu4.java` |
| G19 | Swimming lengths | `stroke_type`, `stroke_count`, `duration`, `resting_time`, `interval`; `pool_length`, `pool_length_unit` | count and ms, inferred | SH `com.samsung.wear.exercise.additional_swimming` and `additional` BLOB | door 2 (through the BLOB) | `SH/defpackage/np8.java:25`; `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/Length.java:23-27`, `Additional.java:36-46`, `SwimmingIndoorType.java:18-25`; WHS `SWIMMING_STROKES`, `SWIMMING_LAP_COUNT`, `RESTING_EXERCISE_DURATION` `SH/defpackage/cof.java:50-51` |
| G20 | Recovery heart rate | `heart_rate` BLOB per `exercise_id` | bpm, inferred | SH `com.samsung.shealth.exercise.recovery_heart_rate` | door 2 | `SH/defpackage/id2.java:404-411`, `SH/defpackage/lt3.java:51` |
| G21 | Heart rate zone result | `max_hr_custom`, `max_hr_auto`, `at`, `ant` (not read), `version` | bpm, inferred | SH `com.samsung.shealth.exercise.hr_zone` | door 2 | `SH/defpackage/id2.java:504-514`; DAO `ExerciseHrZoneDao` `SH/defpackage/tw3.java` |
| G22 | Floors during the workout | `floor` in `additional` BLOB | floors | SH `com.samsung.shealth.exercise` (`additional`) | door 2 | `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/Additional.java:38` |
| G23 | Incline | `avgIncline` in `additional` BLOB | percent, inferred | SH `com.samsung.shealth.exercise` (`additional`) | door 2 | `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/Additional.java:36` |
| G24 | Advanced metrics | `dataType`, `min`, `max`, `average`, `overallScore`, `scoreRatios`, chart `{duration, score, value}` in `additional_internal` BLOB | as named | SH `com.samsung.shealth.exercise` (`additional_internal`) | door 2 | `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/AdditionalInternal.java:51-70` |
| G25 | Segments and laps | `segment`, `elapsed_time` in live data; `interval`, `intervalGroup`, `intervalType` in `additional_internal` | index and ms | SH live data and `additional_internal` BLOB | door 2 | `SH/com/samsung/android/wear/shealth/tracker/exercise/data/contract/LiveDataInternal.java:15-27`, `AdditionalInternal.java:240-246` |
| G26 | Best record | `name`, `long_value`, `float_value` | as named | SH `com.samsung.wear.exercise.best_record`, `com.samsung.shealth.best_records` | door 2 (through `best_records`) | `SH/defpackage/np8.java:29`; `SH/defpackage/id2.java:476` |
| G27 | Weather at the workout | `temperature`, `humidity`, `wind_speed`, `uv_index`, `phrase`, position | as named | SH `com.samsung.shealth.exercise.weather` | door 2 | `SH/defpackage/id2.java:412-433`, `SH/defpackage/lt3.java:63` |
| G28 | Steps during the workout | WHS `STEPS_TOTAL`, `STEPS_PER_MINUTE` | steps | WHS only. No column of the exercise table was matched to it. | none known | `SH/defpackage/bof.java:341-342`; not placed |

## 5. Exercise type ids

From `Exercise.ExerciseType`, `SH/com/samsung/android/wear/shealth/data/healthdata/contract/Exercise.java:13-120`.
The id is stored in `exercise_type` of the exercise table. `UNDEFINED` takes its value from a protobuf
constant whose name ends in `99999` (`:120`). Inferred: 99999.

| Id | Name | Id | Name |
| --- | --- | --- | --- |
| 0 | OTHER_WORKOUT | 10001 | STRETCHING |
| 1001 | WALKING | 10002 | ROPE_SKIPPING |
| 1002 | RUNNING | 10003 | HULA_HOPING |
| 1006 | FLOOR | 10004 | PUSH_UP |
| 1007 | TRACK_RUNNING | 10005 | PULL_UP |
| 1008 | TRAIL_RUNNING | 10006 | SIT_UP |
| 9001002 | PACE_RUNNING | 10007 | CIRCUIT_TRAINING |
| 7001002 | PERIODIZATION_RUNNING | 10008 | MOUNTAIN_CLIMBER |
| 8001002 | FITNESS_PROGRAM_RUNNING | 10009 | JUMPING_JACK |
| 2001 | BASEBALL | 10010 | BURPEE_TEST |
| 2002 | SOFTBALL | 10011 | BENCH_PRESS |
| 2003 | CRICKET | 10012 | SQUAT |
| 3001 | GOLF | 10013 | LUNGE |
| 3003 | BOWLING | 10014 | LEG_PRESS |
| 4001 | HOCKEY | 10015 | LEG_EXTENSION |
| 4002 | RUGBY | 10016 | LEG_CURL |
| 4003 | BASKETBALL | 10017 | BACK_EXTENSION |
| 4004 | FOOTBALL | 10018 | LAT_PULLDOWN |
| 4005 | HANDBALL | 10019 | DEADLIFT |
| 4006 | AMERICAN_FOOTBALL | 10020 | SHOULDER_PRESS |
| 5001 | VOLLEYBALL | 10021 | FRONT_RAISE |
| 5002 | BEACH_VOLLEYBALL | 10022 | LATERAL_RAISE |
| 6001 | SQUASH | 10023 | CRUNCH |
| 6002 | TENNIS | 10024 | LEG_RAISE |
| 6003 | BADMINTON | 10025 | PLANK |
| 6004 | TABLE_TENNIS | 10026 | ARM_CURL |
| 6005 | RACQUETBALL | 10027 | ARM_EXTENSION |
| 7002 | BOXING | 10028 | SKATER |
| 7003 | MARTIAL_ARTS | 10029 | HIGH_KNEE |
| 8001 | BALLET | 11001 | INLINE_SKATING |
| 8002 | DANCING | 11002 | HANG_GLIDING |
| 8003 | BALLROOM_DANCING | 11004 | ARCHERY |
| 8004 | ZUMBA | 11005 | HORSE_RIDING |
| 9001 | PILATES | 11007 | CYCLING |
| 9002 | YOGA | 11008 | FLYING_DISC |
| 11009 | ROLLER_SKATING | 12001 | AEROBICS |
| 13001 | HIKING | 13002 | ROCK_CLIMBING |
| 13003 | BACKPACKING | 13004 | MOUNTAIN_BIKING |
| 13005 | ORIENTEERING | 14001 | SWIMMING_INSIDE |
| 9014001 | SWIMMING_OUTSIDE | 14002 | AQUAROBICS |
| 14003 | CANOEING | 14004 | SAILING |
| 14005 | SCUBA_DIVING | 14006 | SNORKELLING |
| 14007 | KAYAKING | 14008 | KITESURFING |
| 14009 | RAFTING | 14010 | ROWING |
| 14011 | WINDSURFING | 14012 | YACHTING |
| 14013 | WATER_SKIING | 15001 | STEP_MACHINE |
| 15002 | WEIGHT_MACHINE | 15003 | EXERCISE_BIKE |
| 15004 | ROWING_MACHINE | 15005 | TREADMILL |
| 15006 | ELLIPTICAL | 15007 | STAIR_MACHINE |
| 16001 | CROSS_COUNTRY_SKIING | 16002 | SKIING |
| 16003 | ICE_DANCING | 16004 | ICE_SKATING |
| 16006 | ICE_HOCKING | 16007 | SNOWBOARDING |
| 16008 | ALPINE_SKIING | 16009 | SNOWSHOEING |
| 99999 | UNDEFINED | | |

Samsung Health maps each id to a WHS `ExerciseType` before it starts the workout
(`SH/defpackage/bof.java:300-326`). The WHS names are in
`SH/androidx/health/services/client/data/ExerciseType.java:17-112`.

## 6. Lists that are not measurements

These tables hold goals, settings, challenges, social features, logs and coaching programs. They are listed
so that they are not mistaken for metrics. All are in the Samsung Health database.

| Group | Data types | Evidence |
| --- | --- | --- |
| Goals | `com.samsung.shealth.active_calories.goal`, `activity.daily_goal`, `dynamic_active_time.goal`, `exercise_calorie.goal`, `exercise_time.goal`, `move_hourly.goal`, `goal_type`, `floor_goal`, `body_composition_goal`, `food_goal`, `sleep_goal`, `training_load.goal`, `tracker.pedometer_recommendation` | `SH/defpackage/id2.java:48-59`, `:107-148`, `:192-210`, `:558`, `:568-575`, `:578-588`, `:762-769`; `SH/defpackage/lh1.java:695-709` |
| Settings | `com.samsung.shealth.preferences`, `service_preferences`, `wearable_settings`, `com.samsung.health.user_profile`, `com.samsung.health.device_profile`, `com.samsung.wear.pedometer_settings`, `com.samsung.wear.sleep.sensor_data`, `com.samsung.wear.provider_permission`, `com.samsung.wear.resource_info` | `SH/defpackage/id2.java:803-842`, `SH/defpackage/yr0.java:47-82`, `SH/defpackage/ub0.java:312-330`, `:346-357` |
| Workout settings | `com.samsung.shealth.exercise.max_heart_rate`, `exercise.hr_zone.settings`, `exercise.custom_exercise`, `exercise.routine`, `exercise.pacesetter`, `com.samsung.wear.exercise.pace_info`, `pace_element_info`, `program_info`, `program_schedule`, `com.samsung.wear.exercise.best_record` (local copy) | `SH/defpackage/id2.java:367-374`, `:386-403`, `:455-477`, `:515-523`; `SH/defpackage/np8.java:29-49` |
| Challenges and rewards | `com.samsung.shealth.exercise.challenge`, `exercise.challenge.history`, `badge`, `best_records` | `SH/defpackage/id2.java:476-503` |
| Training programs | `com.samsung.shealth.exercise.periodization_training_program`, `periodization_training_schedule`, `periodization_training_result` | `SH/defpackage/id2.java:524-544` |
| Sleep coaching | `com.samsung.shealth.program.sleep_coaching.daily_record`, `.mission`, `.session` | `SH/defpackage/lh1.java:584-628` |
| User logs | `com.samsung.shealth.breathing`, `mindfulness.history`, `mindfulness.favorites`, `mood`, `com.samsung.health.water_intake`, `food_intake`, `food_info`, `nutrition`, `medication`, `medication.log`, `medication.image` | `SH/defpackage/id2.java:151`, `:228-243`, `:577-653`, `:670-730`; `SH/defpackage/dz0.java:13-24` |
| Women's health logs | `com.samsung.health.cycle.cervical_mucus`, `cycle.factor`, `cycle.flow`, `cycle.lh_test`, `cycle.mood`, `cycle.note`, `cycle.profile`, `cycle.sexual_activity`, `cycle.symptom`, `com.samsung.shealth.cycle.custom_log`, `cycle.prediction`, `cycle.preferred` | `SH/defpackage/id2.java:257-363` |
| Social | `com.samsung.shealth.social.friends`, `group_challenge`, `leaderboard`, `public_challenge`, `public_challenge.extra`, `service_status` | `SH/defpackage/nr1.java:1076-1132` |
| Messages and analytics | `com.samsung.shealth.insight_message`, `insight.message_notification`, `health_analytics`, `hsp.references`, `com.samsung.wear.message` | `SH/defpackage/bb.java:119-136`, `SH/defpackage/id2.java:659-668`, `:786-802`, `SH/defpackage/cf2.java:131-138`, `SH/defpackage/ub0.java:300-310` |
| Internal | `delete.info` (copy of deleted rows, used by the sync) | `SH/defpackage/cf2.java:119-129` |

## 7. Google's side

### 7.1 What Health Services can record on this watch

| Fact | Evidence |
| --- | --- |
| The WHS client library bundled in Samsung Health names these public data types: `ABSOLUTE_ELEVATION` (and `_STATS`), `ACTIVE_EXERCISE_DURATION_TOTAL`, `CALORIES`, `CALORIES_DAILY`, `CALORIES_TOTAL`, `DECLINE_DISTANCE`, `DECLINE_DURATION`, `DISTANCE`, `DISTANCE_DAILY`, `DISTANCE_TOTAL`, `ELEVATION_GAIN`, `ELEVATION_LOSS`, `FLAT_GROUND_DISTANCE`, `FLAT_GROUND_DURATION`, `FLOORS`, `FLOORS_DAILY`, `FLOORS_TOTAL`, `GOLF_SHOT_COUNT`, `HEART_RATE_BPM`, `HEART_RATE_BPM_STATS`, `INCLINE_DISTANCE`, `INCLINE_DURATION`, `LOCATION`, `PACE`, `PACE_STATS`, `REP_COUNT`, `RESTING_EXERCISE_DURATION`, `RUNNING_STEPS`, `SPEED`, `SPEED_STATS`, `STEPS`, `STEPS_DAILY`, `STEPS_PER_MINUTE`, `STEPS_TOTAL`, `SWIMMING_LAP_COUNT`, `SWIMMING_STROKES`, `VO2_MAX`, `VO2_MAX_STATS`, `WALKING_STEPS`. | `SH/androidx/health/services/client/data/DataType.java:24-92` |
| WHS also exposes the user activity state (`USER_ACTIVITY_ASLEEP`, `USER_ACTIVITY_EXERCISE`, `USER_ACTIVITY_PASSIVE`, `USER_ACTIVITY_UNKNOWN`) and the health event `FALL_DETECTED`. | `SH/androidx/health/services/client/data/UserActivityState.java:14-17`, `SH/androidx/health/services/client/data/HealthEvent.java:113-114` |
| WHS keeps daily totals that reset at midnight. | `HS/com/google/android/wearable/healthservices/common/dailymetrics/TimeChangeReceiver.java:33-36`, `HS/defpackage/auq.java:112-131` |
| WHS names its tracker "owl" and its callbacks "SystemHealthService" and "HalCapabilitiesManager". The HAL vendor is not named in code. Inferred: the tracker is Samsung's health tracking service. | `HS/defpackage/bpy.java:27`, `HS/defpackage/bir.java:114-127` |
| `com.google.android.gms` and Fitbit are the two named clients of the WHS exercise API. | `HS/defpackage/bkd.java:20-21` |
| WHS does not use the Wearable API and does not name the fitness store. Its only wearable string is a package whitelist. | `HS/defpackage/bqh.java:11-22`; search for `fitness` over `HS/`: 0 file |

### 7.2 How data can reach the Google fitness store

| Path | What it does | Evidence |
| --- | --- | --- |
| App subscription | An app subscribes with the Fitness Recording API. Play services registers hardware sensors and writes the data types of the subscription. The sensors used are the Android step counter (type 19) and heart rate sensor (type 21). The same broker handles the subscriptions for location, distance and activity data types. | `GMS/defpackage/bcfl.java:72-299`; `GMS/com/google/android/gms/fitness/sensors/local/LocalSensorAdapter$ConvertingListener.java:115-120`; broker `GMS/com/google/android/gms/fitness/service/recording/FitRecordingBroker.java:7` |
| Recording started at sync | The sync task service of the fitness code starts the recording broker, if the flag `init_wearable_recording_on_sync` is on (default true). | `GMS/com/google/android/gms/fitness/service/sync/SyncGcmTaskChimeraService.java:382`, `GMS/defpackage/bcql.java:904-909`, `GMS/defpackage/bcnk.java:45-49`, `GMS/defpackage/exdl.java:83-85` |
| Fitness code and WHS | The fitness code does not use WHS. The only WHS client of the base Play services is the exercise client of the health tracking API. | `GMS/defpackage/lfl.java:11` used only by `GMS/defpackage/bfip.java:15-21`; `GMS/defpackage/bfcy.java:11`, `GMS/defpackage/bfke.java:22` |
| Health tracking module | Play services has a health tracking module with its own Room database (section 2.4). Its persistent services are Chimera services whose code is not in the base APK. | `GMS/com/google/android/gms/health/tracking/passive/init/PassivePersistentChimeraService.java:13-14`, `GMS/com/google/android/gms/health/tracking/passive/init/PassiveModuleInitIntentOperation.java:43-46`; `analysis/health/notes.txt` lines 14-18 |
| Live exercise events | The "session sync" manager of Play services converts the exercise metrics it receives (inferred: WHS exercise updates, the module is a named WHS client) into `MetricUpdate` events with ids 1 to 25 and sends them to connected devices and as data items. The watch listens on the path prefix `/android/health/tracking` and advertises `SESSION_SYNC_CAPABILITY`. | `GMS/defpackage/bfdx.java:13-271`, `GMS/defpackage/bgwl.java:18`, `:756`, `HS/defpackage/bkd.java:20`; `D:1197`, `D:1505` |
| Samsung Health | Samsung Health, Health Platform and Health Services hold no reference to `com.google.android.gms.fitness`. | search over `SH/`, `HP/`, `HS/`: 0 file each |

The mapping of the `MetricUpdate` ids to metric names was not read. Whether the session sync path also
writes the fitness store was not read.

### 7.3 What the fitness store holds on this watch

Read from the watch on 2026-11-29 at 16:40, while the OpenBridge session was up:
`adb shell dumpsys activity service com.google.android.gms`, section `FitRecordingBroker`
(`captures/2026-11-29_health-sync/watch-gms-services-1640.txt`, alias `G`). The reading and the code that
blocks the sync are in [google-fitness-sync.md](google-fitness-sync.md) section 7.

| Fact | Evidence |
| --- | --- |
| One account in the store, `none`. | `G:404`, `Begin dump for account none`, the only such line |
| One recording: `com.google.step_count.cumulative` from the Samsung Step Counter, subscribed by Play services itself (`AppSubscription{package=com.google.android.gms, ... type=LOCAL_AND_SERVER}`). | `G:409-411`, `G:437` |
| One data source with data, from 2026-11-19 to the dump. No session. | `G:482-483`, `G:485` |
| The store never synced. | `G:443`, `G:449` |
| The other data types of the registry have no subscriber and no data source on this watch. | the same section: one listener registration, one data source |

## 8. Counts

Rows of the inventory (sections 3.1 to 3.9 and section 4), counted by door:

| Door | Rows |
| --- | --- |
| door 1 | 0. The store holds step count under the account `none`, which the sync ignores (section 7.3). |
| door 2 | 59 |
| none known | 32 (the 26 of the first count and the 6 of the Google fitness store) |
| total | 91 |

## 9. Not placed or not read

1. Sleep stage codes 40001 to 40004: the names of the stages were not found. Inferred: awake, light,
   deep, REM.
2. Sleep bins of heart rate, SpO2 and respiration (row D7): the classes exist, the table that holds them
   was not found.
3. `com.samsung.shealth.sleep_data` and `com.samsung.shealth.sleep_snoring`: tables exist, no writer in
   the watch app was found by the data type literal.
4. `com.samsung.wear.skin_temperature.session_stats`: table exists, no writer found.
5. Steps during a workout (row G28): WHS tracks them, no column of the exercise table was matched.
6. The content of these BLOBs was not read: `com.samsung.shealth.sleep_data.sleep_status`,
   `com.samsung.shealth.sleep_raw_data.data`, `com.samsung.shealth.vascular_load_raw_data.data`,
   `com.samsung.shealth.exercise.recovery_heart_rate.heart_rate`, `com.samsung.shealth.stress.histogram.histogram`,
   `com.samsung.shealth.heart_health_score.insight`, `com.samsung.health.oxygen_saturation.raw.binning_data`,
   `com.samsung.wear.sleep.raw.data`.
7. The meaning of the Samsung-private WHS data types (ids 65537 to 65543 and 131073 to 131080).
8. The Samsung Health Monitor app: ECG, blood pressure, irregular rhythm and sleep records. Not
   decompiled.
9. The mapping of the session sync `MetricUpdate` ids of Play services to metric names
   (`GMS/defpackage/bfdx.java`).
10. The health tracking Chimera module of Play services: whether it registers with WHS and what it writes.
11. Units: no unit string was found in the Samsung Health code. Units in this document are inferred from
    column names and value ranges.
