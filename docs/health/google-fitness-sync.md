# Google fitness sync from the watch to its phone

Recorded 2026-11-29 by a research pass over the watch's Play services (GmsCore-base.apk, version
26.45.31) and the saved captures. No message of this protocol was ever captured: both stock phones had
the receive capability off when recorded (payload `d`, section 1.1). Every statement about message
contents comes from decompiled code. Nothing here is verified on the wire. Raw extracts:
`analysis/health/notes.txt`.

Aliases used in the evidence column:

| Alias | Meaning |
| --- | --- |
| `S` | `analysis/watch/jadx/GmsCore-full/sources` (watch's Play services, jadx output) |
| `M` | `aapt2 dump xmltree` of the same APK, line numbers in the dump (extract in notes, part B) |
| `H` | `captures/2026-11-27_stock-transfer/hci.log`, Galaxy S21 as phone, decoded with `tools/datalayer_trace.py --time-offset -1`; numbers are packet numbers |
| `N` | `captures/2026-11-29_notification-bridge/20261129-004550_rfcomm_s01.frames.csv`, OpenBridge as phone |
| `W` | `captures/2026-11-28_watch-stuck/watch-wearable-service-connected.txt`, the watch's WearableService dump |
| `P` | `captures/2026-11-21_google-user-reference/dumpsys-wearable.txt`, Pixel 10a with stock Play services |

Class names are obfuscated (`defpackage` package). The letter names are exact as decompiled.

## Summary

1. The watch's Play services pushes its fitness store to the phone node that advertises
   `com.google.android.gms.fitness.service.wearable.RECEIVE_WEAR_DATA_CAPABILITY`, with messages on paths
   under `/WearablesSync/`.
2. The record is a data item under `/capabilities/com.google.android.gms/38918a453d07199354f8b19af05ec6562ced5788/`
   with payload `s`. The phone must not advertise `com.google.android.gms.fitness.service.wearable.FIT_MOBILE_APP_NOT_INSTALLED_CAPABILITY`,
   because the watch syncs to such a node only while charging.
3. A Google account must be signed in on the watch. Its name is the last segment of every path. The phone
   needs no account.
4. Transport is MessageClient only: an Rpc `Request` with `rawData`, one protobuf per message. There is no
   channel and no data item for the data. The watch sends a request, the phone answers on a path that repeats
   the request id.
5. Data travels in `/WearablesSync/DataPoint/<account>` as a list of changes. Each change carries a data
   point (end and start in nanoseconds, a typed value) and a change id. The phone answers with an Ack that
   lists the ids it accepted.
6. The watch sends every change of every data source in its store, minus small blacklists. The registry
   it can use holds steps, distance, calories, heart rate, oxygen saturation, respiratory rate, sleep
   segments and activity segments, and exercise sessions travel as sessions.
7. What Health Services records on this watch is not on disk and was never captured. The registry has no
   data type for floors.
8. On a stock phone, Play services stores the received points in its own fitness store. The write into
   Health Connect is not in the code on disk. Inferred: Play services does it with its system privilege.
9. For OpenBridge: advertise the capability, answer nine request paths with minimal protobuf, decode
   `DataPoint` and `SessionList`, insert into Health Connect as Steps, Distance, energy, HeartRate,
   OxygenSaturation, RespiratoryRate, SleepSession and ExerciseSession records.
10. Sleep stages, stress, SpO2 trends and the energy score of Samsung Health do not use this path. The
    watch's Samsung Health app advertises `samsung_health_wearable_interaction_protocol` and talks to the
    phone's Samsung Health plugin. Neither app is on disk.

State of 2026-11-29 (section 7): points 6 and 9 describe what the protocol can carry, not what this watch
holds. Its fitness store has one data type (step count) under the account `none`, which the sync ignores,
so this path carries nothing on the user's watch. H1 to H3 of the plan are parked. The metrics the user
sees in Samsung Health leave the watch on door 2 only.

## 1. What the watch needs from the phone

### 1.1 The capability records

| Fact | Evidence |
| --- | --- |
| The watch looks for nodes that advertise `com.google.android.gms.fitness.service.wearable.RECEIVE_WEAR_DATA_CAPABILITY`. | `S/defpackage/bcxd.java:18` |
| The record's owner is package `com.google.android.gms`, signature digest `38918a453d07199354f8b19af05ec6562ced5788` (Play services' certificate). | `packageName` and `signatureDigest` fields of packets 2208 and 2209 in `H`, and 1949 and 1951 |
| Path of the record: `wear://<node>/capabilities/com.google.android.gms/38918a453d07199354f8b19af05ec6562ced5788/com.google.android.gms.fitness.service.wearable.RECEIVE_WEAR_DATA_CAPABILITY`. | same packets |
| A capability record is a `SetDataItem` with payload `s` (present) or `d` (absent). | `docs/samsung/companion-identity.md` section 2 |
| Both stock phones published `d` for this capability when captured. The S21 wrote it at connection time (seq 346, lastModified 2026-11-27T17:43:04Z). The old Pixel's record (seq 5130, written 2026-10-01) was replayed by the watch. | packets 2208 and 1949 in `H`; `P` lines 663-674 show `- ...RECEIVE_WEAR_DATA_CAPABILITY` for the Pixel's local node |
| The watch itself does not advertise it. | `W` lines 1000-1006: GMS app, local node, five capabilities, none from fitness |
| A second capability, `com.google.android.gms.fitness.service.wearable.FIT_MOBILE_APP_NOT_INSTALLED_CAPABILITY`. Its name says it marks a phone without the Fit app. When the watch is not charging, nodes that advertise it are removed from the candidates. When the watch is charging they stay. | `S/defpackage/bcxd.java:22-24`; "charging" is `bbvt.c`: battery status 2 or 5 or plugged, `S/defpackage/bbvt.java:27-31` |
| Both stock phones published `d` for that one too. | packets 2209 and 1951 in `H` |

