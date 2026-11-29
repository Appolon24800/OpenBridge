package org.openbridge.app.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.TemperatureDelta
import org.openbridge.datalayer.health.FloorsClimbed
import org.openbridge.datalayer.health.HealthDeletion
import org.openbridge.datalayer.health.HealthEntry
import org.openbridge.datalayer.health.HeartRate
import org.openbridge.datalayer.health.HeartRateSample
import org.openbridge.datalayer.health.HeartRateVariability
import org.openbridge.datalayer.health.Height
import org.openbridge.datalayer.health.OxygenSaturation
import org.openbridge.datalayer.health.RespiratoryRate
import org.openbridge.datalayer.health.SkinTemperature
import org.openbridge.datalayer.health.SleepSession
import org.openbridge.datalayer.health.Steps
import org.openbridge.datalayer.health.Weight
import org.openbridge.datalayer.health.Workout
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.reflect.KClass

/** The record types OpenBridge writes, by the name the store keeps for them (the name of the class). */
val RECORD_TYPES: Map<String, KClass<out Record>> = listOf(
    StepsRecord::class,
    DistanceRecord::class,
    ActiveCaloriesBurnedRecord::class,
    HeartRateRecord::class,
    HeartRateVariabilityRmssdRecord::class,
    OxygenSaturationRecord::class,
    RespiratoryRateRecord::class,
    SleepSessionRecord::class,
    ExerciseSessionRecord::class,
    FloorsClimbedRecord::class,
    WeightRecord::class,
    HeightRecord::class,
    BodyFatRecord::class,
    BasalMetabolicRateRecord::class,
    SkinTemperatureRecord::class,
).associateBy { it.simpleName!! }

/**
 * Writes what the watch sent into Health Connect (docs/health/samsung-health-sync.md).
 *
 * One row of the watch gives one or more records, each with the watch as its device. OpenBridge is
 * their data origin, as Health Connect decides for every app. The store keeps, by the id of the row,
 * what was written, so that a row the watch sends again is not written twice and a row it deleted is
 * removed.
 *
 * Health Connect takes a whole call or nothing. A record it refuses (a value out of range) is left
 * out and counted. A failure of Health Connect itself ends the write and is returned to the caller.
 */
class HealthConnectWriter(private val appContext: Context) {
    /** What one write did. */
    class Outcome(
        /** Rows whose records went in. */
        var rows: Int = 0,
        var records: Int = 0,
        /** Rows that were written before and came again unchanged. */
        var duplicates: Int = 0,
        /** Rows that came again changed: what was written before was removed first. */
        var replaced: Int = 0,
        var removed: Int = 0,
        /** Records Health Connect refused. */
        var refused: Int = 0,
        /** Records not offered because the phone's Health Connect has no such record type. */
        var unsupported: Int = 0,
        /** The error of Health Connect that ended the write, when one did. */
        var failure: Exception? = null,
        /** Records written, by record type. */
        val byType: MutableMap<String, Int> = LinkedHashMap(),
    ) {
        fun plus(other: Outcome): Outcome {
            if (other === this) return this
            rows += other.rows
            records += other.records
            duplicates += other.duplicates
            replaced += other.replaced
            removed += other.removed
            refused += other.refused
            unsupported += other.unsupported
            for ((type, count) in other.byType) byType[type] = (byType[type] ?: 0) + count
            if (failure == null) failure = other.failure
            return this
        }
    }

    /** The watch the data comes from, for the device of the records. Null until the watch said it. */
    @Volatile
    var watchModel: String? = null

    private val client: HealthConnectClient by lazy { HealthConnectClient.getOrCreate(appContext) }

    /** Health Connect on this phone: [HealthConnectClient.SDK_AVAILABLE], or why not. */
    fun sdkStatus(): Int = HealthConnectClient.getSdkStatus(appContext)

    /** True when the Health Connect of this phone takes skin temperature (Android 16 QPR2 and later). */
    val skinTemperature: Boolean by lazy {
        runCatching {
            client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        }.getOrDefault(false)
    }

