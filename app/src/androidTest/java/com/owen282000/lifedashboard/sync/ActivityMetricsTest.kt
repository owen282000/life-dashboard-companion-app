package com.owen282000.lifedashboard.sync

import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.records.CyclingPedalingCadenceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.PlannedExerciseSessionRecord
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.owen282000.lifedashboard.HealthConnectManager
import com.owen282000.lifedashboard.HealthDataType.CYCLING_PEDALING_CADENCE
import com.owen282000.lifedashboard.HealthDataType.ELEVATION_GAINED
import com.owen282000.lifedashboard.HealthDataType.EXERCISE
import com.owen282000.lifedashboard.HealthDataType.FLOORS_CLIMBED
import com.owen282000.lifedashboard.HealthDataType.PLANNED_EXERCISE
import com.owen282000.lifedashboard.HealthDataType.POWER
import com.owen282000.lifedashboard.HealthDataType.STEPS_CADENCE
import com.owen282000.lifedashboard.HealthDataType.WHEELCHAIR_PUSHES
import com.owen282000.lifedashboard.harness.AppStateRule
import com.owen282000.lifedashboard.harness.Conservation
import com.owen282000.lifedashboard.harness.HcFixture
import com.owen282000.lifedashboard.harness.HcFixture.Companion.ago
import com.owen282000.lifedashboard.harness.Receiver
import com.owen282000.lifedashboard.harness.Schema
import com.owen282000.lifedashboard.harness.TestSetup
import com.owen282000.lifedashboard.harness.Witness
import com.owen282000.lifedashboard.harness.arr
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * The seven types added after speed: floors climbed, elevation gained and
 * wheelchair pushes go out like steps, one object per record and a total per day; power and the
 * two cadences like speed, one object per sample; a planned workout with its blocks. A deleted
 * record of each is named under the array it arrived in.
 */
@RunWith(AndroidJUnit4::class)
class ActivityMetricsTest {

    private val receiver = Receiver()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(receiver).around(AppStateRule()).around(Witness.Rule(receiver))

    private val context = TestSetup.context
    private val fixture = HcFixture(context)

    private fun JsonObject.records(key: String) = arr(key).orEmpty().map { it as JsonObject }

    private fun deletions(mark: Int) = Conservation.parse(receiver.since(mark).single().text).records("deleted_records")
        .map { it.getValue("type").jsonPrimitive.content to it.getValue("uuid").jsonPrimitive.content }

