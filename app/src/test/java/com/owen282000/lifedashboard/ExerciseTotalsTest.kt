package com.owen282000.lifedashboard

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.owen282000.lifedashboard.ExerciseSupport.putExercise
import com.owen282000.lifedashboard.ExerciseSupport.toAggregateRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * A session's own active calories and distance: only what the app that wrote the session
 * recorded during it, one call per session, and a field left out rather than 0 when there is
 * no permission, no record or a total of 0.
 */
class ExerciseTotalsTest {

    private val start = Instant.parse("2026-10-04T07:00:00Z")
    private val watch = "com.example.watch"
    private val phone = "com.example.phone"
    private val readKcal = HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class)
    private val readMeters = HealthPermission.getReadPermission(DistanceRecord::class)
    private val both = setOf(readKcal, readMeters)
    private val sending = setOf(HealthDataType.EXERCISE, HealthDataType.ACTIVE_CALORIES, HealthDataType.DISTANCE)

    private fun minutes(n: Long): Instant = start.plusSeconds(60 * n)

    private fun run(source: String? = watch, from: Long = 0, to: Long = 60) =
        ExerciseData("56", minutes(from), minutes(to), Duration.ofMinutes(to - from), source, "uuid-$from")

    /**
     * Stands in for Health Connect's aggregate call: totals the records of the asked app that
     * fall inside the asked range, and has no value for a metric without a record, as the real
     * one has none.
     */
    private class FakeHealthConnect {
        data class Entry(val source: String, val start: Instant, val end: Instant, val kcal: Double? = null, val meters: Double? = null)

        val entries = mutableListOf<Entry>()
        val queries = mutableListOf<ExerciseTotalsQuery>()
        var failure: Exception? = null

        fun aggregate(query: ExerciseTotalsQuery): ExerciseTotals {
            queries += query
            failure?.let { throw it }
            val inside = entries.filter { it.source == query.source && !it.start.isBefore(query.start) && !it.end.isAfter(query.end) }
            return ExerciseTotals(
                kcal = inside.mapNotNull { it.kcal }.takeIf { it.isNotEmpty() }?.sum(),
                meters = inside.mapNotNull { it.meters }.takeIf { it.isNotEmpty() }?.sum()
            )
        }
    }

    private fun json(session: ExerciseData): JsonObject = buildJsonObject { putExercise(session) }

    @Test
    fun onlyTheAppThatWroteTheSessionCounts() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(60), kcal = 600.0, meters = 10_000.0)
        hc.entries += FakeHealthConnect.Entry(phone, minutes(0), minutes(60), kcal = 550.0, meters = 9_800.0)

        val session = ExerciseSupport.withTotals(listOf(run(source = watch)), both, sending, aggregate = hc::aggregate).single()

        assertEquals(600.0, session.kcal!!, 1e-9)
        assertEquals(10_000.0, session.meters!!, 1e-9)
        val obj = json(session)
        assertEquals(600.0, obj.getValue("kcal").jsonPrimitive.double, 1e-9)
        assertEquals(10_000.0, obj.getValue("meters").jsonPrimitive.double, 1e-9)
    }

    @Test
    fun theRequestFiltersOnTheSessionsAppAndItsStartAndEnd() {
        val query = ExerciseSupport.totalsQuery(run(source = watch, from = 5, to = 35), both, sending)!!
        assertEquals(ExerciseTotalsQuery(minutes(5), minutes(35), watch, kcal = true, meters = true), query)
        assertEquals(
            AggregateRequest(
                metrics = setOf(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL, DistanceRecord.DISTANCE_TOTAL),
                timeRangeFilter = TimeRangeFilter.between(minutes(5), minutes(35)),
                dataOriginFilter = setOf(DataOrigin(watch))
            ),
            query.toAggregateRequest()
        )
    }

    @Test
    fun bothTotalsOfASessionCostOneCall() = runTest {
        val hc = FakeHealthConnect()
        val sessions = listOf(run(from = 0, to = 30), run(from = 60, to = 90), run(from = 120, to = 150))
        ExerciseSupport.withTotals(sessions, both, sending, aggregate = hc::aggregate)
        assertEquals(3, hc.queries.size)
    }

    @Test
    fun withoutAReadPermissionItsFieldIsLeftOut() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(60), kcal = 600.0, meters = 10_000.0)

        val onlyDistance = ExerciseSupport.withTotals(listOf(run()), setOf(readMeters), sending, aggregate = hc::aggregate).single()
        assertNull(onlyDistance.kcal)
        assertEquals(10_000.0, onlyDistance.meters!!, 1e-9)
        assertFalse("active calories were not asked for", hc.queries.single().kcal)
        assertEquals(setOf(DistanceRecord.DISTANCE_TOTAL), metricsOf(hc.queries.single()))
        assertFalse("kcal" in json(onlyDistance))
        assertTrue("meters" in json(onlyDistance))

        val onlyCalories = ExerciseSupport.withTotals(listOf(run()), setOf(readKcal), sending, aggregate = hc::aggregate).single()
        assertEquals(600.0, onlyCalories.kcal!!, 1e-9)
        assertNull(onlyCalories.meters)
        assertFalse("meters" in json(onlyCalories))
    }

    @Test
    fun aTypeSwitchedOffIsLeftOutAlsoWithItsPermission() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(60), kcal = 600.0, meters = 10_000.0)

        val noCalories = setOf(HealthDataType.EXERCISE, HealthDataType.DISTANCE)
        val onlyDistance = ExerciseSupport.withTotals(listOf(run()), both, noCalories, aggregate = hc::aggregate).single()
        assertNull(onlyDistance.kcal)
        assertEquals(10_000.0, onlyDistance.meters!!, 1e-9)
        assertEquals(setOf(DistanceRecord.DISTANCE_TOTAL), metricsOf(hc.queries.single()))
        assertFalse("kcal" in json(onlyDistance))

        hc.queries.clear()
        val noDistance = setOf(HealthDataType.EXERCISE, HealthDataType.ACTIVE_CALORIES)
        val onlyCalories = ExerciseSupport.withTotals(listOf(run()), both, noDistance, aggregate = hc::aggregate).single()
        assertEquals(600.0, onlyCalories.kcal!!, 1e-9)
        assertNull(onlyCalories.meters)
        assertEquals(setOf(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL), metricsOf(hc.queries.single()))
        assertFalse("meters" in json(onlyCalories))
    }

    @Test
    fun withBothTypesSwitchedOffNothingIsAskedAndTheSessionReadsAsBefore() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(60), kcal = 600.0, meters = 10_000.0)

        val session = ExerciseSupport.withTotals(listOf(run()), both, setOf(HealthDataType.EXERCISE), aggregate = hc::aggregate).single()

        assertEquals(run(), session)
        assertTrue("no call when neither type is sent", hc.queries.isEmpty())
        assertNull(ExerciseSupport.totalsQuery(run(), both, setOf(HealthDataType.EXERCISE)))
    }

    @Test
    fun aTypeSwitchedOnStillNeedsItsPermission() {
        val query = ExerciseSupport.totalsQuery(run(), setOf(readMeters), sending)!!
        assertFalse(query.kcal)
        assertTrue(query.meters)
        assertNull(ExerciseSupport.totalsQuery(run(), emptySet(), sending))
    }

    @Test
    fun withoutEitherPermissionNothingIsAskedAndTheSessionReadsAsBefore() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(60), kcal = 600.0, meters = 10_000.0)
        val other = HealthPermission.getReadPermission(androidx.health.connect.client.records.ExerciseSessionRecord::class)

        val session = ExerciseSupport.withTotals(listOf(run()), setOf(other), sending, aggregate = hc::aggregate).single()

        assertTrue("no call without a permission", hc.queries.isEmpty())
        assertEquals(setOf("type", "name", "start_time", "end_time", "duration_seconds", "uuid", "source"), json(session).keys)
    }

    @Test
    fun aSessionWithoutRecordsLeavesTheFieldsOutInsteadOfSendingZero() = runTest {
        val hc = FakeHealthConnect()
        // The phone counted the hour, the watch that wrote the session recorded nothing.
        hc.entries += FakeHealthConnect.Entry(phone, minutes(0), minutes(60), kcal = 550.0, meters = 9_800.0)

        val session = ExerciseSupport.withTotals(listOf(run(source = watch)), both, sending, aggregate = hc::aggregate).single()

        assertEquals(1, hc.queries.size)
        assertNull(session.kcal)
        assertNull(session.meters)
        val obj = json(session)
        assertFalse("kcal" in obj)
        assertFalse("meters" in obj)
    }

    @Test
    fun oneTotalWithoutRecordsIsLeftOutNextToTheOther() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(40), kcal = 310.0)

        val obj = json(ExerciseSupport.withTotals(listOf(run()), both, sending, aggregate = hc::aggregate).single())

        assertEquals(310.0, obj.getValue("kcal").jsonPrimitive.double, 1e-9)
        assertFalse("a strength workout has no distance", "meters" in obj)
    }

    @Test
    fun aTotalOfZeroOrLessIsLeftOut() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(60), kcal = 0.0, meters = -3.0)
        val obj = json(ExerciseSupport.withTotals(listOf(run()), both, sending, aggregate = hc::aggregate).single())
        assertFalse("kcal" in obj)
        assertFalse("meters" in obj)

        // What rounds to 0 is 0.
        val tiny = FakeHealthConnect()
        tiny.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(60), kcal = 0.004, meters = 0.0004)
        val rounded = json(ExerciseSupport.withTotals(listOf(run()), both, sending, aggregate = tiny::aggregate).single())
        assertFalse("kcal" in rounded)
        assertFalse("meters" in rounded)
    }

    @Test
    fun caloriesGoOutWithTwoDecimalsAndMetersWithThree() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(60), kcal = 612.3456789, meters = 10_240.12345678)
        val obj = json(ExerciseSupport.withTotals(listOf(run()), both, sending, aggregate = hc::aggregate).single())
        assertEquals("612.35", obj.getValue("kcal").jsonPrimitive.content)
        assertEquals("10240.123", obj.getValue("meters").jsonPrimitive.content)
    }

    @Test
    fun aSessionWithoutASourceOrWithoutALengthIsNotAsked() = runTest {
        val hc = FakeHealthConnect()
        val sessions = listOf(run(source = null), run(source = ""), run(from = 10, to = 10))
        assertEquals(sessions, ExerciseSupport.withTotals(sessions, both, sending, aggregate = hc::aggregate))
        assertTrue(hc.queries.isEmpty())
    }

    @Test
    fun aFailedCallSendsTheSessionsLeftWithoutTotals() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(30), kcal = 300.0)
        hc.entries += FakeHealthConnect.Entry(watch, minutes(60), minutes(90), kcal = 200.0)
        val sessions = listOf(run(from = 0, to = 30), run(from = 60, to = 90), run(from = 120, to = 150))
        var calls = 0

        val result = ExerciseSupport.withTotals(sessions, both, sending) { query ->
            if (++calls == 2) throw HealthConnectTimeoutException("a workout's totals", 10_000L)
            hc.aggregate(query)
        }

        assertEquals(listOf(300.0, null, null), result.map { it.kcal })
        assertEquals("no call after the one that failed", 2, calls)
    }

    @Test
    fun aRefusalForTheQuotaIsThrownSoTheSessionsAreReadAgain() = runTest {
        val hc = FakeHealthConnect().apply { failure = IllegalStateException("API call quota exceeded") }
        try {
            ExerciseSupport.withTotals(listOf(run()), both, sending, aggregate = hc::aggregate)
            fail("the quota error should come out")
        } catch (e: IllegalStateException) {
            assertTrue(ResilientReadLogic.isQuotaError(e))
        }
    }

    @Test
    fun aCancellationIsNotSwallowed() = runTest {
        try {
            ExerciseSupport.withTotals(listOf(run()), both, sending) { throw CancellationException("stopped") }
            fail("the cancellation should come out")
        } catch (e: CancellationException) {
            assertEquals("stopped", e.message)
        }
    }

    @Test
    fun aReadStepThatRanLongStopsAsking() = runTest {
        val hc = FakeHealthConnect()
        hc.entries += FakeHealthConnect.Entry(watch, minutes(0), minutes(30), kcal = 300.0)
        hc.entries += FakeHealthConnect.Entry(watch, minutes(60), minutes(90), kcal = 200.0)
        val sessions = listOf(run(from = 0, to = 30), run(from = 60, to = 90))

        val result = ExerciseSupport.withTotals(sessions, both, sending, withinBudget = { hc.queries.isEmpty() }, aggregate = hc::aggregate)

        assertEquals(listOf(300.0, null), result.map { it.kcal })
        assertEquals(1, hc.queries.size)
    }

    @Test
    fun theTotalsSitAfterTheSourceAndBeforeTheArrays() {
        val session = run().copy(kcal = 612.4, meters = 10_240.0, laps = listOf(ExerciseLapData(minutes(0), minutes(5), 1000.0)))
        assertEquals(listOf("source", "kcal", "meters", "laps"), json(session).keys.toList().takeLast(4))
    }

    @Test
    fun kcalAndMetersAreOptionalNumbersInThePublishedSchema() {
        val schema = Json.parseToJsonElement(File("../docs/webhook-schema.json").readText()).jsonObject
        val items = schema.getValue("properties").jsonObject.getValue("exercise").jsonObject.getValue("items").jsonObject
        val properties = items.getValue("properties").jsonObject
        val required = items.getValue("required").toString()
        for (key in listOf("kcal", "meters")) {
            assertEquals("number", properties.getValue(key).jsonObject.getValue("type").jsonPrimitive.content)
            assertFalse("$key must stay optional", "\"$key\"" in required)
        }
    }

    /** The metrics a query asks Health Connect for, read back through an equal request. */
    private fun metricsOf(query: ExerciseTotalsQuery) =
        listOf(
            setOf(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL),
            setOf(DistanceRecord.DISTANCE_TOTAL),
            setOf(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL, DistanceRecord.DISTANCE_TOTAL)
        ).single { metrics ->
            query.toAggregateRequest() == AggregateRequest(metrics, TimeRangeFilter.between(query.start, query.end), setOf(DataOrigin(query.source)))
        }
}