    /** The permissions of the record types written, as Health Connect names them. */
    val permissions: Set<String> by lazy {
        RECORD_TYPES.values
            .filter { it != SkinTemperatureRecord::class || skinTemperature }
            .mapTo(LinkedHashSet()) { HealthPermission.getWritePermission(it) }
    }

    /** The permissions already granted, among [permissions]. */
    suspend fun granted(): Set<String> = client.permissionController.getGrantedPermissions().intersect(permissions)

    /**
     * Writes [entries]. A row known to the store with the same `update_time` is a duplicate. One whose
     * `update_time` changed has its records removed first. A row that gave no record is remembered
     * too, so it is not parsed again at every sync.
     */
    suspend fun write(store: HealthStore, entries: List<HealthEntry>): Outcome {
        val client = client
        val now = System.currentTimeMillis()
        val outcome = Outcome()
        for (entry in entries) {
            val known = store.written(entry.dataUuid)
            if (known != null && known.updateTime == entry.updateTime) {
                outcome.duplicates++
                continue
            }
            if (known != null) {
                remove(client, store, entry.dataUuid, known)?.let { failure -> return outcome.also { it.failure = failure } }
                outcome.replaced++
            }
            val built = build(entry, now)
            outcome.unsupported += built.unsupported
            outcome.refused += built.refused
            if (built.records.isEmpty()) {
                store.put(entry.dataUuid, entry.updateTime, emptyList())
                continue
            }
            val written = ArrayList<String>(built.records.size)
            try {
                insert(client, built.records, written, outcome)
            } catch (e: Exception) {
                // Health Connect failed half way. What went in is kept, under a time that makes the row
                // come again: the next attempt removes it and writes the row whole.
                outcome.failure = e
                store.put(entry.dataUuid, PARTIAL, written)
                return outcome
            }
            store.put(entry.dataUuid, entry.updateTime, written)
            outcome.rows++
            outcome.records += written.size
            for ((type, count) in written.groupingBy { it.substringBefore(':') }.eachCount()) {
                outcome.byType[type] = (outcome.byType[type] ?: 0) + count
                store.add(HealthStore.COUNTER + type, count.toLong())
            }
        }
        return outcome
    }

    /** Removes what the user deleted on the watch. */
    suspend fun delete(store: HealthStore, deletions: List<HealthDeletion>): Outcome {
        val client = client
        val outcome = Outcome()
        for (deletion in deletions) {
            val known = store.written(deletion.dataUuid) ?: continue
            remove(client, store, deletion.dataUuid, known)?.let { failure -> return outcome.also { it.failure = failure } }
            outcome.removed++
        }
        return outcome
    }

    /** Removes every record of OpenBridge from Health Connect, and forgets what the store knew. */
    suspend fun removeAll(store: HealthStore): Exception? {
        val client = client
        for (recordType in RECORD_TYPES.values) {
            try {
                client.deleteRecords(recordType, TimeRangeFilter.before(Instant.now().plus(1, ChronoUnit.DAYS)))
            } catch (e: Exception) {
                return e
            }
        }
        store.clear()
        return null
    }

    /** Inserts [records] in batches, appending `<type>:<id>` to [written]. A batch refused goes one by one. */
    private suspend fun insert(client: HealthConnectClient, records: List<Record>, written: MutableList<String>, outcome: Outcome) {
        for (batch in records.chunked(BATCH)) {
            try {
                append(written, batch, client.insertRecords(batch).recordIdsList)
            } catch (refused: IllegalArgumentException) {
                for (record in batch) {
                    try {
                        append(written, listOf(record), client.insertRecords(listOf(record)).recordIdsList)
                    } catch (one: IllegalArgumentException) {
                        outcome.refused++
                    }
                }
            }
        }
    }

    private fun append(written: MutableList<String>, records: List<Record>, ids: List<String>) {
        for ((record, id) in records.zip(ids)) written += "${record.javaClass.simpleName}:$id"
    }