    @Test
    fun floorsElevationAndPushesGoOutPerRecordAndPerDay() = runBlocking {
        // The records start half an hour back and the test reads today's totals, so the whole
        // half hour has to fall on today: waiting until 00:03 is not enough here.
        val now = LocalDateTime.now()
        assumeTrue("too close to midnight", now.hour >= 1 && now.isBefore(now.toLocalDate().atTime(23, 50)))
        val types = setOf(FLOORS_CLIMBED, ELEVATION_GAINED, WHEELCHAIR_PUSHES)
        TestSetup.health(receiver, types)
        fixture.assertNoForeignRecords(FloorsClimbedRecord::class, ElevationGainedRecord::class, WheelchairPushesRecord::class)
        // Taken once: a second call a second later would name another moment.
        val start = ago(30)
        val end = ago(25)
        val (floorsId, moreFloorsId, elevationId, pushesId) = fixture.insert(
            fixture.floorsClimbed(3.0, start, end),
            fixture.floorsClimbed(2.0, ago(20), ago(18)),
            fixture.elevationGained(42.5, start, ago(10)),
            fixture.wheelchairPushes(118, start, ago(15))
        )

        TestSetup.syncManager().performSync().getOrThrow()
        val post = receiver.exchanges.last()
        assertEquals(emptyList<String>(), Schema.errors(post.text))
        val payload = Conservation.parse(post.text)

        val floors = payload.records("floors_climbed").associateBy { it.getValue("uuid").jsonPrimitive.content }
        assertEquals(setOf(floorsId, moreFloorsId), floors.keys)
        assertEquals(3.0, floors.getValue(floorsId).getValue("floors").jsonPrimitive.double, 1e-9)
        assertEquals(start.toString(), floors.getValue(floorsId).getValue("start_time").jsonPrimitive.content)
        assertEquals(end.toString(), floors.getValue(floorsId).getValue("end_time").jsonPrimitive.content)
        val elevation = payload.records("elevation_gained").single()
        assertEquals(elevationId, elevation.getValue("uuid").jsonPrimitive.content)
        assertEquals(42.5, elevation.getValue("meters").jsonPrimitive.double, 1e-6)
        val pushes = payload.records("wheelchair_pushes").single()
        assertEquals(pushesId, pushes.getValue("uuid").jsonPrimitive.content)
        assertEquals(118, pushes.getValue("count").jsonPrimitive.long)

        val today = HealthConnectManager(context).readDailyTotals(days = 0, enabledTypes = types)
            .single { it.date == LocalDate.now().toString() }
        assertEquals(5.0, today.floorsClimbed!!, 1e-9)
        assertEquals(42.5, today.elevationGainedMeters!!, 1e-6)
        assertEquals(118L, today.wheelchairPushes)
        val sentToday = payload.records("daily_totals").single { it.getValue("date").jsonPrimitive.content == LocalDate.now().toString() }
        assertEquals(5.0, sentToday.getValue("floors_climbed").jsonPrimitive.double, 1e-9)
        assertEquals(42.5, sentToday.getValue("elevation_gained_meters").jsonPrimitive.double, 1e-6)
        assertEquals(118, sentToday.getValue("wheelchair_pushes").jsonPrimitive.long)

        fixture.delete(FloorsClimbedRecord::class, floorsId)
        fixture.delete(ElevationGainedRecord::class, elevationId)
        fixture.delete(WheelchairPushesRecord::class, pushesId)
        val mark = receiver.exchanges.size
        TestSetup.syncManager().performSync().getOrThrow()
        assertEquals(
            setOf("floors_climbed" to floorsId, "elevation_gained" to elevationId, "wheelchair_pushes" to pushesId),
            deletions(mark).toSet()
        )
    }

    @Test
    fun powerAndTheCadencesGoOutPerSampleAndADeletionNamesTheRecord() = runBlocking {
        TestSetup.health(receiver, setOf(POWER, CYCLING_PEDALING_CADENCE, STEPS_CADENCE))
        fixture.assertNoForeignRecords(PowerRecord::class, CyclingPedalingCadenceRecord::class, StepsCadenceRecord::class)
        val times = listOf(ago(20), ago(19), ago(18))
        val (powerId, cyclingId, stepsId) = fixture.insert(
            fixture.power(times.zip(listOf(212.0, 236.5, 198.0))),
            fixture.cyclingCadence(times.zip(listOf(86.0, 91.0, 88.0))),
            fixture.stepsCadence(times.zip(listOf(168.0, 172.0, 170.0)))
        )

        TestSetup.syncManager().performSync().getOrThrow()
        val post = receiver.exchanges.last()
        assertEquals(emptyList<String>(), Schema.errors(post.text))
        val payload = Conservation.parse(post.text)

        fun check(key: String, field: String, id: String, values: List<Double>) {
            val samples = payload.records(key)
            assertEquals(key, values, samples.map { it.getValue(field).jsonPrimitive.double })
            assertEquals(key, times.map { "$id#${it.toEpochMilli()}" }, samples.map { it.getValue("uuid").jsonPrimitive.content })
            assertEquals(key, times.map { it.toString() }, samples.map { it.getValue("time").jsonPrimitive.content })
        }
        check("power", "watts", powerId, listOf(212.0, 236.5, 198.0))
        check("cycling_pedaling_cadence", "rpm", cyclingId, listOf(86.0, 91.0, 88.0))
        check("steps_cadence", "steps_per_minute", stepsId, listOf(168.0, 172.0, 170.0))

        fixture.delete(PowerRecord::class, powerId)
        fixture.delete(CyclingPedalingCadenceRecord::class, cyclingId)
        fixture.delete(StepsCadenceRecord::class, stepsId)
        val mark = receiver.exchanges.size
        TestSetup.syncManager().performSync().getOrThrow()
        assertEquals(
            setOf("power" to powerId, "cycling_pedaling_cadence" to cyclingId, "steps_cadence" to stepsId),
            deletions(mark).toSet()
        )
    }