OpenBridge must send the first record with payload `s` and must not send the second one (or send it with `d`).

### 1.2 Is a Google account required?

| Fact | Evidence |
| --- | --- |
| Yes, on the watch. The sync runs per account name. An account named `none` or `local_no_account` is skipped with result `IGNORED`. | `S/com/google/android/gms/fitness/service/sync/SyncGcmTaskChimeraService.java:276-290`; `S/defpackage/bbvu.java:7` |
| The triggers drop those two names from the account set. | `S/defpackage/bcnd.java:14-19` |
| The account name is the last path segment of every request, copied by the phone from the path. The phone has no account of its own in this protocol. | `S/defpackage/bcwk.java:24-43` (paths end in `/`), `S/defpackage/bcvt.java:24` (`requestPath + account`), `S/defpackage/bcwz.java:650-652` (split) |
| Inferred, not required: the stock phone also publishes a data item at `/fitness/WearableAccountManager/all_accounts` with the scopes of each account. The watch reads it when a node connects and stores it, and accepts an account when the host published scopes for it or the watch's own account service knows it. | `S/defpackage/bbuq.java:205-212`, `131-151`, `124-126` |

### 1.3 Is a handshake or a first message from the phone needed?

No. In this protocol every message is a request from the watch and a response from the phone. The path
table pairs each request path with a response path (`S/defpackage/bcwk.java:24-43`). The client that sends
the requests is `bcwj` (`S/defpackage/bcwj.java:21-30`, send through `bcvt.w`). The listener that answers is
`bcwz.gp` (`S/defpackage/bcwz.java:717-823`), registered by `WearableSyncMessageService` for messages whose
path starts with `/WearablesSync/` (`M` lines 2281-2297). No code on the phone side sends first. The only
exception is an optional poke, a data item at `/fitness/WearableSync/sync_request` that the phone can write
(section 5, step 2).

What makes the watch start a run:

| Trigger | Evidence |
| --- | --- |
| A nearby node connects (`NODE_CHANGED`, `isNearby` true): one sync per account with source `PEER_CONNECTED`, if the flag `enable_event_driven_sync` is on (default true). | `S/com/google/android/gms/fitness/service/wearable/WearableSyncConnectionChimeraService.java:19-27`; `S/defpackage/bcvu.java:21-26`; `S/defpackage/bcuz.java:77-90`; `S/defpackage/exdl.java:65` |
| A periodic task `FitGcmTask_PeriodicSync_<account>` registered when the wearable sync service starts. | `S/defpackage/bcuz.java:55`, `58-75`; `WearableSyncChimeraService.java:58-61`; `M` lines 2263-2271 |
| Local writes through the Fitness API (history insert, recording subscription, session insert) and Play services init call `bcvu.b`, which schedules a periodic sync. | callers of `bcvu.b`: `S/defpackage/bcpk.java:241-337`, `S/defpackage/bcok.java:350`, `S/com/google/android/gms/fitness/service/init/PersistentInitIntentOperation.java:32` |
| The data item `/fitness/WearableSync/sync_request` changes: one sync per account named in it, or for all accounts. | `S/com/google/android/gms/fitness/service/wearable/WearableSyncConfigChimeraService.java:26-49`; written by `StartWearableSyncIntentOperation.java:28-50` (keys `request_time` long, `request_source` int, `request_account` string) |
| A run does nothing when the store has nothing unsynced, or when the last run is less than `wearable_phone_min_sync_interval_secs` (default 60) old. | `S/defpackage/bcql.java:668-672`, `S/defpackage/bcnd.java:23-48` |

### 1.4 How it picks the node

| Fact | Evidence |
| --- | --- |
| It asks the Wearable Capability API for the nodes of the receive capability with filter `1`. | `S/defpackage/bcxd.java:35-38`; `1` is `FILTER_REACHABLE` in `repos/GmsCore-wearos/play-services-wearable/src/main/java/com/google/android/gms/wearable/CapabilityApi.java:75` |
| It keeps only nearby nodes (`NodeParcelable.d`, printed as `isNearby`). An empty set means no server. | `S/defpackage/bcxd.java:25-32`; `S/com/google/android/gms/wearable/internal/NodeParcelable.java:37`; `S/defpackage/bcni.java:151-155` ("No network") |
| It takes the first node of the set and reports `bbdx.BT_CONNECTIVITY`. | `S/defpackage/bcqj.java:18-26` |
| The phone is used as the sync server when the flag `wearable_paired_with_android_sync_server` is false (default false). When `paired_device_os_type` is 2, the flag `wearable_paired_with_ios_sync_server` (default true) is used instead, and the data goes to Google's server. Server values of these flags are unknown. | `S/defpackage/bbxe.java:61-78`; `S/defpackage/exdl.java:75-80`; `SyncGcmTaskChimeraService.java:285` |
| The client for that node is created unless the account is `none` or the flag above is on. | `S/defpackage/bcbn.java:433-438` |

## 2. Transport and format

### 2.1 Transport

