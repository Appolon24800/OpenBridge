// SPDX-License-Identifier: Apache-2.0
package org.openbridge.datalayer.health

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * What one row of the watch's tables means, as far as OpenBridge writes it. The rows arrive whole, with
 * the column names of the watch's tables (docs/health/samsung-health-sync.md, section 4.3). The columns
 * and units below were read on real rows on 2026-11-29 (status/2026-11-29-health-sync-first-capture.md):
 * epoch milliseconds for every time, meters, kcal, bpm, percent, per minute, degrees Celsius,
 * kilograms and centimeters.
 */
public sealed interface HealthValue

/** Steps of one bin, with what the same row says about them. A zero is null. */
public data class Steps(
    public val startMs: Long,
    public val endMs: Long,
    public val count: Int,
    public val distanceMeters: Double?,
    public val kilocalories: Double?,
) : HealthValue

/** One heart rate measurement, in beats per minute. */
public data class HeartRateSample(public val timeMs: Long, public val bpm: Int)

/** The heart rate of one row of the watch: a sample per minute in its `binning_data`. */
public data class HeartRate(public val samples: List<HeartRateSample>) : HealthValue

/** One measurement of a quantity at a time. [value] is in the unit of its value class. */
public data class Sample(public val timeMs: Long, public val value: Double)

/** The RMSSD of the row's measurements, in milliseconds, a sample every 30 s. */
public data class HeartRateVariability(public val samples: List<Sample>) : HealthValue

/** Blood oxygen in percent, a sample every ten minutes. */
public data class OxygenSaturation(public val samples: List<Sample>) : HealthValue

/** Breaths per minute. */
public data class RespiratoryRate(public val samples: List<Sample>) : HealthValue

/**
 * The temperature of the skin of one night in degrees Celsius, a sample per minute, and the mean of the
 * row. The watch sends no baseline: the mean is what the samples are relative to.
 */
public data class SkinTemperature(
    public val startMs: Long,
    public val endMs: Long,
    public val meanCelsius: Double,
    public val samples: List<Sample>,
) : HealthValue

/** A night: when it started and ended. The chunk holds no stages. */
public data class SleepSession(public val startMs: Long, public val endMs: Long) : HealthValue

/**
 * A workout. [typeCode] is the watch's `exercise_type` (the table of ids is in watch-metrics.md, section
 * 5); [heartRate] is what `live_data` holds, a sample per second.
 */
public data class Workout(
    public val startMs: Long,
    public val endMs: Long,
    public val typeCode: Int,
    public val kilocalories: Double?,
    public val heartRate: List<HeartRateSample>,
) : HealthValue

/** Floors climbed in one stretch. */
public data class FloorsClimbed(public val startMs: Long, public val endMs: Long, public val floors: Double) : HealthValue

/** The weight at a time, in kilograms, with what the same row says about the body. A missing value is null. */
public data class Weight(
    public val timeMs: Long,
    public val kilograms: Double,
    /** Body fat in percent (a measurement of the body composition). */
    public val bodyFatPercent: Double?,
    /** The basal metabolic rate in kilocalories a day. */
    public val basalMetabolicRate: Double?,
) : HealthValue

/** The height at a time, in centimeters. */
public data class Height(public val timeMs: Long, public val centimeters: Double) : HealthValue

/**
 * One row of the watch that OpenBridge writes. The watch sends its rows again after a reset: one whose
 * `datauuid` and [updateTime] match what was written is a duplicate, and one whose `update_time` changed
 * replaces what was written before.
 */
public class HealthEntry(
    public val dataUuid: String,
    public val updateTime: Long,
    /** `time_offset` of the row: the zone offset in milliseconds, null when the row has none. */
    public val zoneOffsetMs: Long?,
    public val dataType: String,
    public val value: HealthValue,
)

/** A row the user deleted on the watch. */
public class HealthDeletion(public val dataType: String, public val dataUuid: String)