    @Test
    fun aWorkoutWithARecordedPauseGoesOutWithItsActiveDuration() = runBlocking {
        TestSetup.health(receiver, setOf(EXERCISE))
        fixture.assertNoForeignRecords(ExerciseSessionRecord::class)
        val start = ago(90)
        val pause = ExerciseSegment(start.plusSeconds(100), start.plusSeconds(165), ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE)
        val (paused) = fixture.insert(fixture.run(start, start.plusSeconds(188), listOf(pause)))
        val later = start.plusSeconds(600)
        val (unknown) = fixture.insert(fixture.run(later, later.plusSeconds(188)))

        TestSetup.syncManager().performSync().getOrThrow()
        val post = receiver.exchanges.last()
        assertEquals(emptyList<String>(), Schema.errors(post.text))
        val sent = Conservation.parse(post.text).records("exercise").associateBy { it.getValue("uuid").jsonPrimitive.content }
        assertEquals(setOf(paused, unknown), sent.keys)
        assertEquals(188, sent.getValue(paused).getValue("duration_seconds").jsonPrimitive.int)
        assertEquals(123, sent.getValue(paused).getValue("active_duration_seconds").jsonPrimitive.int)
        assertEquals(188, sent.getValue(unknown).getValue("duration_seconds").jsonPrimitive.int)
        assertEquals("no pause recorded, so it is not known", null, sent.getValue(unknown)["active_duration_seconds"])
    }

    @Test
    fun aPlannedWorkoutGoesOutWithItsBlocksAndADeletionNamesIt() = runBlocking {
        assumeTrue(
            "this Health Connect has no planned exercise",
            fixture.client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_PLANNED_EXERCISE) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        )
        TestSetup.health(receiver, setOf(PLANNED_EXERCISE))
        fixture.assertNoForeignRecords(PlannedExerciseSessionRecord::class)
        val start = ago(90)
        val (id) = fixture.insert(fixture.plannedRun(start, start.plusSeconds(45 * 60), repeats = 4))

        TestSetup.syncManager().performSync().getOrThrow()
        val post = receiver.exchanges.last()
        assertEquals(emptyList<String>(), Schema.errors(post.text))
        val plan = Conservation.parse(post.text).records("planned_exercise").single()
        assertEquals(id, plan.getValue("uuid").jsonPrimitive.content)
        assertEquals("56", plan.getValue("type").jsonPrimitive.content)
        assertEquals("running", plan.getValue("name").jsonPrimitive.content)
        assertEquals("LdSuite tempo run", plan.getValue("title").jsonPrimitive.content)
        assertEquals("Easy on the way out", plan.getValue("notes").jsonPrimitive.content)
        assertEquals(start.toString(), plan.getValue("start_time").jsonPrimitive.content)
        assertEquals(2700, plan.getValue("duration_seconds").jsonPrimitive.int)
        assertEquals(true, plan.getValue("has_explicit_time").jsonPrimitive.boolean)
        val blocks = plan.getValue("blocks").jsonArray.map { it.jsonObject }
        assertEquals(listOf(1, 4), blocks.map { it.getValue("repetitions").jsonPrimitive.int })
        val hard = blocks[1].getValue("steps").jsonArray.single().jsonObject
        assertEquals("active", hard.getValue("phase").jsonPrimitive.content)
        assertEquals("distance", hard.getValue("completion_goal").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("heart_rate", hard.getValue("performance_targets").jsonArray.single().jsonObject.getValue("type").jsonPrimitive.content)

        fixture.delete(PlannedExerciseSessionRecord::class, id)
        val mark = receiver.exchanges.size
        TestSetup.syncManager().performSync().getOrThrow()
        assertEquals(listOf("planned_exercise" to id), deletions(mark))
    }
}