| Fact | Evidence |
| --- | --- |
| MessageClient only. The client sends with `dclz.e(nodeId, path, bytes)`. | `S/defpackage/bcvt.java:23-25`; `S/defpackage/dclz.java:93`; `S/defpackage/bcbm.java:18-20` |
| No ChannelClient and no data item carries health data. Data items carry only the capability records, `/fitness/WearableAccountManager/all_accounts` and `/fitness/WearableSync/sync_request`. | `bcwj` and `bcwz` use `dclz.e` and the capability lookup only; `S/defpackage/bbuq.java:211` |
| On this data layer the message is an Rpc `Request` with `path`, `rawData`, `requestId`, `packageName`, `signatureDigest`, `sourceNodeId`, `targetNodeId`. The watch sends as `com.google.android.gms`. | `core/transport/src/main/kotlin/org/openbridge/transport/WearableConnection.kt:155-170` (OpenBridge's own `Request`); `H` shows stock messages as `rpc #<id> <path> ... pkg=com.google.android.gms` |
| Each request waits `fitness_client_timeout_secs` (default 20) for its response. A response that arrives before its request is registered is kept 30 s. | `S/defpackage/exdl.java:210`; `.get(exdj.d(), TimeUnit.SECONDS)` in `bcun.java:46`, `bcuf.java:115`, `bcuw.java:51`, `bcua.java:90`; `S/defpackage/bcxc.java:33-51` |

### 2.2 Paths

From `S/defpackage/bcwk.java:24-43`. `<account>` is the watch's account name. `<requestId>` is the
`requestId` of the Rpc that carried the request (`S/defpackage/bcwz.java:725-728`, `788-795`). The phone
sends the response to the node that sent the request (`messageEventParcelable.d`, `bcwz.java:794`).

| Request (watch to phone) | Payload | Response (phone to watch) | Payload |
| --- | --- | --- | --- |
| `/WearablesSync/DataPoint/<account>` | `eqqp` | `/WearablesSync/Ack/<requestId>/<account>` | `eqsv` |
| `/WearablesSync/SessionList/<account>` | `eqsj` | `/WearablesSync/Ack/<requestId>/<account>` | `eqsv` |
| `/WearablesSync/DataSources/<account>` | `eqsn` | `/WearablesSync/DataSourcesChangeSet/<requestId>/<account>` | `eqso` |
| `/WearablesSync/GetDataSources/<account>` | `eqre` | `/WearablesSync/DataSourcesResponse/<requestId>/<account>` | `eqrf` |
| `/WearablesSync/GetChangeLogs/<account>` | `eqsl` | `/WearablesSync/ChangeLogs/<requestId>/<account>` | `eqsm` |
| `/WearablesSync/ListChanges/<account>` | `eqrv` | `/WearablesSync/DataPointsChangeSet/<requestId>/<account>` | `eqrw` |
| `/WearablesSync/GetDataPoints/<account>` | `eque` | `/WearablesSync/DataPointsChangeSet/<requestId>/<account>` | `eqrw` |
| `/WearablesSync/GetSessions/<account>` | `equh` | `/WearablesSync/SessionsChangeSet/<requestId>/<account>` | `equi` |
| `/WearablesSync/GetFitAccountDeletionStatus/<account>` | `eqrr` (empty) | `/WearablesSync/FitAccountDeletionStatus/<requestId>/<account>` | `eqrs` |
| `/WearablesSync/Subscriptions/<account>` | `equb` | none | |

Four more paths are listed and ignored by this listener: `/WearablesSync/HealthStats/`,
`/WearablesSync/UploadBatchData/`, `/WearablesSync/UploadBatchResponseData/`, `/WearablesSync/ForceWearableSync/`
(`bcwk.java:41`, `bcwz.java:729`). Their sender was not found.

The phone-side listener splits a path with `substring(15).split("/", 3)`: for a request the parts are
`<name>, <account>`, for a response `<name>, <requestId>, <account>` (`bcwz.java:650-652`, `723-728`).

### 2.3 Order of messages in one run

From `S/defpackage/bcva.java:29-124` (the runner for a non-network server) and `S/defpackage/bcql.java:911-942`.

1. `bcun.f`: data source upsert through `/WearablesSync/DataSources/`, only when the flag
   `use_mutations_api_for_data_sources` is on (default false, `exdl.java:100`). Off by default.
2. `bcuf.b`: upload of recent changes in batches to `/WearablesSync/DataPoint/`, each batch followed by an
   Ack (`S/defpackage/bcuf.java:57-139`, `210-257`).
3. For each data source the watch's apps subscribed to: `/WearablesSync/ListChanges/` (`bcva.java:47-111`,
   `bcua.java:164-186`).
4. `/WearablesSync/GetChangeLogs/` pages until `hasMore` is false, when `down_sync_enabled` is on (default true)
   (`bcua.java:78-162`; `exdl.java:55`).
5. `bcuf.a`: extra upload while charging with at least 70% battery (`bcuf.java:185-208`).
6. `bcuw.f`: upload of session changes to `/WearablesSync/SessionList/`, then `/WearablesSync/GetSessions/`
   pages (`bcuw.java:48-85`, `189-300`).
7. `/WearablesSync/Subscriptions/` at most once a day (`bcux.a` = 86400000 ms) and only on the wearable path
   (`bcql.java:927-942`).

The direction that matters for OpenBridge is step 2 and step 6: the watch is the sender of the data.

### 2.4 Payload format

Every payload is one protobuf message (protobuf-javalite, `GeneratedMessageLite`). The watch encodes with
builders in `bcwj` and `enig.s()` (`toByteArray`); the phone decodes with `engv.K(default, bytes, registry)`
(`bcwz.java:737-778`). The field numbers, wire types and nested types below were decoded from the schema
strings in the classes (`hd(2)` of each class). The decoder and the raw strings are in notes part F. The
field names in the wire messages are obfuscated (`c`, `d`, ...); the names in the first column come from the
code that uses them.

