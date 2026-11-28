package com.owen282000.lifedashboard

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.CyclingPedalingCadenceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Power
import com.owen282000.lifedashboard.ActivityMetricsSupport.putActivityMetrics
import com.owen282000.lifedashboard.ActivityMetricsSupport.toElevationGainedData
import com.owen282000.lifedashboard.ActivityMetricsSupport.toFloorsClimbedData
import com.owen282000.lifedashboard.ActivityMetricsSupport.toWheelchairPushesData
import io.github.optimumcode.json.schema.JsonSchema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneOffset

/**
 * Floors climbed, elevation gained, wheelchair pushes, power and the two cadences, from a Health
 * Connect record to the payload: what is read out of a record, the keys it goes out under, how a
 * deletion names it, and that the published schema accepts all of it.
 */
class ActivityMetricsPayloadTest {

    private val start = Instant.parse("2026-11-14T07:00:00Z")
    private val plus1 = ZoneOffset.ofHours(1)
    private val watch = Device(manufacturer = "Test", model = "Unit Watch", type = Device.TYPE_WATCH)

    private fun minutes(n: Long): Instant = start.plusSeconds(60 * n)

    private val schema = JsonSchema.fromDefinition(File("../docs/webhook-schema.json").readText())

    /** A whole payload around [content], checked against docs/webhook-schema.json. */
    private fun schemaErrors(content: JsonObject): List<String> {
        val payload = buildJsonObject {
            put("timestamp", start.toString())
            put("app_version", "1.36.0")
            put("source", "health_connect")
            content.forEach { (key, value) -> put(key, value) }
        }
        val errors = mutableListOf<String>()
        schema.validate(payload) { errors += "${it.objectPath}: ${it.message}" }
        return errors
    }

    private fun payload(data: HealthData, bucketed: Set<String> = emptySet()) =
        buildJsonObject { putActivityMetrics(data) { it in bucketed } }

    private val data = HealthData(
        floorsClimbed = listOf(FloorsClimbedData(3.0, start, minutes(10), "com.example.watch", "floors-1")),
        elevationGained = listOf(ElevationGainedData(42.5, start, minutes(30), "com.example.watch", "elevation-1")),
        wheelchairPushes = listOf(WheelchairPushesData(118, start, minutes(15), "com.example.chair", "pushes-1")),
        power = listOf(
            PowerData(212.0, minutes(1), "com.example.bike", "power-1#${minutes(1).toEpochMilli()}"),
            PowerData(236.5, minutes(2), "com.example.bike", "power-1#${minutes(2).toEpochMilli()}")
        ),
        cyclingPedalingCadence = listOf(CyclingPedalingCadenceData(86.0, minutes(1), "com.example.bike", "cadence-1#${minutes(1).toEpochMilli()}")),
        stepsCadence = listOf(StepsCadenceData(168.0, minutes(1), "com.example.watch", "steps-cadence-1#${minutes(1).toEpochMilli()}"))
    )

    @Test
    fun `an interval record is read with its value, its times and its source`() {
        val floors = FloorsClimbedRecord(start, plus1, minutes(10), plus1, 3.0, Metadata.autoRecorded(watch))
        assertEquals(FloorsClimbedData(3.0, start, minutes(10), "", ""), floors.toFloorsClimbedData())

        val elevation = ElevationGainedRecord(start, plus1, minutes(30), plus1, Length.meters(42.5), Metadata.autoRecorded(watch))
        assertEquals(ElevationGainedData(42.5, start, minutes(30), "", ""), elevation.toElevationGainedData())

        val pushes = WheelchairPushesRecord(start, plus1, minutes(15), plus1, 118, Metadata.autoRecorded(watch))
        assertEquals(WheelchairPushesData(118, start, minutes(15), "", ""), pushes.toWheelchairPushesData())
    }

    @Test
    fun `floors climbed go out under the keys agreed with the iPhone app`() {
        val floors = payload(data).getValue("floors_climbed").jsonArray.single().jsonObject
        assertEquals(setOf("floors", "start_time", "end_time", "uuid", "source"), floors.keys)
        assertEquals(3.0, floors.getValue("floors").jsonPrimitive.double, 1e-9)
        assertEquals("2026-11-14T07:00:00Z", floors.getValue("start_time").jsonPrimitive.content)
        assertEquals("2026-11-14T07:10:00Z", floors.getValue("end_time").jsonPrimitive.content)
        assertEquals("floors-1", floors.getValue("uuid").jsonPrimitive.content)
        assertEquals("com.example.watch", floors.getValue("source").jsonPrimitive.content)
    }