/** Reads the body of a `SYNC_DATA` chunk of the watch. */
public object HealthRows {
    /** The data types OpenBridge writes, by the name the watch uses. */
    public const val STEPS: String = "com.samsung.shealth.tracker.pedometer_step_count"
    public const val HEART_RATE: String = "com.samsung.shealth.tracker.heart_rate"
    public const val HEART_RATE_VARIABILITY: String = "com.samsung.health.hrv"
    public const val OXYGEN_SATURATION: String = "com.samsung.shealth.tracker.oxygen_saturation"
    public const val RESPIRATORY_RATE: String = "com.samsung.health.respiratory_rate"
    public const val SKIN_TEMPERATURE: String = "com.samsung.health.skin_temperature"
    public const val SLEEP: String = "com.samsung.shealth.sleep"
    public const val EXERCISE: String = "com.samsung.shealth.exercise"
    public const val FLOORS: String = "com.samsung.health.floors_climbed"
    public const val WEIGHT: String = "com.samsung.health.weight"
    public const val HEIGHT: String = "com.samsung.health.height"

    /** The name the chunk gives the table of deletions. */
    public const val DELETED: String = "deleted_data"

    /** The data types OpenBridge writes. */
    public val WRITTEN: Set<String> = setOf(
        STEPS, HEART_RATE, HEART_RATE_VARIABILITY, OXYGEN_SATURATION, RESPIRATORY_RATE, SKIN_TEMPERATURE,
        SLEEP, EXERCISE, FLOORS, WEIGHT, HEIGHT,
    )

    /** Every table of the chunk, empty ones included, in its order: the data type and its rows. */
    public fun tables(body: JsonElement?): List<Pair<String, List<JsonObject>>> {
        if (body !is JsonArray) return emptyList()
        return body.mapNotNull { element ->
            val holder = element as? JsonObject ?: return@mapNotNull null
            val name = holder.keySet().singleOrNull() ?: return@mapNotNull null
            if (name == "message_info" || name == "device_info") return@mapNotNull null
            val rows = holder.get(name) as? JsonArray ?: return@mapNotNull null
            name to rows.mapNotNull { it as? JsonObject }
        }
    }

    /** Everything of the chunk that OpenBridge writes, in its order. A row it cannot read is left out. */
    public fun entries(body: JsonElement?): List<HealthEntry> = tables(body).flatMap { (name, rows) ->
        if (name !in WRITTEN) emptyList() else rows.mapNotNull { row -> entry(name, row) }
    }

    /** The deletions of the chunk. */
    public fun deletions(body: JsonElement?): List<HealthDeletion> = tables(body).filter { it.first == DELETED }
        .flatMap { it.second }
        .mapNotNull { row ->
            HealthDeletion(row.string("data_type") ?: return@mapNotNull null, row.string("datauuid") ?: return@mapNotNull null)
        }

