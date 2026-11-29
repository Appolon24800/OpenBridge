package org.openbridge.app.health

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openbridge.datalayer.health.HealthEntry
import org.openbridge.datalayer.health.HealthValue
import org.openbridge.datalayer.health.HeartRate
import org.openbridge.datalayer.health.HeartRateSample
import org.openbridge.datalayer.health.HeartRateVariability
import org.openbridge.datalayer.health.RespiratoryRate
import org.openbridge.datalayer.health.Sample
import org.openbridge.datalayer.health.SkinTemperature
import org.openbridge.datalayer.health.Steps
import org.openbridge.datalayer.health.Weight
import org.openbridge.datalayer.health.Workout
import java.time.Instant

/**
 * The records of one row. The constructors of the client check the times of a record, so this runs on
 * the JVM with the client's own checks; the values are checked by Health Connect at the write. The
 * values are those of the first chunk of 2026-11-29.
 */
class BuildRecordsTest {
    /** A time after every row of the chunk. */
    private val now = 1_795_974_510_750L
    private val hour = 3_600_000L

    private fun entry(value: HealthValue) = HealthEntry("uuid", 1L, hour, "table", value)

    private fun names(records: List<Record>) = records.map { it.javaClass.simpleName }

    @Test
    fun aStepBinGivesStepsDistanceAndCalories() {
        val steps = Steps(1_795_415_280_000L, 1_795_415_340_000L, 113, 88.24000549316406, 5.119999885559082)
        val records = buildRecords(entry(steps), now, skinTemperature = true, watchModel = "SM-R960").records
        assertEquals(listOf("StepsRecord", "DistanceRecord", "ActiveCaloriesBurnedRecord"), names(records))
        assertEquals(113L, (records[0] as StepsRecord).count)
        assertEquals(88.24000549316406, (records[1] as DistanceRecord).distance.inMeters, 0.0)
        assertEquals(5.119999885559082, (records[2] as ActiveCaloriesBurnedRecord).energy.inKilocalories, 0.0)
        assertEquals(Instant.ofEpochMilli(1_795_415_280_000L), (records[0] as StepsRecord).startTime)
        assertEquals(Instant.ofEpochMilli(1_795_415_340_000L), (records[0] as StepsRecord).endTime)

        // A bin without steps and without anything beside them gives nothing.
        assertTrue(buildRecords(entry(Steps(10L, 20L, 0, null, null)), now, true, null).records.isEmpty())
    }

    @Test
    fun aBinStillRunningEndsNow() {
        val records = buildRecords(entry(Steps(now - 10_000L, now + 50_000L, 5, 4.0, 1.0)), now, true, null).records
        assertEquals(Instant.ofEpochMilli(now), (records[0] as StepsRecord).endTime)
    }

    @Test
    fun skinTemperatureEndsAfterItsLastSample() {
        // The last bin of the night starts when the night ends. Health Connect refuses a sample at the
        // end of the record: the record ends a millisecond later.
        val start = 1_795_833_420_000L
        val end = 1_795_863_720_000L
        val night = SkinTemperature(start, end, 35.0, listOf(Sample(start + 1_200_000L, 34.880024), Sample(end, 35.835808)))
        val built = buildRecords(entry(night), now, skinTemperature = true, watchModel = null)
        assertEquals(0, built.refused)
        val record = built.records.single() as SkinTemperatureRecord
        assertEquals(Instant.ofEpochMilli(start), record.startTime)
        assertEquals(Instant.ofEpochMilli(end + 1), record.endTime)
        assertEquals(2, record.deltas.size)
        assertEquals(35.0, record.baseline!!.inCelsius, 0.0)
        assertEquals(35.835808 - 35.0, record.deltas[1].delta.inCelsius, 1e-9)

        // Where the phone has no such record, nothing is offered and the samples are counted.
        val elsewhere = buildRecords(entry(night), now, skinTemperature = false, watchModel = null)
        assertTrue(elsewhere.records.isEmpty())
        assertEquals(2, elsewhere.unsupported)
    }

    @Test
    fun samplesOutsideTheRangeOfHealthConnectAreLeftOut() {
        val hrv = HeartRateVariability(listOf(Sample(1_795_834_504_432L, 85.22065), Sample(1_795_834_534_432L, 250.0), Sample(1_795_834_564_432L, 0.5)))
        assertEquals(1, buildRecords(entry(hrv), now, true, null).records.size)

        // A heart rate five minutes ahead of this phone at most; a later sample is left out. A record
        // of one sample lasts a millisecond.
        val rate = HeartRate(listOf(HeartRateSample(now + 60_000L, 70), HeartRateSample(now + 600_000L, 75)))
        val record = buildRecords(entry(rate), now, true, null).records.single() as HeartRateRecord
        assertEquals(1, record.samples.size)
        assertEquals(70L, record.samples[0].beatsPerMinute)
        assertEquals(Instant.ofEpochMilli(now + 60_000L), record.startTime)
        assertEquals(Instant.ofEpochMilli(now + 60_001L), record.endTime)
    }

    @Test
    fun aWorkoutGivesItsSessionItsCaloriesAndItsHeartRate() {
        val workout = Workout(1_794_852_737_247L, 1_794_853_405_807L, 11007, 110.66000366210938, listOf(HeartRateSample(1_794_852_821_031L, 97), HeartRateSample(1_794_852_823_031L, 96)))
        val records = buildRecords(entry(workout), now, true, null).records
        assertEquals(listOf("ExerciseSessionRecord", "ActiveCaloriesBurnedRecord", "HeartRateRecord"), names(records))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_BIKING, (records[0] as ExerciseSessionRecord).exerciseType)
        assertEquals(2, (records[2] as HeartRateRecord).samples.size)
    }

    @Test
    fun aWeightRowGivesWhatItSaysAboutTheBody() {
        val weight = Weight(1_727_446_064_788L, 79.8322525024414, 29.687076568603516, 1582.0)
        val records = buildRecords(entry(weight), now, true, null).records
        assertEquals(listOf("WeightRecord", "BodyFatRecord", "BasalMetabolicRateRecord"), names(records))
        assertEquals(1_582.0, (records[2] as BasalMetabolicRateRecord).basalMetabolicRate.inKilocaloriesPerDay, 1e-9)
        assertEquals(listOf("WeightRecord"), names(buildRecords(entry(weight.copy(bodyFatPercent = null, basalMetabolicRate = null)), now, true, null).records))
    }
}