    /**
     * Removes the records of one row from Health Connect and the row from the store. Returns the error
     * of Health Connect when one stopped it; the store is then left as it was.
     */
    private suspend fun remove(client: HealthConnectClient, store: HealthStore, dataUuid: String, known: HealthStore.Written): Exception? {
        for ((type, ids) in known.records.groupBy { it.substringBefore(':') }) {
            val recordType = RECORD_TYPES[type] ?: continue
            try {
                client.deleteRecords(recordType, ids.map { it.substringAfter(':') }, emptyList())
            } catch (gone: IllegalArgumentException) {
                // Already removed there: nothing to count.
                continue
            } catch (e: Exception) {
                return e
            }
            if (known.updateTime != PARTIAL) store.add(HealthStore.COUNTER + type, -ids.size.toLong())
        }
        store.remove(dataUuid)
        return null
    }

    /** The records of one row. A bin that is still running ends now. */
    private fun build(entry: HealthEntry, now: Long): BuiltRecords = buildRecords(entry, now, skinTemperature, watchModel)

    private companion object {
        /** Records per call: Health Connect takes a call whole or not at all. */
        const val BATCH = 100

        /** The `update_time` of a row that was written only in part. */
        const val PARTIAL = -1L
    }
}

private const val WATCH_MANUFACTURER = "Samsung"
private const val WATCH_MODEL_DEFAULT = "Galaxy Watch"

/** The records of one row, and how many were not offered to Health Connect. */
internal class BuiltRecords(val records: List<Record>, val unsupported: Int = 0, val refused: Int = 0)

/**
 * The records of one row of the watch. A bin that is still running ends at [now]. A record whose
 * constructor refuses it is counted as refused, so that one bad record does not stop the row: the
 * constructors check the times, and every sample of a skin temperature record must come strictly
 * before its end. Health Connect checks the values at the write. Skin temperature is built only where
 * the phone has it ([skinTemperature]); elsewhere its samples are counted as unsupported.
 */