    private fun entry(dataType: String, row: JsonObject): HealthEntry? {
        val uuid = row.string("datauuid")?.takeIf { it.isNotEmpty() } ?: return null
        val value = when (dataType) {
            STEPS -> {
                val range = row.range() ?: return null
                val count = row.number("count")?.toInt() ?: return null
                Steps(range.first, range.second, count, row.positive("distance"), row.positive("calorie"))
            }
            HEART_RATE -> {
                val binned = row.samples("binning_data", "heart_rate").map { HeartRateSample(it.timeMs, it.value.toInt()) }
                val samples = binned.ifEmpty {
                    val time = row.time("start_time") ?: return null
                    val rate = row.positive("heart_rate") ?: return null
                    listOf(HeartRateSample(time, rate.toInt()))
                }
                HeartRate(samples)
            }
            HEART_RATE_VARIABILITY -> row.samples("binning_data", "rmssd").takeIf { it.isNotEmpty() }?.let { HeartRateVariability(it) }
            OXYGEN_SATURATION -> row.samples("binning", "spo2", atMost = 100.0).takeIf { it.isNotEmpty() }?.let { OxygenSaturation(it) }
            RESPIRATORY_RATE -> row.samples("binning_data", "respiratory_rate").takeIf { it.isNotEmpty() }?.let { RespiratoryRate(it) }
            SKIN_TEMPERATURE -> {
                val range = row.range() ?: return null
                val samples = row.samples("binning_data", "mean", atLeast = 20.0, atMost = 45.0)
                if (samples.isEmpty()) return null
                SkinTemperature(range.first, range.second, row.positive("temperature") ?: samples.map { it.value }.average(), samples)
            }
            SLEEP -> {
                val range = row.range() ?: return null
                if (range.second <= range.first) return null
                SleepSession(range.first, range.second)
            }
            EXERCISE -> {
                val live = inflated(row, "live_data") as? JsonArray
                val rate = live?.mapNotNull { element ->
                    val sample = element as? JsonObject ?: return@mapNotNull null
                    val time = sample.time("start_time") ?: return@mapNotNull null
                    val bpm = sample.positive("heart_rate")?.toInt() ?: return@mapNotNull null
                    HeartRateSample(time, bpm)
                }.orEmpty().sortedBy { it.timeMs }.distinctBy { it.timeMs }
                val range = row.range() ?: return null
                if (range.second <= range.first) return null
                Workout(range.first, range.second, row.number("exercise_type")?.toInt() ?: 0, row.positive("calorie"), rate)
            }
            FLOORS -> {
                val range = row.range() ?: return null
                FloorsClimbed(range.first, range.second, row.positive("floor") ?: return null)
            }
            WEIGHT -> {
                val time = row.time("start_time") ?: return null
                Weight(
                    time,
                    row.positive("weight") ?: return null,
                    row.positive("body_fat")?.takeIf { it < 100.0 },
                    row.positive("basal_metabolic_rate"),
                )
            }
            HEIGHT -> {
                val time = row.time("start_time") ?: return null
                Height(time, row.positive("height") ?: return null)
            }
            else -> return null
        } ?: return null
        return HealthEntry(uuid, row.time("update_time") ?: 0L, row.time("time_offset"), dataType, value)
    }

    /**
     * The samples a blob column holds: the column is gzip over Base64 on the wire and holds a JSON array
     * of objects with `start_time` and the measured [column]. A value that is not a positive number in
     * range is left out. A column that is not a blob gives an empty list. The watch lists its samples
     * newest first; these come in rising order of time, one per time, as a record of Health Connect wants.
     */
    private fun JsonObject.samples(column: String, measured: String, atLeast: Double = 0.0, atMost: Double = Double.MAX_VALUE): List<Sample> {
        val bins = inflated(this, column) as? JsonArray ?: return emptyList()
        return bins.mapNotNull { element ->
            val bin = element as? JsonObject ?: return@mapNotNull null
            val time = bin.time("start_time") ?: return@mapNotNull null
            val value = bin.number(measured)?.takeIf { it > atLeast && it <= atMost } ?: return@mapNotNull null
            Sample(time, value)
        }.sortedBy { it.timeMs }.distinctBy { it.timeMs }
    }

    /** The `start_time` and `end_time` of a row whose end is not before its start. */
    private fun JsonObject.range(): Pair<Long, Long>? {
        val start = time("start_time") ?: return null
        val end = time("end_time") ?: return null
        return if (end < start) null else start to end
    }

    /** A blob column as JSON: gzip over Base64 on the wire, inflated here. Null when the column holds neither. */
    public fun inflated(row: JsonObject, column: String): JsonElement? {
        val text = row.string(column) ?: return null
        return runCatching { JsonParser.parseString(HealthBodies.inflate(text) ?: text) }.getOrNull()
    }

    /** The `device_info[0]` of a chunk. */
    public fun device(body: JsonElement?): JsonObject? = HealthBodies.device(body)

    private fun JsonElement.time(column: String): Long? = (this as? JsonObject)?.time(column)

    private fun JsonObject.time(column: String): Long? = get(column)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
        ?.takeIf { it.isFinite() }?.toLong()

    /** The number of a column, when it is one. */
    public fun JsonObject.number(column: String): Double? =
        get(column)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble?.takeIf { it.isFinite() }

    /** The number of a column, when it is a positive one. */
    public fun JsonObject.positive(column: String): Double? = number(column)?.takeIf { it > 0.0 }
}
