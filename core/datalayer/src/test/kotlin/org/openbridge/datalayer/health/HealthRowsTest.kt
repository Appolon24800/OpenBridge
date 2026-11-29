package org.openbridge.datalayer.health

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rows are those of the first chunk of 2026-11-29 (status/2026-11-29-health-sync-first-capture.md). */
class HealthRowsTest {
    private fun blob(json: String): String = HealthBodies.deflate(json)

    /** A chunk as the watch builds it: `device_info`, `message_info`, then one element per table. */
    private fun chunk(vararg tables: Pair<String, String>): com.google.gson.JsonElement {
        val body = JsonArray()
        body.add(JsonParser.parseString("""{"device_info": [{"device": "SM-R960", "device_type": 10059, "version": 4.51, "last_sync_time": 1795971407745, "start_time": 0, "end_time": 1795971407745, "is_last_chunk": true}]}"""))
        body.add(JsonParser.parseString("""{"message_info": [{"action": "SYNC_DATA"}]}"""))
        for ((name, rows) in tables) {
            body.add(JsonParser.parseString("{\"$name\": $rows}"))
        }
        return body
    }

    private val steps = """{"datauuid":"b22700d2-d399-4c77-8d1c-d028bc10c2bd","create_time":1795415326331,"update_time":1795415328549,"pkg_name":"com.sec.android.app.shealth","deviceuuid":"fcUWohoeZX","start_time":1795415280000,"time_offset":3600000,"end_time":1795415340000,"count":22,"distance":15.449999809265137,"speed":0.9925389289855957,"calorie":1,"run_step":0,"walk_step":22,"duration":15566,"version_code":4}"""
    private val idle = """{"datauuid":"c22700d2-d399-4c77-8d1c-d028bc10c2bd","update_time":1795415328549,"start_time":1795415340000,"time_offset":3600000,"end_time":1795415400000,"count":0,"distance":0.0,"calorie":0}"""
    private val heartRate = """{"datauuid":"7cda617a-a5cd-4817-a320-2734bf724bfa","update_time":1793711018391,"start_time":1793707200000,"time_offset":3600000,"end_time":1793710799999,"heart_rate":104,"heart_beat_count":1,"min":53,"max":123,"binning_data":"${blob("""[{"heart_rate":105.0,"heart_rate_max":106.0,"heart_rate_min":104.0,"start_time":1793710740000,"end_time":1793710799000},{"heart_rate":106.0,"heart_rate_max":107.0,"heart_rate_min":105.0,"start_time":1793710680000,"end_time":1793710739000},{"heart_rate":110.0,"heart_rate_max":115.0,"heart_rate_min":108.0,"start_time":1793710620000,"end_time":1793710679000}]""")}"}"""
    private val heartRatePlain = """{"datauuid":"8cda617a-a5cd-4817-a320-2734bf724bfa","update_time":1,"start_time":1793707200000,"end_time":1793710799999,"heart_rate":88,"min":80,"max":90}"""
    private val hrv = """{"datauuid":"13643348-4195-4586-8404-0f4694f0d1e6","update_time":1795835172020,"start_time":1795831200000,"time_offset":3600000,"end_time":1795834800000,"binning_data":"${blob("""[{"start_time":1795834534432,"end_time":1795834833432,"sdnn":68.242256,"rmssd":87.702545},{"start_time":1795834504432,"end_time":1795834803432,"sdnn":66.187,"rmssd":85.22065}]""")}"}"""
    private val spo2 = """{"datauuid":"6a8b288c-d0bd-45bf-9e37-1d334a593232","update_time":1795865257711,"start_time":1795833420000,"time_offset":3600000,"end_time":1795863720000,"spo2":96,"low_duration":0,"min":90,"max":98,"binning":"${blob("""[{"spo2":97,"spo2_max":98,"spo2_min":97,"start_time":1795834573390,"end_time":1795835172390,"isIrregular":0},{"spo2":98,"spo2_max":98,"spo2_min":97,"start_time":1795835781561,"end_time":1795836380561,"isIrregular":0},{"spo2":0,"start_time":1795835281561}]""")}"}"""
    private val respiration = """{"datauuid":"cf01a80a-12bc-4f00-905c-5d47bbd5c9cf","update_time":1795865252577,"start_time":1795833420000,"time_offset":3600000,"end_time":1795863720000,"average":13.674267768859863,"binning_data":"${blob("""[{"start_time":1795834620000,"end_time":1795834679999,"respiratory_rate":0.0},{"start_time":1795834680000,"end_time":1795834739999,"respiratory_rate":13.5},{"start_time":1795834740000,"end_time":1795834799999,"respiratory_rate":14.0}]""")}"}"""
    private val skin = """{"datauuid":"17b5ca67-5e4a-4926-a4af-12ef06b3208c","update_time":1795865252519,"start_time":1795833420000,"time_offset":3600000,"end_time":1795863720000,"temperature":35,"min":33.79999923706055,"max":36.599998474121094,"binning_data":"${blob("""[{"start_time":1795834680000,"end_time":1795834739000,"mean":34.885494,"min":34.885494,"max":34.885494},{"start_time":1795834620000,"end_time":1795834679000,"mean":34.880024,"min":34.880024,"max":34.880024}]""")}"}"""
    private val sleep = """{"datauuid":"1795a7e9-2324-43f6-b6d6-3ae3760084c0","update_time":1795865250291,"start_time":1795833420000,"time_offset":3600000,"end_time":1795863720000,"has_sleep_data":-1,"bedtime_detection_delay":1140000}"""
    private val workout = """{"datauuid":"3cc1fcde-2074-415d-b58c-a2ed1d46a36e","update_time":1794853487174,"start_time":1794852737247,"time_offset":3600000,"end_time":1794853405807,"calorie":110.66000366210938,"duration":668560,"exercise_type":11007,"max_heart_rate":170,"min_heart_rate":87,"mean_heart_rate":132,"live_data":"${blob("""[{"heart_rate":96.0,"start_time":1794852823031},{"heart_rate":97.0,"start_time":1794852821031},{"heart_rate":0.0,"start_time":1794852824031}]""")}"}"""
    private val floors = """{"datauuid":"0432eecf-c208-4582-b61a-8ecaff32a826","update_time":1795416981565,"start_time":1795388400075,"time_offset":3600000,"end_time":1795416931000,"floor":1,"raw_data":"${blob("""[{"end_time":1795416931000,"floor":1.0}]""")}"}"""
    private val weight = """{"datauuid":"18cb0941-fdd4-4c3b-92db-a8cfc9ee25a8","update_time":1727446064864,"start_time":1727446064788,"time_offset":7200000,"weight":79.8322525024414,"height":170.17999267578125,"body_fat":29.687076568603516,"basal_metabolic_rate":1582,"total_body_water":41.10165023803711,"skeletal_muscle":37.78533935546875}"""
    private val height = """{"datauuid":"f1560755-0fed-4042-9001-8feb8eb9a129","update_time":1727446011628,"start_time":1727446011599,"time_offset":7200000,"height":170.17999267578125}"""