```protobuf
// Watch to phone.
message eqqp { repeated eqqn changes = 1; }              // /WearablesSync/DataPoint/
message eqqn {                                           // one change of the watch's store
  optional bool   deleted      = 1;                      // bcsg: the deleted flag of the stored change
  optional string data_source  = 2;                      // stream name, looked up by the phone (bcwz.java:64)
  optional eqpi   data_point   = 3;
  optional int64  change_id    = 4;                      // the id the phone returns in the Ack (bcew.c)
  optional int32  h            = 5;                      // not read
  optional int64  change_time_ms = 6;                    // bcsg: set from the stored change; the phone echoes the largest as the next token (bcwz.java:365)
  optional int32  change_type  = 7;                      // eqqq: 0, 1, 2 valid for the phone; 3 marks a purge, see 3.2
  optional eqrk   time_range   = 8;                      // with change_type 3
  repeated string data_types   = 9;                      // with change_type 3
}
message eqpi {                                           // a data point
  optional int64  end_nanos     = 1;                     // bcsj: goes to the local end time
  optional int64  start_nanos   = 2;                     // bcsj: goes to the local start time
  optional string origin_source = 4;                     // bbsl.java:25: the original data source
  optional eqqc   value         = 5;
  optional int64  raw_nanos     = 6;                     // bcwf: "raw"
  optional int64  modified_nanos= 7;                     // bcwf: "mod"
}
message eqqc {                                           // one value, one field set
  optional int32               int      = 1;
  optional double              fp       = 2;             // holds float and double fields
  optional string              string   = 3;
  optional map<string, eqpy>   map      = 4;  message eqpy { optional double value = 1; }
  repeated int32               int_list = 5;
  repeated float               fp_list  = 6;
  optional bytes               blob     = 7;
}
message eqrk { optional int64 from = 1; optional int64 to = 2; }   // bcwz.java:102-109, ms
message eqsj { repeated eqsh session_changes = 1; }      // /WearablesSync/SessionList/
message eqsh {                                           // one change of a session
  // fields 1 and 2 form a oneof, kept in Java field d with the case in c
  optional string session_id = 1;                        // delete the session with this identifier (bcwz.java:292-301)
  optional equj   session    = 2;                        // insert or update (bcwz.java:285-291)
  optional string e          = 3;                        // not read
  optional int64  change_id  = 4;                        // the id the phone returns in the Ack (bcex.b)
  optional equj   previous   = 5;                        // inferred: the session before the change
  optional int64  time       = 7;                        // not read
}
message equj {                                           // a session (bcah.java:65-71)
  optional string identifier  = 1;
  optional string name        = 2;
  optional string description = 3;
  optional int64  start_ms    = 4;
  optional int64  end_ms      = 5;                       // 0 or less: still active (bcah.java:77-79)
  optional eqph   application = 9;                       // .package = field 1
  optional int32  activity    = 10;                      // code into eqot (bcah.java:50-52)
  optional int64  active_ms   = 11;                      // printed as "active"
}
message eqph { optional string package = 1; optional string details = 3; repeated int64 versions = 4; optional string name = 5; }  // names inferred
message eqsn { optional int64 time_ms = 2; optional eqrb data_sources = 3; optional string page_token = 5; }   // /WearablesSync/DataSources/
message eqre { optional eqrc names = 2; }  message eqrc { repeated string names = 1; }                    // /WearablesSync/GetDataSources/
message eqsl { optional string page_token = 2; }                                                        // /WearablesSync/GetChangeLogs/
message eqrv { optional string data_source = 2; optional string page_token = 3; }                        // /WearablesSync/ListChanges/
message eque { optional string data_source = 2; optional string range = 3; }   // "<startMs>-<endMs>" (bcwj.java:133-149)
message equh { optional string c = 2; optional bool d = 5; optional string page_token = 6; }   // /WearablesSync/GetSessions/; the token is field 6 (bcwj.java:180-186)
message eqrr {}                                                                                          // /WearablesSync/GetFitAccountDeletionStatus/
message equb { repeated equa subscriptions = 1; }                                                       // /WearablesSync/Subscriptions/
message equa { optional eqpm data_source = 1; optional eqpp data_type = 2; optional int64 rate = 3; optional int32 accuracy = 4; }

// Phone to watch.
message eqsv { repeated int64 accepted = 1; repeated int64 rejected = 2; optional int32 request_id = 3; }  // the Ack
message eqso { repeated eqqz list_1 = 1; repeated eqqz list_2 = 2; repeated eqri failed = 3; optional string page_token = 4; }
// eqqz: field 1 `c` (string) names a data source to purge, field 4 `d` (string) one to delete, field 2 `e` carries one to upsert on the watch (bcun.java:135-196)
message eqrf { optional eqrb data_sources = 1; }
message eqsm { repeated eqqn changes = 1; optional string page_token = 2; optional bool has_more = 3; optional int64 overlap_start_ms = 4; }
message eqrw { repeated eqpi upsert = 1; repeated eqpi delete = 2; optional string page_token = 3;
               repeated eqqa ranges = 4; optional eqpm data_source = 5; optional bool has_more = 6; }
message eqqa { optional eqpz from = 1; optional eqpz to = 2; }  message eqpz { optional int64 millis = 1; }
message equi { repeated equj upsert = 1; repeated equj delete = 2; optional string page_token = 3; }
message eqrs { optional int32 status = 1; }   // eqro: 0 (not deleted) and 1 (deleted) are valid, bcwz.java:664-688

// Shared.
message eqpm {                                           // a data source
  optional string name        = 1;                       // stream name: <r|d|c|v>:<type>:<package or gms>:<model>-<uid>:<suffix> (bbzx.java:104-140)
  optional string d           = 4;                       // not read
  optional string suffix      = 5;                       // last part of the name; holds "<-..." and "agg_from_..." (bbia.java:21)
  optional eqpl   stream_type = 6;                       // RAW 0, DERIVED 1, CLEANED 2, CONVERTED 3
  optional eqpp   data_type   = 7;
  optional eqpx   device      = 8;
  optional eqph   application = 9;
}
message eqpp { optional string name = 1; repeated eqps fields = 2; }   // a data type
message eqps { optional string name = 1; optional int32 format = 3; optional bool optional = 4; }
message eqpx { optional string uid = 1; optional eqpv type = 2; optional string e = 3; optional string model = 4;
                optional string g = 5; optional eqpt h = 6; }   // uid and model from bbzx.java:129-138, the rest not read
// eqpv: UNKNOWN 0, PHONE 1, TABLET 2, WATCH 3, CHEST_STRAP 4, SCALE 5, HEAD_MOUNTED 6, SMART_DISPLAY 7
```

