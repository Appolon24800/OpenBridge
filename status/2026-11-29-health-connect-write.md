# Health data in Health Connect: the write path, 2026-11-29 18:45 to 19:15

Thread "watch sport metrics sync", branch `t3/watch-sport-metrics-sync`, worktree
`t3-f294d58a-…` on the desktop. Before this: [2026-11-29-health-sync-first-capture.md](2026-11-29-health-sync-first-capture.md).

## Result

- The chunks of the sync go from the watch into Health Connect: 517 rows of the first run as 2721
  records in fifteen record types, and Heartwood shows the same numbers as the rows of the watch.
- Verified on a private emulator (API 36) with the real chunk of the Pixel in its inbox. On the Pixel the
  write waits for the grant: its device panel was held by another session the whole time, and "Allow in
  Health Connect" needs a tap in Health Connect's screen.

## What was built

| Piece | File | Role |
| --- | --- | --- |
| Rows | `core/datalayer/.../health/HealthRows.kt` | The eleven tables OpenBridge writes, as `HealthEntry` values with their units, and the deletions. |
| Store | `app/.../health/HealthStore.kt` | SQLite: `datauuid` to `update_time` and the ids of the records in Health Connect; the last sync time; a counter per record type. |
| Writer | `app/.../health/HealthConnectWriter.kt` | `buildRecords` (a row to its records), `write` (batches of 100, duplicates, replacements), `delete`, `removeAll`. |
| Import | `app/.../health/HealthImport.kt` | The inbox (`files/health_inbox`), the drain, the permissions, the last sync time, the status for the screen, the run requests. |
| Rationale | `app/.../health/HealthPermissionsRationaleActivity.kt`, manifest | The activity Health Connect requires before it shows its permission screen. |
| Screen | `app/.../ui/HealthScreen.kt`, tab "Health" | Permissions, write switch, status, counts by type, "Sync now", "Sync everything again", "Remove from Health Connect". |
| Settings | `HealthSettings` | `health_enabled` (the sync) and `health_write` (the import), both on by default. |

Dependency: `androidx.health.connect:connect-client:1.1.0` (its AAR and four transitive jars were
fetched online once; the build is offline again since). The app also needs `gson` directly now, to
read the saved chunks with `HealthRows`.

## Tests

Root `test lint assembleDebug` at 19:09 on the source of `474be6bc…` (the APK of that hash): app 80
(71 before: `BuildRecordsTest` 6, `ExerciseTypeTest` 2, `HealthSettingsTest` 1), bridges 17, datalayer
125 (122 before: `HealthRowsTest` was extended), proxy 9, transport-bt 27, transport 36; 1 skipped.
Lint 0 errors, app 9 warnings: seven notices that a newer Gradle, plugin or library exists (the build
was online for the client, so lint could look), `OldTargetApi` and `UseTomlInstead` on older lines.
None comes from the code of this change; `UseKtx` on `HealthStore.add` is suppressed with its reason.

## The two faults the emulator found

1. `E PermissionsActivity: App should support rationale intent, finishing!`. Health Connect ended the
   request at once. The client of this version ships no rationale activity, and its check is not the
   `ACTION_SHOW_PERMISSIONS_RATIONALE` filter alone: `HealthPermissionReader.isRationaleIntentDeclared`
   (controller APK in `/apex/com.android.healthfitness`) looks for `VIEW_PERMISSION_USAGE` with the
   category `HEALTH_PERMISSIONS`, with `MATCH_DEFAULT_ONLY`. The manifest now has both filters, each
   with `DEFAULT`, and `android.permission.START_VIEW_PERMISSION_USAGE` on the activity.
2. `IllegalArgumentException: deltas can not be out of parent time range` in the constructor of
   `SkinTemperatureRecord`, which ended the process. The client requires every sample strictly before
   the end of the record; the last bin of the night starts at the end of the night. The record now ends
   a millisecond after its last sample, a constructor that refuses counts the record, and the drain
   coroutine catches what else may come (the chunk then stays in the inbox).

## Numbers on the emulator

Store after the run of the chunk of 18:48:

| Record type | Records | | Record type | Records |
| --- | --- | --- | --- | --- |
| Steps | 321 | | Heart rate variability | 994 |
| Distance | 321 | | Oxygen saturation | 48 |
| Active calories | 340 | | Respiratory rate | 493 |
| Heart rate | 160 | | Sleep | 1 |
| Exercise | 19 | | Floors | 18 |
| Weight | 2 | | Body fat | 1 |
| Basal metabolic rate | 1 | | Height | 1 |
| Skin temperature | 1 | | | |

517 rows, 2721 records, nothing refused, `last_sync_time` 1795974510750. The write took about 3 s from
the `StartReceiver` of the install.

Heartwood 1.2.0, today (29 November): 150 steps, 0.07 mi, 7 kcal active, 1,589 kcal total. The rows of
the chunk: 150 steps, 115.0 m, 7.4 kcal. The week from Monday 23 November in Heartwood: 4,413, 4,307,
2,343, 0, 250, 358, 150 steps; the rows sum to the same.

## On the Pixel

- 18:45:27 `cb18e36b…` (first build), 18:48:17 `8bc12dae…` (with the logcat lines), 19:12:48
  `474be6bc…` (final). Each install restarted the service; each run brought its chunk and saved it:
  `Health sync: chunk <n> saved (<size> characters, last of its run)`, then `Health Connect: 15
  permission(s) missing, 1 chunk(s) wait`. The inbox holds the newest chunk only.
- The thread `t3/test-new-changes` installed its own build at 18:22:17 and at 19:08:49 between these;
  each of my installs replaced it. Its device panel session (`t3-dd12671e…`) held the Pixel from before
  18:46 on.
- 19:21:28 `44469767…`, a combined build: the other thread's `t3/combined-queue-health` (main `d799347`,
  the health branch at `8aaa293`, its media fixes) merged with this branch (`4a92c37` on the local branch
  `t3/combined-queue-health-import`). Root tests and lint pass on that tree. It replaced `474be6bc…`,
  which had no media fix of the other thread in it. Its run: `19:21:52 chunk 10065 saved (956137
  characters, last of its run)`, then `15 permission(s) missing, 1 chunk(s) wait`.
- Not done there: the grant, the write, and the check in Heartwood.

## Next

1. On the Pixel: OpenBridge, tab Health, "Allow in Health Connect", "Allow all". The drain starts by
   itself (`Health Connect: 517 rows written as 2721 records` in logcat under `OpenBridgeHealth`), or
   at once if a session drives the phone once the device panel is free.
2. Disconnect and connect the watch: the capture of the next run must show a `CHECK_STATUS` and a
   `REQUEST_DATA` with the stored `last_sync_time`, and a chunk with only what changed (or none).
3. Later: a wear of the watch with new data (a workout, a night of sleep), then "Sync now" and the
   check of that day in Heartwood.
