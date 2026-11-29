# First capture of Samsung Health's sync, 2026-11-29 17:25 and 17:29

Two runs on the real watch, from the desktop worktree, branch `t3/watch-sport-metrics-sync`. The watch
was not attached over ADB (its wireless debugging went off at about 17:21), so all evidence is from the
phone: the health captures and the frame dumps in `captures/2026-11-29_health-sync/`, and the Pixel's
logcat (`pixel-logcat-1725.log`, no crash, nothing from the app itself).

Protocol record: [samsung-health-sync.md](../docs/health/samsung-health-sync.md). Times are local.

## Result

| Question of the first capture | Answer |
| --- | --- |
| Which app key does the watch take? | The phone's Samsung Health (option B): the capability record under `com.sec.android.app.shealth` with the trust item. The watch's Samsung Health answered 2.8 s after the handshake. |
| Does the message path work both ways? | Yes. The watch's capability request and its sync messages arrive as RPCs from `com.samsung.android.wear.shealth`; our capability, answers and requests as `com.sec.android.app.shealth` are accepted: every one got its answer. |
| Does the data sync manager exist? | Yes: it answered `CHECK_STATUS` with `SUCCESS`, in 2.7 s the first time and 0.2 s the second. |
| Does a run start? | A run requested by the phone is accepted (`REQUEST_DATA` answered `SUCCESS`). |
| Do chunks arrive? | No. No `SYNC_DATA`, no channel, in the 150 s after the request. Open, see below. |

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

## What is open

Why the accepted run sends no chunk. The candidates, from the code:

1. The marking table is still empty when the chunk step reads it (`[TICK2 | QUERY START] [ERROR]
   manifest list error`, `nf4.java:267-272`). The reset job of the table is the coroutine `qs`, which
   did not decompile.
2. The flow manager of the watch (`ge2`) still counts the run of the connect as in progress. A request
   of the phone then waits (`Mobile is still processing` or `Wearable is still processing`,
   `ge2.java:38-59`) until a watchdog of 120 s clears it, and that watchdog runs only when the next
   request arrives (`ge2.java:250-275`). In run 2 the watch's own run did not even send its
   `REQUEST_DATA`, which points here.
3. The chunk step runs and waits on something else. Its job is the coroutine `ws`, which did not
   decompile either.

The watch's logcat settles it. The tags to read, in the order the lines should appear:
`SHW - WLOG_DataSyncManager` (`onChange(). connected`, `DataSyncManager init()`, `processRequest()`,
`Wearable is still processing`, `processMobileRequest()`), `SHW - WLOG_DataMarkingTable`
(`resetMobileDevice()`, `resetTimeEachManifest()`, `list size`), `SHW - WLOG_DataSyncHelper`
(`[TICK2 | QUERY START]`, `[TICK3] send data length`), `SHW - WLOG_ProcessSyncRequest` (`[STEP]`).

The watch needs its Wi-Fi on and wireless debugging on for that; at 17:21 its debugging port refused
connections (`adb connect 192.168.1.120:38165`).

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