    @Test
    fun `elevation is in meters and wheelchair pushes are a count`() {
        val json = payload(data)
        val elevation = json.getValue("elevation_gained").jsonArray.single().jsonObject
        assertEquals(setOf("meters", "start_time", "end_time", "uuid", "source"), elevation.keys)
        assertEquals(42.5, elevation.getValue("meters").jsonPrimitive.double, 1e-9)
        val pushes = json.getValue("wheelchair_pushes").jsonArray.single().jsonObject
        assertEquals(setOf("count", "start_time", "end_time", "uuid", "source"), pushes.keys)
        assertEquals(118, pushes.getValue("count").jsonPrimitive.long)
    }

    @Test
    fun `power and the cadences go out one object per sample`() {
        val json = payload(data)
        val power = json.getValue("power").jsonArray.map { it.jsonObject }
        assertEquals(listOf(212.0, 236.5), power.map { it.getValue("watts").jsonPrimitive.double })
        assertEquals(setOf("watts", "time", "uuid", "source"), power.first().keys)
        assertEquals("2026-11-14T07:01:00Z", power.first().getValue("time").jsonPrimitive.content)
        assertEquals("power-1#${minutes(1).toEpochMilli()}", power.first().getValue("uuid").jsonPrimitive.content)

        val cycling = json.getValue("cycling_pedaling_cadence").jsonArray.single().jsonObject
        assertEquals(setOf("rpm", "time", "uuid", "source"), cycling.keys)
        assertEquals(86.0, cycling.getValue("rpm").jsonPrimitive.double, 1e-9)

        val steps = json.getValue("steps_cadence").jsonArray.single().jsonObject
        assertEquals(setOf("steps_per_minute", "time", "uuid", "source"), steps.keys)
        assertEquals(168.0, steps.getValue("steps_per_minute").jsonPrimitive.double, 1e-9)
    }

    @Test
    fun `a sample's uuid is the record id and the sample time`() {
        assertEquals("abc#${start.toEpochMilli()}", ActivityMetricsSupport.sampleUuid("abc", start))
    }

    @Test
    fun `a type without records sends no array`() {
        assertEquals(emptySet<String>(), payload(HealthData()).keys)
        assertEquals(setOf("power"), payload(HealthData(power = data.power)).keys)
    }

    @Test
    fun `a bucketed series leaves its raw records out`() {
        val json = payload(data, bucketed = setOf("floors_climbed", "power"))
        assertFalse("floors_climbed" in json)
        assertFalse("power" in json)
        assertTrue("elevation_gained" in json)
        assertTrue("steps_cadence" in json)
    }

    @Test
    fun `record metadata sits after the uuid, and a sample carries its record's`() {
        val floorsRecord = FloorsClimbedRecord(start, plus1, minutes(10), plus1, 3.0, Metadata.autoRecorded(watch, "floors-client-1", 2))
        val powerRecord = PowerRecord(
            start, plus1, minutes(2), plus1,
            listOf(PowerRecord.Sample(minutes(1), Power.watts(212.0))),
            Metadata.activelyRecorded(watch)
        )
        val withMeta = data.copy(recordMeta = mapOf("floors-1" to RecordMeta.of(floorsRecord), "power-1" to RecordMeta.of(powerRecord)))
        val json = payload(withMeta)

        val floors = json.getValue("floors_climbed").jsonArray.single().jsonObject
        assertEquals(listOf("floors", "start_time", "end_time", "uuid", "metadata", "source"), floors.keys.toList())
        val floorsMeta = floors.getValue("metadata").jsonObject
        assertEquals("floors-client-1", floorsMeta.getValue("client_record_id").jsonPrimitive.content)
        assertEquals("+01:00", floorsMeta.getValue("start_zone_offset").jsonPrimitive.content)
        assertEquals("+01:00", floorsMeta.getValue("end_zone_offset").jsonPrimitive.content)

        val power = json.getValue("power").jsonArray.map { it.jsonObject }
        power.forEach { assertEquals("active", it.getValue("metadata").jsonObject.getValue("recording_method").jsonPrimitive.content) }
        assertFalse("no metadata was kept for it", "metadata" in json.getValue("steps_cadence").jsonArray.single().jsonObject)
        assertEquals(emptyList<String>(), schemaErrors(json))
    }

