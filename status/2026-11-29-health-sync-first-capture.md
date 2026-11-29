# First capture of Samsung Health's sync, 2026-11-29, 17:25 to 17:57

Five runs on the real watch, from the desktop worktree, branch `t3/watch-sport-metrics-sync`. The first two
have phone evidence only (the watch's wireless debugging was off): the health captures and the frame dumps
in `captures/2026-11-29_health-sync/`, and the Pixel's logcat. From 17:41 the watch was on ADB again and its
logcat is recorded (`watch-logcat-1736.log`). The fifth run delivered the data: 859 rows from 93 tables.
The cause of the four empty runs was in OpenBridge's transport, not in the sync: the channel protocol.

Protocol record: [samsung-health-sync.md](../docs/health/samsung-health-sync.md). Times are local.

## Result

| Question of the first capture | Answer |
| --- | --- |
| Which app key does the watch take? | The phone's Samsung Health (option B): the capability record under `com.sec.android.app.shealth` with the trust item. The watch's Samsung Health answered 2.8 s after the handshake. |
| Does the message path work both ways? | Yes. The watch's capability request and its sync messages arrive as RPCs from `com.samsung.android.wear.shealth`; our capability, answers and requests as `com.sec.android.app.shealth` are accepted: every one got its answer. |
| Does the data sync manager exist? | Yes: it answered `CHECK_STATUS` with `SUCCESS`, in 2.7 s the first time and 0.2 s the second. |
| Does a run start? | A run requested by the phone is accepted (`REQUEST_DATA` answered `SUCCESS`). |
| Do chunks arrive? | Runs 1 to 4: no. Run 5: yes, the first chunk of 712 KB over a channel, 859 rows, answered `SUCCESS`, the run closed with `SEND_SUCCESS`. See "Runs 3 and 4", "The cause" and "Run 5". |

## Run 1: build `efa3a2d8...`, installed 17:24:58, session up at 17:25:01

`health-20261129-172459.jsonl` (10 exchanges), `20261129-162501_rfcomm_s01.frames.csv`.

| Time | Direction | What |
| --- | --- | --- |
| 17:25:03.843 | watch | Capability request, 17908 bytes: `REQUEST_CAPABILITY`, SM-R960 Galaxy Watch6 Classic, health 7.1.4.001, protocol 4.51, `device_id` `73be8fe4`, `temp_device_id` `c0116f25627ba86b`, Bluetooth `AC:80:FB:B4:52:19`, `device_type` 10059, `device_category` 107, 38 keys in `tracker_feature`, and `request_data_manifest` with a duration and a query per data type |
| 17:25:03.895 | phone | Capability answer, 548 bytes |
| 17:25:04.110 | watch | `REQUEST` `MESSAGE` from `com.samsung.wear.app.shealth.wearableframework`, sequence 10002: `{"action":"wearing_status","is_body_detected":true,"message":"request","version":1000}` |
| 17:25:04.123 | watch | `REQUEST` `MESSAGE` from `com.samsung.tizengear.app.shealth.sport`, sequence 10001: `{"message":"Exercising_Status","status":"stopped","status_detail":"able_to_start","version":2000}` |
| 17:25:04.205 | watch | `REQUEST` `DATA` `REQUEST_DATA`, sequence 10003, `last_sync_time` 0: its own run, started at the connect |
| 17:25:04.225 | phone | `RESPONSE` `REQUEST_DATA` `SUCCESS` |
| 17:25:08.920 | phone | `CHECK_STATUS`, sequence 1, `last_sync_time` 0 |
| 17:25:11.607 | watch | `RESPONSE` `CHECK_STATUS` `SUCCESS` |
| 17:25:14.483, 17:25:24.165 | watch | `wearing_status` again, sequences 10005 and 10006, then nothing |

The run of the watch sent its `REQUEST_DATA` and no chunk. From the watch's code (`nf4.java:267-272`),
the chunk step sends nothing when the marking table is empty, and the table is filled only by a reset:
a request of the phone with `last_sync_time` 0 (`y38.java:876-912`). That reset came 4 s after the run
had started. A `CHECK_STATUS` resets the table and starts no run; only a `REQUEST_DATA` of the phone
starts one (`y38.java:1597-1607`). So build `8cebdb0a...` sends that request after the status answer.

## Run 2: build `8cebdb0a...`, installed 17:29:03, session up at 17:29:06

`health-20261129-172906.jsonl` (9 exchanges), `20261129-162906_rfcomm_s01.frames.csv`.

| Time | Direction | What |
| --- | --- | --- |
| 17:29:12.145 | phone | Capability as a request: the watch sent none, it kept ours from run 1. The probe of 5 s works. |
| 17:29:12.275 | watch | `REQUEST` `MESSAGE` from `com.samsung.wear.app.shealth.home` to `com.samsung.mobile.app.shealth.home`, sequence 10007: `{"version":1000,"action":"common_data_request","message":"request"}` |
| 17:29:12.446 | watch | Capability answer, 17909 bytes |
| 17:29:12.512 | phone | Capability answer |
| 17:29:12.654 | watch | `common_data_request` again, sequence 10008 |
| 17:29:17.533 | phone | `CHECK_STATUS`, sequence 1 |
| 17:29:17.738 | watch | `RESPONSE` `SUCCESS` |
| 17:29:17.772 | phone | `REQUEST_DATA`, sequence 2, `last_sync_time` 0 |
| 17:29:17.912 | watch | `RESPONSE` `SUCCESS` |
| until 17:31:46 | | Nothing. No `REQUEST_DATA` from the watch this time, no `SYNC_DATA`, no channel |

## Runs 3 and 4: build `4c101f9d...` at 17:42 and build `30180871...` at 17:51, with the watch's log

`watch-logcat-1736.log` from 17:41:48. The first build had the old channel code; the second answered
an open but still could not read the watch's frame. Both runs show the same on the watch:

| Time (run 3) | The watch |
| --- | --- |
| 17:42:21.9 | The capability of the phone arrives; `deviceConnected()`, `nodeConnected() but already connected`, then `onUpdate(), capability updated`: the marking table is stopped and started again |
| 17:42:27.3 | `CHECK_STATUS`: `mMobileLastSyncTime == 0, reset marking table.` `[HANDLE | RESET_MOBILE_DEVICE]`, `SUCCESS` |
| 17:42:27.45 | `REQUEST_DATA`: the same reset, `[REQUEST_DATA | RESPONSE SUCCESS]`, `onReceiveOtherNodeSyncRequest()`, `requestDataSync : MOBILE` |
| 17:42:27.5 to 28.66 | `[TICK1] queryData`: the marking table has 93 keys; the watch reads every table (heart rate 141 rows, steps 320, stress 111, workouts 19, and so on); `[TICK3] send data length : 948502` |
| 17:42:28.95 | `[W_MESSAGE][SEND][REQUEST] sequence:10012`, body 698012: too big for a message, so |
| 17:42:29.18 | `PERF_GMS openChannel() START` |
| 17:42:34.19 | `TimeoutException: Timed out waiting for Task`, `PERF_GMS openChannel failed`, `[GMS][SEND] Error, sequence:10012, Size : 710395`, `sync error`, `clearFlow()`, `RESULT RequestNumber = 2 result = FAIL` |

So the three candidates of the first two runs were all wrong: the reset had filled the marking table, the
flow manager started the run at once, and the chunk was built. The send failed because the chunk goes
through a channel, and the watch's `openChannel` waits for an answer that OpenBridge never sent.

## The cause: the channel protocol

Frame 626 of `20261129-165157_rfcomm_s01.frames.csv` is the watch's open: `RootMessage.channelRequest` with
`ChannelControlRequest{type 1, channelId, fromChannelOperator true, package, digest, path
/samsung_health/wearable_message/10012}`. OpenBridge answered nothing; five seconds later the watch sent the
open again and gave up.

Four differences between OpenBridge's channel code and the watch's Play services
(`docs/protocol/message-catalog.md` section 9.4):

1. `channelId` is a fixed64 on the wire, not a varint. OpenBridge's protobuf reader rejected the whole frame
   as undecodable, so its channel code never ran. This is why no reply of any kind went out.
2. A node answers an open with a control request of type 2. OpenBridge took 2 for a close and sent nothing.
3. Close is type 3.
4. The six first fields of the request envelope are required on a stock peer (the path may be empty but must
   be there); stock channel requests carry `generation` 0 and `priority` 1. OpenBridge left field 5 out, which
   the watch punishes by closing the link.

Fixed in `core/transport` (`Channels.kt`, `WearableConnection.kt`, `wearable.proto`). `WatchOpenReplayTest`
replays frame 626 and checks the answer. The frame dumps looked as if they ended early because
`tools/datalayer_trace.py` stopped at the first channel frame; it decodes channels now.

## Run 5: build `00398d61...`, installed 17:56:32, session up at 17:56:36

`health-20261129-175634.jsonl` (13 exchanges), `20261129-165636_rfcomm_s01.frames.csv`.

| Time | Direction | What |
| --- | --- | --- |
| 17:56:41.883 | phone | Capability as a request (the watch kept ours) |
| 17:56:42.259 | watch | Capability answer |
| 17:56:42.325 | phone | Capability answer |
| 17:56:47.350 | phone | `CHECK_STATUS`, sequence 1; answered at 17:56:47.854 |
| 17:56:47.894 | phone | `REQUEST_DATA`, sequence 2; answered at 17:56:48.058 |
| 17:56:48.9 to 49.2 | watch | The chunk is built: 949914 characters, 699604 compressed (its log) |
| frame 626 | watch | Channel open, `channelId` `0c158ea63418283f`, path `/samsung_health/wearable_message/10018` |
| frame 627 | phone | The answer to the open (type 2); the watch logs `openChannel() END` after 0.47 s |
| frames 628 to 705 | watch | 12 data packets, 64000 or 62976 bytes each, the last of 13143 with `finalMessage`; 712023 bytes in all |
| frames 634 to 708 | phone | One ack per packet, with the packet's request id, the last with `finalMessage` |
| 17:56:55.055 | phone | The channel is complete: `REQUEST` `SYNC_DATA`, sequence 10018, 95 elements in the body |
| 17:56:56.870 | phone | `RESPONSE` `SYNC_DATA` `SUCCESS`, sequence 10018 |
| 17:57:17.110 | watch | Receives it: `[D_SYNC][RECEIVE][RESPONSE] seqNo: 10018, SYNC_DATA, result : SUCCESS`, `[FINISH] isLastChunk : true, send complete`, `RESULT RequestNumber = 4 result = SUCCESS` |
| 17:57:17.474 | watch | `LOG_DATA`, sequence 10019, an empty `com.samsung.shealth.health_analytics` table |
| 17:57:17.511 | phone | `RESPONSE` `LOG_DATA` `SUCCESS` |

The 20 s between our answer and its receipt by the watch: the phone put it on the air at 17:56:57 (its
Bluetooth log shows the link leaving sniff mode for it), and the watch's Play services processed it at
17:57:17, ten seconds after the watch woke from dozing. That is the watch's scheduling, within its 120 s
limit.

## What arrived

The chunk: `device_info` with `is_last_chunk` true and `start_time` 0 to `end_time` 1795971407745, then 93
tables, 859 rows:

| Rows | Data type | Columns seen |
| --- | --- | --- |
| 321 | `com.samsung.shealth.tracker.pedometer_step_count` | `count`, `run_step`, `walk_step`, `distance` (m), `speed` (m/s), `calorie` (kcal), `duration` (ms), one row per minute; 2026-11-23 to 2026-11-29 |
| 141 | `com.samsung.shealth.tracker.heart_rate` | one row per hour: `heart_rate`, `min`, `max`, `heart_beat_count`, `binning_data` with one-minute samples `heart_rate`, `heart_rate_min`, `heart_rate_max`; 2026-11-03 to 2026-11-29 |
| 111 | `com.samsung.shealth.stress` | one row per hour: `score`, `min`, `max`, `binning_data` with one-minute `score`, `score_max`, `score_min`, `flag`, `level` |
| 66 | `com.samsung.health.movement` | |
| 19 | `com.samsung.shealth.exercise` | `exercise_type` (1001 and 11007 seen), `calorie`, `duration`, `min_heart_rate`, `max_heart_rate`, `mean_heart_rate`, `live_data` (gzip) |
| 18 | `com.samsung.health.floors_climbed` | `floor`, `raw_data` |
| 10 | `com.samsung.health.hrv` | `binning_data` with `sdnn`, `rmssd` every 30 s |
| 4 | `com.samsung.shealth.alerted_stress` | |
| 2 | `com.samsung.health.weight`; `com.samsung.shealth.stress.histogram`; `com.samsung.shealth.tracker.pedometer_recommendation` | |
| 1 | `com.samsung.shealth.sleep`; `com.samsung.shealth.sleep_raw_data`; `com.samsung.shealth.tracker.oxygen_saturation` (`spo2`, `min`, `max`, `binning`); `com.samsung.health.oxygen_saturation.raw`; `com.samsung.health.respiratory_rate` (`average`, `binning_data`); `com.samsung.health.skin_temperature` (`temperature`, `min`, `max`, `binning_data`); `com.samsung.health.height` | |
| 58, 16, 16, 10, 8, 3, 44 | `preferences`, `user_profile`, `service_preferences`, `best_records`, `device_profile`, `goal_type`, `badge` | settings and profile, not measurements |
| 1 | `deleted_data` | |

The other 62 tables came empty. Every time is epoch milliseconds; `time_offset` is the zone offset in
milliseconds. The blobs (`binning_data`, `binning`, `raw_data`, `live_data`) are gzip over Base64, as the
phone's capability asked; `python3 tools/health_trace.py <capture> --body --blobs` inflates them.

## What was open at 17:35

The first two runs were written up at 17:35 without the watch's log. The candidates below are the ones the
log of runs 3 and 4 then ruled out; they are kept for the record.

## Messages of other modules, not answered

Three modules of the watch's Samsung Health speak on the same path once the node is connected. Each
sends to its own counterpart on the phone. All are left alone by OpenBridge, which answers the three
actions of the data sync only.

| From | To | Body | Seen |
| --- | --- | --- | --- |
| `com.samsung.wear.app.shealth.wearableframework` | `com.samsung.android.app.shealth.wearableframework` | `{"action":"wearing_status","is_body_detected":true,"message":"request","version":1000}` | three times, 10 s apart, in run 1 only |
| `com.samsung.tizengear.app.shealth.sport` | `com.samsung.mobile.app.shealth.sport` | `{"message":"Exercising_Status","status":"stopped","status_detail":"able_to_start","version":2000}` | once |
| `com.samsung.wear.app.shealth.home` | `com.samsung.mobile.app.shealth.home` | `{"version":1000,"action":"common_data_request","message":"request"}` | twice in run 2 |

Only the data sync sends to the address the phone named in its capability. These three use fixed
addresses, whatever the phone's capability says. Their `destination_node` is
`com.sec.android.app.shealth`, the watch's default provider.