Wire types: `int32`, `int64`, `bool` and the enums are varints; `double` is fixed64; `float` is fixed32;
`string`, `bytes`, messages and maps are length-delimited. All repeated scalars here are unpacked
(`eqsv.accepted` is `repeated int64`, encoded one tag per value). Evidence: `S/defpackage/enij.java:3046-3460`
(writer switch), notes part F.

## 3. The data

### 3.1 What is carried

The watch uploads every change of every data source in its fitness store except:

| Excluded | Evidence |
| --- | --- |
| Data types in `wear_to_phone_blacklisted_datatypes`: only `com.google.android.apps.fitness.autodetect.event`. | `S/defpackage/exdr.java:14`; used by `bcuf.java:58-74` through `bbxj.a` |
| Data sources whose name matches `upload_sync_data_source_blacklist_pattern` (default: the Fit app's derived location stream). | `S/defpackage/exdl.java:45`; `S/defpackage/bcuz.java:28-52` |
| Data sources whose name matches `background_data_source_pattern` or `non_background_data_source_pattern` (both empty by default). | `S/defpackage/excg.java:25`, `45`; `S/defpackage/bcuf.java:31-55`, `230` |
| Data of "local only applications" (default `com.nianticlabs.pokemongo`): marked local when stored, and such subscriptions are not registered. | `S/defpackage/exdl.java:30`; `S/defpackage/bcos.java:76-80`; `S/defpackage/bcfl.java:192` |
| The aggregates GMS derives (`agg_from_` names owned by GMS): skipped as sync sources. | `S/defpackage/bbia.java:20-22`; `bcuz.g` (`bcuz.java:101-115`), `bcun.java:69` |

The data types the store knows, with their fields (`S/defpackage/eqpa.java:178-` and `eqow.java:131-`, full
list in notes part E):

| Data type | Fields (format) | Health relevance |
| --- | --- | --- |
| `com.google.step_count.delta` | `steps` (int32) | steps |
| `com.google.distance.delta` | `distance` (float) | distance |
| `com.google.calories.expended`, `com.google.calories.bmr` | `calories` (float) | energy |
| `com.google.heart_rate.bpm` | `bpm` (float) | heart rate |
| `com.google.oxygen_saturation` | `oxygen_saturation` (float), `supplemental_oxygen_flow_rate` (float), three optional int32 | oxygen saturation |
| `com.google.respiratory_rate` | `respiratory_rate` (float) | respiratory rate |
| `com.google.sleep.segment` | `sleep_segment_type` (int32) | sleep |
| `com.google.activity.segment` | `activity` (int32, code of `eqot`) | activity |
| `com.google.activity.exercise` | `exercise` (string), `repetitions`, `duration`, `resistance_type`, `resistance` | exercise |
| `com.google.internal.heart_rate_variability` | one field of format 7, message `google.android.fitness.HeartRateVariability` | HRV, schema not on disk |
| `com.google.internal.stress_score`, `com.google.internal.daily_sleep`, `com.google.internal.skin_temperature`, `com.google.internal.time_in_sleep_stages` and more | message fields | internal |

No data type for floors is in this registry (search for `floor` over `S`: no hit). Floors would have to
come from `com.google.internal.altitude_sample` and be computed by the receiver. Inferred.

Activity codes (`S/defpackage/eqot.java:7`, index is the code): `0 in_vehicle`, `1 biking`, `2 on_foot`,
`3 still`, `4 unknown`, `7 walking`, `8 running`, `72 sleep`, `109 sleep.light`, `110 sleep.deep`,
`111 sleep.rem`, `112 sleep.awake`, and about 110 more sports.

Granularity: each data point is one stored sample with its own start and end in nanoseconds. The registry
holds sample types (bpm, SpO2, respiratory rate), interval deltas (steps, distance, calories) and
segments (sleep, activity). No aggregation happens on this path. The stock phone computes its daily
streams after the sync (`SyncGcmTaskChimeraService.java:1071-1086`, "TopLevelDataStreamWriter"). Units
(meters, kcal, percent) are not in the decompiled code. Inferred from the public Fit API.

What Health Services records on this watch is unknown: its recorder is a Chimera module that is not in the
base APK (`M` lines 147-150, 5944-5955), and no decompile of `com.google.android.wearable.healthservices`
exists on disk. The app is installed (`N` seq 211).

### 3.2 The change list

`/WearablesSync/DataPoint/` carries `eqqp`, a list of `eqqn`. The watch builds each `eqqn` from a stored
change in `bcsg.java:8-35`: `deleted` from the flag, `change_id` from the stored id, `data_source` from
the stream name when it has one, `change_time_ms` from the stored change time. The phone's handler
(`bcwz.java:46-131`) does this:

| Change | Phone action | Ack |
| --- | --- | --- |
| `change_type` 3 (`eqqr.a` gives 4) with no `data_source` and a `data_types` list: a purge. The phone deletes the listed data types between `time_range.from` and `to`. | `bcwz.java:96-115` | accepted |
| `deleted` true with a `data_point`: delete that point. | `bcwz.java:87-91` | accepted |
| Otherwise: insert or update the point for its data source. | `bcwz.java:64-95` | accepted |
| The `data_source` name is unknown to the phone: logged, nothing stored. | `bcwz.java:64-67`, `643` | rejected |

The phone ignores `change_type` below 3 and follows `deleted` (`bcwz.java:61-62`, `87`). The meaning of 0, 1 and 2
was not read; the upload telemetry maps them to codes 1, 2, 3 (`bcuf.java:174-183`).

The Ack lists the change ids: `accepted` for every change it handled, `rejected` for the ones with an
unknown data source (`bcwz.java:123-131`, `bcew.java:a-c`). The watch marks accepted ids as synced and
purges rejected ones (`bcuf.java:115-121`). A change whose data type is blacklisted is deleted on the watch
before the upload (`bcuz.java:28-52`).

### 3.3 Acknowledgement, backfill, progress

| Fact | Evidence |
| --- | --- |
| Uploads have no cursor. Unsynced changes stay in the store until their id appears in `accepted`. | `bcuf.java:115-121`; `bcro.a(List)` at `S/defpackage/bcro.java:9` |
| A batch is cut when the summed serialized size of its changes passes `max_total_data_point_change_size_per_request_bytes` (default 400000). | `bcuf.java:141-172`; `exdl.java:10` |
| A normal run uploads at most `wearable_phone_upload_sync_additional_batches` (default 1000) batches, and only changes of the last `initial_sync_window_days` (default 30) days. | `bcuf.java:215-250`; `exdl.java:225`, `130` (inferred: `l(int days, long now)`) |
| While charging with at least 70% battery, the run uploads everything pending. | `bcuf.java:185-208` |
| Downloads (phone to watch) use page tokens kept in the preferences `fitness_sync_account_<account>`: `SYNC_CHANGE_LOGS_PAGE_TOKEN`, `PAGE_TOKEN` for sessions, `SYNC_DATA_SOURCES_PAGE_TOKEN`. | `bcua.java:84`, `145-147`; `bcuw.java:36-38`, `62`; `bcun.java:127`, `197`; `bcvf.java:17-19` |
| Overlap tracking: the phone keeps `overlap_start` and `oldest_wear` per account, the earliest time seen. The watch stores `overlap_start` from a change-log page. | `bcwz.java:121-122`, `498-503`; `bcua.java:148-150` |
| The phone can send an unsolicited Ack on `/WearablesSync/Ack/<account>`: with `request_id` set it completes that request, otherwise it is applied at once. | `bcwz.java:752-769` |
| Sessions are uploaded the same way: `eqsj` with `eqsh`, acked by `change_id`. | `bcuw.java:73-85`; `bcwz.java:278-313`; `bcex.java:b` |

## 4. Mapping to Health Connect

### 4.1 Who inserts on a stock phone

| Fact | Evidence |
| --- | --- |
| The phone's Play services stores the received points in its own fitness store, tagged with source 17 (16 when the receiving device is a watch). | `bcwz.java:88-92`, `690-701` |
| It then rebuilds its daily streams. | `SyncGcmTaskChimeraService.java:1071-1086` |
| No class of the fitness code in this APK writes to Health Connect. | search for `healthconnect` over `S/com/google/android/gms/fitness` and the `bc*` classes: no hit |
| Play services asks for health permissions in its manifest. | `M` lines 1349-1351 (`android.permission.health.READ_HEART_RATE`, `READ_HEALTH_DATA_IN_BACKGROUND`) |
| Inferred, not read: on the phone, Play services writes the store into Health Connect with its system privilege. That code is not on disk. | |

A third-party writer meets checks that Play services does not. These are inferred from the public Health
Connect API, not read here:

- The app declares the `android.permission.health.WRITE_*` permissions it needs and the user grants each
  record type in the Health Connect permission screen.
- Health Connect sets `metadata.dataOrigin` to the writing package. OpenBridge cannot pose as the watch or
  as Google. Every record will show `org.openbridge` (the app's id) as its origin.
- A record with `endTime` before `startTime`, or in the future, is rejected.
- The data origin's device is the phone unless `DeviceInfo` says otherwise.

### 4.2 Record types

Fit data type on the wire, then the `androidx.health.connect.client.records` type to insert. The record
type names come from the public SDK, not from code on disk.

| Wire | Health Connect record | Notes |
| --- | --- | --- |
| `com.google.step_count.delta` | `StepsRecord` (`count` = steps) | |
| `com.google.distance.delta` | `DistanceRecord` (`distance` in meters) | unit inferred |
| `com.google.calories.expended` | `ActiveEnergyBurnedRecord` | kcal inferred |
| `com.google.calories.bmr` | `BasalMetabolicRateRecord` | one record per sample |
| `com.google.heart_rate.bpm` | `HeartRateRecord` with one `HeartRateSample` per point (`beatsPerMinute` is a long) | |
| `com.google.oxygen_saturation` | `OxygenSaturationRecord` (`percentage`) | the optional fields have no place in Health Connect |
| `com.google.respiratory_rate` | `RespiratoryRateRecord` (`rate` per minute) | |
| `com.google.sleep.segment` | `SleepSessionRecord` with `SleepStage`s (`StageType.AWAKE`, `LIGHT`, `DEEP`, `REM`) | The meaning of `sleep_segment_type` is not in the decompiled code. Inferred from the public Fit API: 1 awake, 2 light, 3 deep, 4 REM. Verify on real data. |
| `com.google.activity.exercise`, sessions in `eqsh` | `ExerciseSessionRecord` (`ExerciseType` from the `eqot` code, `name`, `endTime` 0 means still active: skip or insert as ended) | |
| `com.google.activity.segment` | none | Health Connect has no plain activity segment record. Skip, inferred. |
| `com.google.internal.heart_rate_variability` | `HeartRateVariabilityRmssdRecord` only if the message holds RMSSD | message schema not on disk |
| `com.google.internal.skin_temperature` | `BodyTemperatureRecord` or `SkinTemperatureRecord` | inferred |
| floors | `FloorsClimbedRecord` | not carried |

For every record: `startTime` = start_nanos, `endTime` = end_nanos, both in milliseconds on the wire to
Health Connect, and `recordingMethod` = `RECORDING_METHOD_AUTOMATICALLY_RECORDED`. Inferred: the `device`
of the data source can go into `DeviceInfo`.

Deleted points (`deleted` true) have no clean counterpart: Health Connect deletes by record id. Inferred: keep a map from (data type, start, end) to the Health Connect id and call `deleteRecords`.
Purges (`change_type` 3) would map to `deleteRecords` by time range and type.

## 5. Minimal recipe for OpenBridge

1. Advertise. After the watch's `SyncStart`, send one `SetDataItem` as OpenBridge already does for the
   plugin (`docs/samsung/companion-identity.md` section 4): uri
   `wear://<OpenBridge node>/capabilities/com.google.android.gms/38918a453d07199354f8b19af05ec6562ced5788/com.google.android.gms.fitness.service.wearable.RECEIVE_WEAR_DATA_CAPABILITY`,
   data `s` (0x73), `packageName` `com.google.android.gms`, `signatureDigest`
   `38918a453d07199354f8b19af05ec6562ced5788`, `source` the OpenBridge node, a rising `seqId`, `lastModified`
   now. Do not publish `com.google.android.gms.fitness.service.wearable.FIT_MOBILE_APP_NOT_INSTALLED_CAPABILITY`
   with `s`.
2. Optional poke (inferred). Publish a data item at `/fitness/WearableSync/sync_request` as
   `com.google.android.gms` with a DataMap: `request_time` (long, now in ms), `request_source` (int, 2).
   The watch answers with a run for each account (`WearableSyncConfigChimeraService.java:30-42`). Its
   listener filters on the prefix `/fitness/WearableSync/` (`M` lines 2322-2334).
3. Listen. Accept Rpc requests whose `path` starts with `/WearablesSync/` and whose target package is
   `com.google.android.gms`. Split the path as in 2.2. The last segment is the account; keep it only to
   build the response path.
4. Answer within 20 s. Send an Rpc `Request` to the watch node with `packageName` `com.google.android.gms`,
   `signatureDigest` `38918a453d07199354f8b19af05ec6562ced5788`, path = response path with
   `<requestId>/<account>` appended, where `<requestId>` is the incoming Rpc's `requestId`, and `rawData` =
   the protobuf below. The watch matches on the request id in the path (`bcwz.java:723-728`, `bcxc.java:33-40`).
5. Decode and answer:

| Request | Minimal response |
| --- | --- |
| `/WearablesSync/DataPoint/<account>` | decode `eqqp`; insert the points; `eqsv` with `accepted` = every `change_id` |
| `/WearablesSync/SessionList/<account>` | decode `eqsj`; insert or delete sessions; `eqsv` with `accepted` = every `change_id` (field 4) |
| `/WearablesSync/GetFitAccountDeletionStatus/<account>` | `eqrs` with `status` = 0 (byte `08 00`) |
| `/WearablesSync/GetDataSources/<account>` | `eqrf` with an empty `eqrc` |
| `/WearablesSync/DataSources/<account>` | `eqso` with `page_token` = the current time as a string |
| `/WearablesSync/GetChangeLogs/<account>` | `eqsm` with `has_more` = false and a `page_token` |
| `/WearablesSync/ListChanges/<account>`, `/WearablesSync/GetDataPoints/<account>` | `eqrw` with `has_more` = false and a `page_token` |
| `/WearablesSync/GetSessions/<account>` | `equi` with a `page_token` |
| `/WearablesSync/Subscriptions/<account>` | nothing |

   An empty download answer is valid: the watch stores the token and stops when `has_more` is false
   (`bcua.java:145-155`, `bcuw.java:56-66`).
6. Insert into Health Connect as in 4.2, then send the Ack. Keep the acked change ids per account so a
   replayed change is not inserted twice. Inferred: Health Connect has no idempotency key.
7. First test with the watch attached: log the path, the request id and the byte length of every
   `/WearablesSync/` message, and the watch's log tag `Fitness` (`S/defpackage/bcwh.java:32`). Without a
   capture of a real exchange, the field meanings marked "inferred" are the first thing to check.

## 6. What this path does not carry

| Item | State | Evidence |
| --- | --- | --- |
| Sleep stages, stress, SpO2 trends, energy score of Samsung Health | Not on this path. Inferred: the watch's Samsung Health app (`com.samsung.android.wear.shealth`) keeps its data in its own data layer with the phone's Samsung Health plugin. Nothing shows it writing into Google's fitness store. | `N` seq 71: `wear://73be8fe4/capabilities/com.samsung.android.wear.shealth/9ca5170f381919dfe0446fcdab18b19a143b3163/samsung_health_wearable_interaction_protocol`, payload `s`; `W` lines 1061-1063; `N` seq 250 and 276 (the app and its friendly name) |
| Floors | No data type in the registry of this Play services version. | notes part E |
| Health Services data | The registry can hold sleep, stress score, HRV, SpO2 and skin temperature, but whether Health Services records them on a Galaxy Watch is unknown. The recorder is not on disk and nothing was captured. | `M` lines 147-150; `N` seq 211 |
| Samsung Health phone side | Samsung Health with its watch plugin. Neither is on disk. | `analysis/watch/apk/` holds eight APKs, none of them; `downloads/` holds the Samsung plugin of the phone only |
| A second Google surface | The watch's Health Services code adds the local capability `SESSION_SYNC_CAPABILITY` and listens on `/android/health/tracking`, `/exercise_update` and `/exercise_request`. It serves exercise requests sent to the watch, not health data sent to the phone. Protocol not decoded. | `S/defpackage/bgze.java:123`, `138-189`; `W` lines 678-683 |

Next steps, in order:

1. Pull `com.google.android.wearable.healthservices` and the fitness store of the watch (wireless debugging
   on) to see which data sources exist and what they hold.
2. Run the recipe with the watch attached and capture the first `/WearablesSync/` exchange.
3. Pull `com.samsung.android.wear.shealth` for the Samsung door.

Steps 1 and 3 were done on 2026-11-29 and settle step 2 (section 7): there is nothing to capture.

## 7. What this watch holds (2026-11-29)

The watch was attached over wireless ADB. Its Play services prints the state of its fitness store in
`dumpsys activity service com.google.android.gms`, section `FitRecordingBroker`. The dump is
`captures/2026-11-29_health-sync/watch-gms-services-1640.txt`, taken at 16:40 while the OpenBridge session
was up. Line numbers below are those of that file.

| Fact | Evidence |
| --- | --- |
| The store has one account, `none`. | line 404, `Begin dump for account none`, the only such line |
| One recording is active: `com.google.step_count.cumulative` from the Samsung Step Counter, since 2026-11-29 12:40:33. | lines 409 to 411 |
| Play services subscribed it itself, on 2026-06-08, the day the watch was set up, before any account was on it. | line 437, `AppSubscription{package=com.google.android.gms, ... type=LOCAL_AND_SERVER, creationTimeMillis=1780946255338}`; Health Services was first installed 2026-06-08 21:10:27 (`watch-health-packages.txt`) |
| One data source has data: that step counter, from 2026-11-19 13:04:16 to the dump. | lines 482 and 483 |
| No session. | line 485, `=== Sessions ===`, empty until `=== Module info ===` |
| The store never synced: no request, in its whole life. | lines 443 and 449, `SyncRequestCount: 0`, `Syncs: total: 0` |
| The periodic sync task exists for `none` only. | line 1104, `FitGcmTask_PeriodicSync_none` |
| The event-driven sync is on, which changes nothing here. | line 452 |

Two rules of the sync code make the account the blocker:

- The connect trigger takes the store's accounts without `none` and `local_no_account`, so with this store
  it has no account to sync. `S/defpackage/bcnd.java:14-19`, called by
  `S/com/google/android/gms/fitness/service/wearable/WearableSyncConnectionChimeraService.java:21-26`.
- A run that reaches the sync service for one of those two names ends at once with result `IGNORED`.
  `S/defpackage/bbvu.java:6-8`, used at `SyncGcmTaskChimeraService.java:286-287`. The poke of section 5
  schedules the same run and meets the same result.

The other half of the finding is on the Samsung side. The watch's Samsung Health app
(`com.samsung.android.wear.shealth` 7.1.4.001, pulled 2026-11-29 to `analysis/watch/apk/SamsungHealthWear.apk`,
decompiled under `analysis/watch/jadx/SamsungHealthWear/sources`) has no reference to
`com.google.android.gms.fitness` nor to Health Connect's client, in 21,140 files. It keeps its data in its
own store and syncs it to the phone's Samsung Health (`com.sec.android.app.shealth`) over the data layer:
its manifest names that package as its `wear-trusted-peer-packages`, and its code listens for phone nodes
that advertise `samsung_health_wearable_interaction_protocol` (section 6, first row).

What follows for OpenBridge:

- This path would carry one metric, step count, and it carries none today. Building the recipe of section 5
  changes nothing while the data is under `none`. H1 and H2 of `docs/redesign/plan.md` section 3a.1 stay
  unbuilt.
- The step counts the user sees on the watch come from Samsung Health, not from this store.
- The way to the user's metrics (heart rate, sleep, stress, SpO2, workouts and the rest) is door 2.

The APKs of the watch's health apps are on disk since 2026-11-29: `SamsungHealthWear`, `HealthServices`,
`HealthPlatform`, `SamsungHealthMonitor` and `Sdhms` under `analysis/watch/apk/`, each decompiled under
`analysis/watch/jadx/`.
