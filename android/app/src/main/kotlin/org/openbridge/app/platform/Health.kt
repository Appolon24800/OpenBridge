package org.openbridge.app.platform

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.openbridge.app.Platform
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.reflect.KClass

/**
 * Health Connect. Its client suspends; these calls block the calling thread instead, which is always a
 * worker of Rust.
 */
internal object Health {
    /** Records per call to Health Connect, which takes a call whole or not at all. */
    private const val BATCH = 100

    /** The client of a phone that has Health Connect. It throws on one that has not. */
    private val client: HealthConnectClient by lazy { HealthConnectClient.getOrCreate(Platform.context) }

    fun status(): String {
        val sdk = HealthConnectClient.getSdkStatus(Platform.context)
        val available = sdk == HealthConnectClient.SDK_AVAILABLE
        val needed = permissions()
        return jsonObject(
            "provider" to when (sdk) {
                HealthConnectClient.SDK_AVAILABLE -> "available"
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "update"
                else -> "missing"
            },
            "granted" to if (available) granted(needed) else 0,
            "needed" to needed.size,
            "skinTemperature" to hasSkinTemperature(),
        ).toString()
    }

    /** The write permission of every record type this phone's Health Connect has. */
    fun permissions(): Set<String> = supportedTypes().mapTo(LinkedHashSet()) { HealthPermission.getWritePermission(it) }

    /**
     * Inserts the records and answers their ids in the same order. A record Health Connect refuses, such
     * as one with a value out of range, has null. When Health Connect itself fails, `error` says why and
     * `ids` still names what went in before.
     */
    fun insert(records: String): String {
        val given = JSONArray(records).objects().map { runCatchingRefusal { healthRecord(it) } }
        val ids = arrayOfNulls<String>(given.size)
        val error = failureOf {
            for (batch in given.indices.filter { given[it] != null }.chunked(BATCH)) {
                insertBatch(batch.map { it to given[it]!! }, ids)
            }
        }
        return jsonObject("ids" to jsonArray(ids.asList()), "error" to error).toString()
    }

    /** Records that are gone already count as deleted. */
    fun delete(type: String, ids: String): String {
        val recordType = RECORD_TYPES[type] ?: throw IllegalArgumentException("Unknown record type: $type")
        val list = JSONArray(ids).strings()
        return answer { runCatchingRefusal { client.deleteRecords(recordType, list, emptyList()) } }
    }

    /** Removes every record of this app. Health Connect lets an app delete only its own. */
    fun deleteAll(): String = answer {
        val everything = TimeRangeFilter.before(Instant.now().plus(1, ChronoUnit.DAYS))
        for (type in supportedTypes()) client.deleteRecords(type, everything)
    }

    /** One refused record refuses the whole batch, so the batch is then offered record by record. */
    private suspend fun insertBatch(batch: List<Pair<Int, Record>>, ids: Array<String?>) {
        val inserted = runCatchingRefusal { client.insertRecords(batch.map { it.second }).recordIdsList }
        if (inserted != null) {
            batch.forEachIndexed { place, (index, _) -> ids[index] = inserted[place] }
        } else if (batch.size > 1) {
            for (one in batch) insertBatch(listOf(one), ids)
        }
    }

    private fun supportedTypes(): List<KClass<out Record>> {
        val skinTemperature = hasSkinTemperature()
        return RECORD_TYPES.values.filter { it != SkinTemperatureRecord::class || skinTemperature }
    }

    /** True when the Health Connect of this phone takes skin temperature (Android 16 QPR2 and later). */
    private fun hasSkinTemperature(): Boolean = runCatching {
        client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
    }.getOrDefault(false)

    private fun granted(needed: Set<String>): Int =
        runBlocking { client.permissionController.getGrantedPermissions() }.count { it in needed }

    private fun answer(action: suspend () -> Unit): String = jsonObject("error" to failureOf(action)).toString()

    /** The error that ended [action], as a text, or null. */
    private fun failureOf(action: suspend () -> Unit): String? = try {
        runBlocking { action() }
        null
    } catch (e: Exception) {
        e.toString()
    }

    /** Null when Health Connect refuses the values: it throws IllegalArgumentException for that and nothing else. */
    private inline fun <T> runCatchingRefusal(action: () -> T): T? = try {
        action()
    } catch (_: IllegalArgumentException) {
        null
    }
}