    @Test
    fun `every sample record has interval offsets in its metadata`() {
        val cadence = CyclingPedalingCadenceRecord(
            start, plus1, minutes(2), ZoneOffset.ofHours(2),
            listOf(CyclingPedalingCadenceRecord.Sample(minutes(1), 86.0)),
            Metadata.autoRecorded(watch)
        )
        val steps = StepsCadenceRecord(
            start, plus1, minutes(2), ZoneOffset.ofHours(2),
            listOf(StepsCadenceRecord.Sample(minutes(1), 168.0)),
            Metadata.autoRecorded(watch)
        )
        val elevation = ElevationGainedRecord(start, plus1, minutes(30), ZoneOffset.ofHours(2), Length.meters(42.5), Metadata.autoRecorded(watch))
        val pushes = WheelchairPushesRecord(start, plus1, minutes(15), ZoneOffset.ofHours(2), 118, Metadata.autoRecorded(watch))
        listOf(cadence, steps, elevation, pushes).forEach { record ->
            val meta = RecordMeta.of(record).toJson()
            assertEquals("${record::class.simpleName}", "+01:00", meta.getValue("start_zone_offset").jsonPrimitive.content)
            assertEquals("${record::class.simpleName}", "+02:00", meta.getValue("end_zone_offset").jsonPrimitive.content)
        }
    }

    @Test
    fun `the published schema accepts the records of every type`() {
        assertEquals(emptyList<String>(), schemaErrors(payload(data)))
    }

    @Test
    fun `the published schema refuses a record without its value`() {
        val broken = buildJsonObject {
            putJsonArray("floors_climbed") {
                add(buildJsonObject { put("start_time", start.toString()); put("end_time", minutes(10).toString()) })
            }
        }
        assertTrue(schemaErrors(broken).isNotEmpty())
    }

    @Test
    fun `a deletion names the array the record arrived in`() {
        val keys = mapOf(
            HealthDataType.FLOORS_CLIMBED to "floors_climbed",
            HealthDataType.ELEVATION_GAINED to "elevation_gained",
            HealthDataType.WHEELCHAIR_PUSHES to "wheelchair_pushes",
            HealthDataType.POWER to "power",
            HealthDataType.CYCLING_PEDALING_CADENCE to "cycling_pedaling_cadence",
            HealthDataType.STEPS_CADENCE to "steps_cadence",
            HealthDataType.PLANNED_EXERCISE to "planned_exercise"
        )
        keys.forEach { (type, key) ->
            assertEquals(key, DeletionTracking.payloadKey(type))
            // _diagnostics names a type by its enum name; for these it is the payload key too.
            assertEquals(key, type.name.lowercase())
        }
        val json = payload(data)
        (keys.values - "planned_exercise").forEach { assertTrue("$it is an array of the payload", it in json) }

        // The feed deletes two records; the payload names each under its array, with the record
        // id that the samples of a power record carry before the '#'.
        val summary = DeletionTracking.summary(
            mapOf(
                HealthDataType.FLOORS_CLIMBED to ChangesResult(deleted = listOf(DeletedRecord("floors_climbed", "floors-1")), nextToken = "t1"),
                HealthDataType.POWER to ChangesResult(deleted = listOf(DeletedRecord("power", "power-1")), nextToken = "t2")
            )
        )
        val fields = buildJsonObject { DeletionTracking.payloadFields(summary).forEach { (key, value) -> put(key, value) } }
        val deleted = fields.getValue("deleted_records").jsonArray.map {
            it.jsonObject.getValue("type").jsonPrimitive.content to it.jsonObject.getValue("uuid").jsonPrimitive.content
        }
        assertEquals(listOf("floors_climbed" to "floors-1", "power" to "power-1"), deleted)
        assertTrue(json.getValue("power").jsonArray.all { it.jsonObject.getValue("uuid").jsonPrimitive.content.startsWith("power-1#") })
        assertEquals(emptyList<String>(), schemaErrors(fields))
    }

