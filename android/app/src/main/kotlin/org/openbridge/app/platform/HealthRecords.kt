package org.openbridge.app.platform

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
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.TemperatureDelta
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import kotlin.reflect.KClass

/**
 * The record types by the name Rust and its store use. The names are written out, because R8 renames the
 * classes and their simpleName with them.
 */
internal val RECORD_TYPES: Map<String, KClass<out Record>> = mapOf(
    "StepsRecord" to StepsRecord::class,
    "DistanceRecord" to DistanceRecord::class,
    "ActiveCaloriesBurnedRecord" to ActiveCaloriesBurnedRecord::class,
    "HeartRateRecord" to HeartRateRecord::class,
    "HeartRateVariabilityRmssdRecord" to HeartRateVariabilityRmssdRecord::class,
    "OxygenSaturationRecord" to OxygenSaturationRecord::class,
    "RespiratoryRateRecord" to RespiratoryRateRecord::class,
    "SleepSessionRecord" to SleepSessionRecord::class,
    "ExerciseSessionRecord" to ExerciseSessionRecord::class,
    "FloorsClimbedRecord" to FloorsClimbedRecord::class,
    "WeightRecord" to WeightRecord::class,
    "HeightRecord" to HeightRecord::class,
    "BodyFatRecord" to BodyFatRecord::class,
    "BasalMetabolicRateRecord" to BasalMetabolicRateRecord::class,
    "SkinTemperatureRecord" to SkinTemperatureRecord::class,
)

/**
 * The record of one JSON object. The constructors check the times and some of the values, and throw
 * IllegalArgumentException for what they refuse.
 */
internal fun healthRecord(json: JSONObject): Record {
    val start = json.instant("start")
    val end by lazy { json.instant("end") }
    // Without an offset, Health Connect takes the zone of the phone.
    val offset = if (json.has("offset")) ZoneOffset.ofTotalSeconds(json.getInt("offset")) else null
    val watch = Device(Device.TYPE_WATCH, "Samsung", if (json.has("device")) json.getString("device") else null)
    val metadata = Metadata.autoRecorded(watch)
    fun number(name: String): Double = json.getDouble(name)
    return when (val type = json.getString("type")) {
        "StepsRecord" -> StepsRecord(start, offset, end, offset, json.getLong("count"), metadata)
        "DistanceRecord" -> DistanceRecord(start, offset, end, offset, Length.meters(number("meters")), metadata)
        "ActiveCaloriesBurnedRecord" ->
            ActiveCaloriesBurnedRecord(start, offset, end, offset, Energy.kilocalories(number("kilocalories")), metadata)
        "HeartRateRecord" -> HeartRateRecord(start, offset, end, offset, heartRates(json), metadata)
        "HeartRateVariabilityRmssdRecord" -> HeartRateVariabilityRmssdRecord(start, offset, number("value"), metadata)
        "OxygenSaturationRecord" -> OxygenSaturationRecord(start, offset, Percentage(number("percent")), metadata)
        "RespiratoryRateRecord" -> RespiratoryRateRecord(start, offset, number("value"), metadata)
        "SleepSessionRecord" -> SleepSessionRecord(start, offset, end, offset, metadata, stages = stages(json))
        "ExerciseSessionRecord" -> ExerciseSessionRecord(start, offset, end, offset, metadata, json.getInt("exerciseType"))
        "FloorsClimbedRecord" -> FloorsClimbedRecord(start, offset, end, offset, number("floors"), metadata)
        "WeightRecord" -> WeightRecord(start, offset, Mass.kilograms(number("kilograms")), metadata)
        "HeightRecord" -> HeightRecord(start, offset, Length.meters(number("meters")), metadata)
        "BodyFatRecord" -> BodyFatRecord(start, offset, Percentage(number("percent")), metadata)
        "BasalMetabolicRateRecord" ->
            BasalMetabolicRateRecord(start, offset, Power.kilocaloriesPerDay(number("kilocaloriesPerDay")), metadata)
        "SkinTemperatureRecord" -> SkinTemperatureRecord(
            start, offset, end, offset, metadata, deltas(json),
            Temperature.celsius(number("baseline")), SkinTemperatureRecord.MEASUREMENT_LOCATION_WRIST,
        )
        else -> throw IllegalArgumentException("Unknown record type: $type")
    }
}

private fun heartRates(json: JSONObject): List<HeartRateRecord.Sample> =
    json.getJSONArray("samples").objects().map { HeartRateRecord.Sample(it.instant("time"), it.getLong("value")) }

private fun stages(json: JSONObject): List<SleepSessionRecord.Stage> =
    json.getJSONArray("stages").objects().map {
        SleepSessionRecord.Stage(it.instant("start"), it.instant("end"), it.getInt("stage"))
    }

private fun deltas(json: JSONObject): List<SkinTemperatureRecord.Delta> =
    json.getJSONArray("deltas").objects().map {
        SkinTemperatureRecord.Delta(it.instant("time"), TemperatureDelta.celsius(it.getDouble("value")))
    }

private fun JSONObject.instant(name: String): Instant = Instant.ofEpochMilli(getLong(name))
