package com.owen282000.lifedashboard

import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Instant

/** Floors climbed over a stretch of time; Health Connect holds the count as a decimal number. */
data class FloorsClimbedData(
    val floors: Double,
    val startTime: Instant,
    val endTime: Instant,
    val source: String? = null,
    val uuid: String? = null
)

data class ElevationGainedData(
    val meters: Double,
    val startTime: Instant,
    val endTime: Instant,
    val source: String? = null,
    val uuid: String? = null
)

data class WheelchairPushesData(
    val count: Long,
    val startTime: Instant,
    val endTime: Instant,
    val source: String? = null,
    val uuid: String? = null
)

/** One sample of a PowerRecord, like a speed sample. */
data class PowerData(
    val watts: Double,
    val time: Instant,
    val source: String? = null,
    val uuid: String? = null
)

/** One sample of a CyclingPedalingCadenceRecord, in revolutions per minute. */
data class CyclingPedalingCadenceData(
    val rpm: Double,
    val time: Instant,
    val source: String? = null,
    val uuid: String? = null
)

/** One sample of a StepsCadenceRecord, in steps per minute. */
data class StepsCadenceData(
    val stepsPerMinute: Double,
    val time: Instant,
    val source: String? = null,
    val uuid: String? = null
)

/**
 * Floors climbed, elevation gained, wheelchair pushes, power and the two cadences: record to
 * payload mapping. The first three are interval records with one number, like steps and
 * distance; the last three hold many samples per record and go out one object per sample, like
 * speed. Kept out of HealthConnectManager and HealthSyncManager so the JSON writer can be unit
 * tested without Android, like ExerciseSupport.
 */
object ActivityMetricsSupport {

    /** The sample types' uuid: `<record id>#<sample time in epoch milliseconds>`. */
    fun sampleUuid(recordId: String, time: Instant): String = "$recordId#${time.toEpochMilli()}"

    fun FloorsClimbedRecord.toFloorsClimbedData() =
        FloorsClimbedData(floors, startTime, endTime, metadata.dataOrigin.packageName, metadata.id)

    fun ElevationGainedRecord.toElevationGainedData() =
        ElevationGainedData(elevation.inMeters, startTime, endTime, metadata.dataOrigin.packageName, metadata.id)

    fun WheelchairPushesRecord.toWheelchairPushesData() =
        WheelchairPushesData(count, startTime, endTime, metadata.dataOrigin.packageName, metadata.id)

    /**
     * The six arrays, each left out when it is empty or when [isBucketed] says the series goes
     * out as buckets under the same key.
     */
    fun JsonObjectBuilder.putActivityMetrics(data: HealthData, isBucketed: (String) -> Boolean = { false }) {
        interval("floors_climbed", data.floorsClimbed, isBucketed, data, { it.startTime }, { it.endTime }, { it.uuid }, { it.source }) {
            put("floors", it.floors)
        }
        interval("elevation_gained", data.elevationGained, isBucketed, data, { it.startTime }, { it.endTime }, { it.uuid }, { it.source }) {
            put("meters", it.meters)
        }
        interval("wheelchair_pushes", data.wheelchairPushes, isBucketed, data, { it.startTime }, { it.endTime }, { it.uuid }, { it.source }) {
            put("count", it.count)
        }
        sample("power", data.power, isBucketed, data, { it.time }, { it.uuid }, { it.source }) {
            put("watts", it.watts)
        }
        sample("cycling_pedaling_cadence", data.cyclingPedalingCadence, isBucketed, data, { it.time }, { it.uuid }, { it.source }) {
            put("rpm", it.rpm)
        }
        sample("steps_cadence", data.stepsCadence, isBucketed, data, { it.time }, { it.uuid }, { it.source }) {
            put("steps_per_minute", it.stepsPerMinute)
        }
    }

    private fun <T> JsonObjectBuilder.interval(
        key: String,
        items: List<T>,
        isBucketed: (String) -> Boolean,
        data: HealthData,
        start: (T) -> Instant,
        end: (T) -> Instant,
        uuid: (T) -> String?,
        source: (T) -> String?,
        value: JsonObjectBuilder.(T) -> Unit
    ) {
        if (items.isEmpty() || isBucketed(key)) return
        putJsonArray(key) {
            items.forEach { item ->
                addJsonObject {
                    value(item)
                    put("start_time", start(item).toString())
                    put("end_time", end(item).toString())
                    putIdentity(data, uuid(item), source(item))
                }
            }
        }
    }

    private fun <T> JsonObjectBuilder.sample(
        key: String,
        items: List<T>,
        isBucketed: (String) -> Boolean,
        data: HealthData,
        time: (T) -> Instant,
        uuid: (T) -> String?,
        source: (T) -> String?,
        value: JsonObjectBuilder.(T) -> Unit
    ) {
        if (items.isEmpty() || isBucketed(key)) return
        putJsonArray(key) {
            items.forEach { item ->
                addJsonObject {
                    value(item)
                    put("time", time(item).toString())
                    putIdentity(data, uuid(item), source(item))
                }
            }
        }
    }

    /** `uuid`, the record's `metadata` when the read kept it, and `source`, as every record carries them. */
    private fun JsonObjectBuilder.putIdentity(data: HealthData, uuid: String?, source: String?) {
        uuid?.let { u ->
            put("uuid", u)
            data.recordMeta[u.substringBefore('#')]?.let { put("metadata", it.toJson()) }
        }
        source?.let { put("source", it) }
    }
}