    private val chunk by lazy {
        chunk(
            "com.samsung.shealth.tracker.pedometer_step_count" to "[$steps,$idle]",
            "com.samsung.shealth.tracker.heart_rate" to "[$heartRate,$heartRatePlain]",
            "com.samsung.health.hrv" to "[$hrv]",
            "com.samsung.shealth.tracker.oxygen_saturation" to "[$spo2]",
            "com.samsung.health.respiratory_rate" to "[$respiration]",
            "com.samsung.health.skin_temperature" to "[$skin]",
            "com.samsung.shealth.sleep" to "[$sleep]",
            "com.samsung.shealth.exercise" to "[$workout]",
            "com.samsung.health.floors_climbed" to "[$floors]",
            "com.samsung.health.weight" to "[$weight]",
            "com.samsung.health.height" to "[$height]",
            "com.samsung.shealth.stress" to """[{"datauuid":"ea052e6b-3ecc-4f6b-96e8-d8d8dc9220d22","score":91}]""",
            "com.samsung.health.device_profile" to "[]",
            "deleted_data" to """[{"data_type":"com.samsung.shealth.service_preferences","datauuid":"abad26d7-5ac6-415e-8e4e-7aa3f9e24273","deviceuuid":"LfTQK0QlDM","delete_time":1795417456148,"flag":1}]""",
        )
    }