internal fun buildRecords(entry: HealthEntry, now: Long, skinTemperature: Boolean, watchModel: String?): BuiltRecords {
    val offset = offsetOf(entry.zoneOffsetMs)
    val metadata = Metadata.autoRecorded(Device(Device.TYPE_WATCH, WATCH_MANUFACTURER, watchModel ?: WATCH_MODEL_DEFAULT))
    fun at(ms: Long): Instant = Instant.ofEpochMilli(ms)

    /** The end of an interval that ends at [endMs], not before its start and not after now. */
    fun endOf(startMs: Long, endMs: Long): Long = endMs.coerceAtMost(now).coerceAtLeast(startMs + 1)

    val records = ArrayList<Record>()
    var unsupported = 0

    /** How many records Health Connect refused to build, in `[0]`: the functions below share it. */
    val refused = intArrayOf(0)

    /** Adds the record, or counts it refused when Health Connect refuses its values. */
    fun add(record: () -> Record) {
        try {
            records += record()
        } catch (rejected: IllegalArgumentException) {
            refused[0]++
        }
    }

    when (val v = entry.value) {
        is Steps -> {
            val end = endOf(v.startMs, v.endMs)
            if (v.count > 0) add { StepsRecord(at(v.startMs), offset, at(end), offset, v.count.toLong(), metadata) }
            v.distanceMeters?.let { meters -> add { DistanceRecord(at(v.startMs), offset, at(end), offset, Length.meters(meters), metadata) } }
            v.kilocalories?.let { kilocalories -> add { ActiveCaloriesBurnedRecord(at(v.startMs), offset, at(end), offset, Energy.kilocalories(kilocalories), metadata) } }
        }
        is HeartRate -> addHeartRate(v.samples, offset, metadata, now, ::add)
        is HeartRateVariability -> for (sample in v.samples) {
            if (sample.value in MIN_HRV..MAX_HRV) add { HeartRateVariabilityRmssdRecord(at(sample.timeMs), offset, sample.value, metadata) }
        }
        is OxygenSaturation -> for (sample in v.samples) {
            add { OxygenSaturationRecord(at(sample.timeMs), offset, Percentage(sample.value), metadata) }
        }
        is RespiratoryRate -> for (sample in v.samples) {
            add { RespiratoryRateRecord(at(sample.timeMs), offset, sample.value, metadata) }
        }
        is SkinTemperature -> if (skinTemperature) {
            // Every sample must be after the start of the record and before its end. The last
            // bin of a night starts when the night ends, so the record ends a millisecond later.
            val samples = v.samples.filter { it.timeMs >= v.startMs && it.timeMs < now }
            val end = maxOf(endOf(v.startMs, v.endMs), (samples.lastOrNull()?.timeMs ?: 0L) + 1)
            val deltas = samples.map { SkinTemperatureRecord.Delta(at(it.timeMs), TemperatureDelta.celsius(it.value - v.meanCelsius)) }
            // The watch sends no baseline. The mean of the night is what its samples are relative to.
            add {
                SkinTemperatureRecord(at(v.startMs), offset, at(end), offset, metadata, deltas, Temperature.celsius(v.meanCelsius), SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST)
            }
        } else {
            unsupported += v.samples.size
        }
        is SleepSession -> if (v.endMs > v.startMs) {
            val end = endOf(v.startMs, v.endMs)
            add {
                SleepSessionRecord(
                    at(v.startMs), offset, at(end), offset, metadata,
                    stages = listOf(SleepSessionRecord.Stage(at(v.startMs), at(end), SleepSessionRecord.STAGE_TYPE_UNKNOWN)),
                )
            }
        }
        is Workout -> if (v.endMs > v.startMs) {
            val end = endOf(v.startMs, v.endMs)
            add { ExerciseSessionRecord(at(v.startMs), offset, at(end), offset, metadata, exerciseType(v.typeCode)) }
            v.kilocalories?.let { kilocalories -> add { ActiveCaloriesBurnedRecord(at(v.startMs), offset, at(end), offset, Energy.kilocalories(kilocalories), metadata) } }
            addHeartRate(v.heartRate, offset, metadata, now, ::add)
        }
        is FloorsClimbed -> if (v.endMs > v.startMs) {
            val end = endOf(v.startMs, v.endMs)
            add { FloorsClimbedRecord(at(v.startMs), offset, at(end), offset, v.floors, metadata) }
        }
        is Weight -> {
            add { WeightRecord(at(v.timeMs), offset, Mass.kilograms(v.kilograms), metadata) }
            v.bodyFatPercent?.let { percent -> add { BodyFatRecord(at(v.timeMs), offset, Percentage(percent), metadata) } }
            v.basalMetabolicRate?.let { rate -> add { BasalMetabolicRateRecord(at(v.timeMs), offset, Power.kilocaloriesPerDay(rate), metadata) } }
        }
        is Height -> add { HeightRecord(at(v.timeMs), offset, Length.meters(v.centimeters / 100.0), metadata) }
    }
    return BuiltRecords(records, unsupported, refused[0])
}

/** How far ahead of this phone the watch's clock may run. */
private const val CLOCK_SKEW = 5 * 60_000L

/** The range Health Connect accepts for the RMSSD, in milliseconds (its own constants are internal). */
private const val MIN_HRV = 1.0
private const val MAX_HRV = 200.0

/** The range Health Connect accepts for a heart rate. */
private const val MIN_BPM = 1
private const val MAX_BPM = 300

/**
 * One record for the samples a watch measured, in beats per minute between 1 and 300. A sample
 * later than now (a clock ahead by more than five minutes) is left out.
 */
private fun addHeartRate(samples: List<HeartRateSample>, offset: ZoneOffset, metadata: Metadata, now: Long, add: (() -> Record) -> Unit) {
    val valid = samples.filter { it.bpm in MIN_BPM..MAX_BPM && it.timeMs <= now + CLOCK_SKEW }.sortedBy { it.timeMs }
    if (valid.isEmpty()) return
    val start = valid.first().timeMs
    val end = valid.last().timeMs.coerceAtLeast(start + 1)
    add {
        HeartRateRecord(
            Instant.ofEpochMilli(start), offset, Instant.ofEpochMilli(end), offset,
            valid.map { HeartRateRecord.Sample(Instant.ofEpochMilli(it.timeMs), it.bpm.toLong()) }, metadata,
        )
    }
}