    @Test
    fun `the cadences read with the permission of the type they belong to`() {
        // Health Connect has no permission of their own for them, so the manifest needs none.
        assertEquals(HealthPermission.getReadPermission(HealthDataType.EXERCISE.recordClass), HealthPermission.getReadPermission(CyclingPedalingCadenceRecord::class))
        assertEquals(HealthPermission.getReadPermission(HealthDataType.STEPS.recordClass), HealthPermission.getReadPermission(StepsCadenceRecord::class))
        assertEquals("android.permission.health.READ_FLOORS_CLIMBED", HealthPermission.getReadPermission(FloorsClimbedRecord::class))
        assertEquals("android.permission.health.READ_ELEVATION_GAINED", HealthPermission.getReadPermission(ElevationGainedRecord::class))
        assertEquals("android.permission.health.READ_WHEELCHAIR_PUSHES", HealthPermission.getReadPermission(WheelchairPushesRecord::class))
        assertEquals("android.permission.health.READ_POWER", HealthPermission.getReadPermission(PowerRecord::class))
    }

    @Test
    fun `daily totals carry floors, elevation and wheelchair pushes next to the others`() {
        val day = DailyTotals(date = "2026-11-14", steps = 9120, floorsClimbed = 14.0, elevationGainedMeters = 131.4, wheelchairPushes = 640)
        val json = day.toJson()
        assertEquals(listOf("date", "steps", "floors_climbed", "elevation_gained_meters", "wheelchair_pushes"), json.keys.toList())
        assertEquals(14.0, json.getValue("floors_climbed").jsonPrimitive.double, 1e-9)
        assertEquals(131.4, json.getValue("elevation_gained_meters").jsonPrimitive.double, 1e-9)
        assertEquals(640, json.getValue("wheelchair_pushes").jsonPrimitive.long)
        assertEquals(emptyList<String>(), schemaErrors(buildJsonObject { putJsonArray("daily_totals") { add(json) } }))

        assertTrue(DailyTotals(date = "2026-11-14").isEmpty)
        assertFalse(DailyTotals(date = "2026-11-14", wheelchairPushes = 0).isEmpty)
        assertEquals(setOf("date", "steps"), DailyTotals(date = "2026-11-14", steps = 10).toJson().keys)
    }

    @Test
    fun `the accumulated types add up in a bucket and the sampled ones average`() {
        val hourly = listOf(
            HealthDataType.FLOORS_CLIMBED, HealthDataType.ELEVATION_GAINED, HealthDataType.WHEELCHAIR_PUSHES,
            HealthDataType.POWER, HealthDataType.CYCLING_PEDALING_CADENCE, HealthDataType.STEPS_CADENCE
        ).associateWith { SeriesResolution.HOURLY }
        val twice = data.copy(floorsClimbed = data.floorsClimbed + FloorsClimbedData(2.0, minutes(20), minutes(25), "com.example.watch", "floors-2"))
        val applied = ResolutionApplier.from(twice, hourly, now = Instant.parse("2026-11-14T12:00:00Z"))

        fun bucket(key: String) = applied.series.getValue(key).jsonArray.single().jsonObject
        assertEquals(5.0, bucket("floors_climbed").getValue("total").jsonPrimitive.double, 1e-9)
        assertEquals(42.5, bucket("elevation_gained").getValue("total").jsonPrimitive.double, 1e-9)
        assertEquals(118.0, bucket("wheelchair_pushes").getValue("total").jsonPrimitive.double, 1e-9)
        assertEquals(224.25, bucket("power").getValue("avg").jsonPrimitive.double, 1e-9)
        assertEquals(236.5, bucket("power").getValue("max").jsonPrimitive.double, 1e-9)
        assertEquals(86.0, bucket("cycling_pedaling_cadence").getValue("avg").jsonPrimitive.double, 1e-9)
        assertEquals(168.0, bucket("steps_cadence").getValue("avg").jsonPrimitive.double, 1e-9)
        assertFalse("an accumulated bucket has no average", "avg" in bucket("floors_climbed"))

        // The buckets replace the raw arrays under the same keys, and the schema takes them.
        val json = buildJsonObject {
            applied.series.forEach { (key, buckets) -> put(key, buckets) }
            putActivityMetrics(twice, applied::isBucketed)
        }
        assertEquals(hourly.keys.map { DeletionTracking.payloadKey(it) }.toSet(), json.keys)
        assertEquals(emptyList<String>(), schemaErrors(json))
    }
}