    @Test
    fun readsEveryWrittenTableWithItsUnits() {
        val entries = HealthRows.entries(chunk)
        assertEquals(13, entries.size)
        assertEquals(
            listOf("Steps", "Steps", "HeartRate", "HeartRate", "HeartRateVariability", "OxygenSaturation", "RespiratoryRate", "SkinTemperature", "SleepSession", "Workout", "FloorsClimbed", "Weight", "Height"),
            entries.map { it.value::class.simpleName },
        )

        val step = entries[0]
        assertEquals("b22700d2-d399-4c77-8d1c-d028bc10c2bd", step.dataUuid)
        assertEquals(1795415328549L, step.updateTime)
        assertEquals(3600000L, step.zoneOffsetMs)
        assertEquals(HealthRows.STEPS, step.dataType)
        assertEquals(Steps(1795415280000L, 1795415340000L, 22, 15.449999809265137, 1.0), step.value)

        assertEquals("a bin without steps is kept, with nothing beside the zero", Steps(1795415340000L, 1795415400000L, 0, null, null), entries[1].value)

        val rate = entries[2].value as HeartRate
        assertEquals("newest first on the wire, rising here", listOf(1793710620000L, 1793710680000L, 1793710740000L), rate.samples.map { it.timeMs })
        assertEquals(listOf(110, 106, 105), rate.samples.map { it.bpm })
        assertEquals(listOf(HeartRateSample(1793707200000L, 88)), (entries[3].value as HeartRate).samples)

        assertEquals(listOf(Sample(1795834504432L, 85.22065), Sample(1795834534432L, 87.702545)), (entries[4].value as HeartRateVariability).samples)
        assertEquals(listOf(Sample(1795834573390L, 97.0), Sample(1795835781561L, 98.0)), (entries[5].value as OxygenSaturation).samples)
        assertEquals("a zero is no measurement", listOf(Sample(1795834680000L, 13.5), Sample(1795834740000L, 14.0)), (entries[6].value as RespiratoryRate).samples)
        val skin = entries[7].value as SkinTemperature
        assertEquals(35.0, skin.meanCelsius, 0.0)
        assertEquals(listOf(Sample(1795834620000L, 34.880024), Sample(1795834680000L, 34.885494)), skin.samples)
        assertEquals(SleepSession(1795833420000L, 1795863720000L), entries[8].value)

        val training = entries[9].value as Workout
        assertEquals(11007, training.typeCode)
        assertEquals(110.66000366210938, training.kilocalories!!, 0.0)
        assertEquals(listOf(HeartRateSample(1794852821031L, 97), HeartRateSample(1794852823031L, 96)), training.heartRate)

        assertEquals(FloorsClimbed(1795388400075L, 1795416931000L, 1.0), entries[10].value)
        assertEquals(Weight(1727446064788L, 79.8322525024414, 29.687076568603516, 1582.0), entries[11].value)
        assertEquals(Height(1727446011599L, 170.17999267578125), entries[12].value)
    }

    @Test
    fun theDeletionsAndTheDevice() {
        val deletions = HealthRows.deletions(chunk)
        assertEquals(1, deletions.size)
        assertEquals("com.samsung.shealth.service_preferences", deletions[0].dataType)
        assertEquals("abad26d7-5ac6-415e-8e4e-7aa3f9e24273", deletions[0].dataUuid)
        assertEquals(1795971407745L, HealthBodies.lastSyncTime(chunk))
        assertTrue(HealthBodies.isLastChunk(chunk))
        assertEquals(14, HealthRows.tables(chunk).size)
    }

    private fun body(json: String): com.google.gson.JsonElement = JsonParser.parseString(json)

    @Test
    fun rowsItCannotReadAreLeftOut() {
        assertEquals(0, HealthRows.entries(null).size)
        assertEquals(0, HealthRows.entries(body("""[{"message_info":[{"action":"SYNC_DATA"}]}]""")).size)
        assertEquals(0, HealthRows.entries(body("""[{"com.samsung.shealth.tracker.pedometer_step_count":[{"start_time":5,"end_time":6,"count":3}]}]""")).size)
        assertEquals(0, HealthRows.entries(body("""[{"com.samsung.shealth.tracker.pedometer_step_count":[{"datauuid":"a","start_time":9,"end_time":6,"count":3}]}]""")).size)
        assertEquals(0, HealthRows.entries(body("""[{"com.samsung.shealth.sleep":[{"datauuid":"a","start_time":6,"end_time":6}]}]""")).size)
        assertEquals(0, HealthRows.entries(body("""[{"com.samsung.shealth.tracker.heart_rate":[{"datauuid":"a","start_time":6,"end_time":9,"heart_rate":0}]}]""")).size)
        assertEquals(0, HealthRows.entries(body("""[{"com.samsung.shealth.tracker.heart_rate":[{"datauuid":"","heart_rate":70}]}]""")).size)
        assertEquals(0, HealthRows.entries(body("""[{"unknown.table":[{"datauuid":"a","start_time":6,"end_time":9}]}]""")).size)
        assertEquals(0, HealthRows.entries(body("""[{"com.samsung.shealth.tracker.pedometer_step_count":[{"datauuid":"a","start_time":6,"end_time":9}]}]""")).size)
        assertEquals(1, HealthRows.entries(chunk("com.samsung.shealth.tracker.pedometer_step_count" to "[$steps]")).size)
        assertEquals(0, HealthRows.deletions(body("""[{"deleted_data":[{"data_type":"x"}]}]""")).size)
        assertEquals(0, HealthRows.tables(body("\"text\"")).size)
        assertEquals(2, HealthRows.tables(body("""[{"a":[1]},{"b":[]}]""")).size)
        assertEquals(0, HealthRows.tables(body("""[{"a":[1]},{"b":[]}]""")).sumOf { it.second.size })
    }
}