/** The zone offset of a row, in milliseconds; that of this phone when the row has none. */
private fun offsetOf(offsetMillis: Long?): ZoneOffset =
    if (offsetMillis == null) ZoneId.systemDefault().rules.getOffset(Instant.now()) else ZoneOffset.ofTotalSeconds((offsetMillis / 1000).toInt())

/**
 * The exercise type of Health Connect for the `exercise_type` of the watch (the ids are in
 * watch-metrics.md, section 5). One the watch names and Health Connect does not is another workout.
 */
fun exerciseType(watchType: Int): Int = when (watchType) {
    1001 -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
    1002, 1007, 1008, 7001002, 8001002, 9001002 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
    1006 -> ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING
    2001 -> ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL
    2002 -> ExerciseSessionRecord.EXERCISE_TYPE_SOFTBALL
    2003 -> ExerciseSessionRecord.EXERCISE_TYPE_CRICKET
    3001 -> ExerciseSessionRecord.EXERCISE_TYPE_GOLF
    4001, 16006 -> ExerciseSessionRecord.EXERCISE_TYPE_ICE_HOCKEY
    4002 -> ExerciseSessionRecord.EXERCISE_TYPE_RUGBY
    4003 -> ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL
    4004 -> ExerciseSessionRecord.EXERCISE_TYPE_SOCCER
    4006 -> ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN
    4005 -> ExerciseSessionRecord.EXERCISE_TYPE_HANDBALL
    5001, 5002 -> ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL
    6001 -> ExerciseSessionRecord.EXERCISE_TYPE_SQUASH
    6002 -> ExerciseSessionRecord.EXERCISE_TYPE_TENNIS
    6003 -> ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON
    6004 -> ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS
    6005 -> ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL
    7002 -> ExerciseSessionRecord.EXERCISE_TYPE_BOXING
    7003 -> ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS
    8001, 8002, 8003, 8004, 12001 -> ExerciseSessionRecord.EXERCISE_TYPE_DANCING
    9001 -> ExerciseSessionRecord.EXERCISE_TYPE_PILATES
    9002 -> ExerciseSessionRecord.EXERCISE_TYPE_YOGA
    10001 -> ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING
    10011, 10019 -> ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING
    10004, 10005, 10006, 10012, 10013, 10014, 10015, 10016, 10017, 10018, 10020, 10021, 10022, 10024, 10025, 10026, 10027, 15002 ->
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING
    10009, 10023 -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS
    11001, 11009, 10028 -> ExerciseSessionRecord.EXERCISE_TYPE_SKATING
    11007 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
    11008 -> ExerciseSessionRecord.EXERCISE_TYPE_FRISBEE_DISC
    13001, 13003, 13005 -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
    13002 -> ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING
    13004 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
    14001 -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
    9014001 -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER
    14003, 14007, 14009 -> ExerciseSessionRecord.EXERCISE_TYPE_PADDLING
    14004, 14012 -> ExerciseSessionRecord.EXERCISE_TYPE_SAILING
    14005 -> ExerciseSessionRecord.EXERCISE_TYPE_SCUBA_DIVING
    14010 -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING
    15001, 15007 -> ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE
    15003 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY
    15004 -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE
    15005 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
    15006 -> ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL
    16001, 16002, 16008 -> ExerciseSessionRecord.EXERCISE_TYPE_SKIING
    16003, 16004 -> ExerciseSessionRecord.EXERCISE_TYPE_ICE_SKATING
    16007 -> ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING
    16009 -> ExerciseSessionRecord.EXERCISE_TYPE_SNOWSHOEING
    else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
}
