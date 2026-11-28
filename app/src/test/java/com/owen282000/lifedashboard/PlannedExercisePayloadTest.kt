package com.owen282000.lifedashboard

import androidx.health.connect.client.records.ExerciseCompletionGoal
import androidx.health.connect.client.records.ExercisePerformanceTarget
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.PlannedExerciseBlock
import androidx.health.connect.client.records.PlannedExerciseSessionRecord
import androidx.health.connect.client.records.PlannedExerciseStep
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Velocity
import com.owen282000.lifedashboard.PlannedExerciseSupport.putPlannedExercise
import com.owen282000.lifedashboard.PlannedExerciseSupport.toPlannedExerciseData
import io.github.optimumcode.json.schema.JsonSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * A planned workout from Health Connect's PlannedExerciseSessionRecord to the payload: the plan
 * itself, its blocks and steps, and every kind of completion goal and performance target.
 */
class PlannedExercisePayloadTest {

    private val start = Instant.parse("2026-11-16T17:30:00Z")
    private val plus1 = ZoneOffset.ofHours(1)

    private fun json(plan: PlannedExerciseData, metadata: JsonObject? = null) = buildJsonObject { putPlannedExercise(plan, metadata) }

    private fun step(
        goal: ExerciseCompletionGoal,
        targets: List<ExercisePerformanceTarget> = emptyList(),
        phase: Int = PlannedExerciseStep.EXERCISE_PHASE_ACTIVE,
        description: String? = null
    ) = PlannedExerciseStep(ExerciseSegment.EXERCISE_SEGMENT_TYPE_RUNNING, phase, goal, targets, description)

    private fun record(blocks: List<PlannedExerciseBlock>, title: String? = "Tempo run", notes: String? = "Keep it easy on the way out") =
        PlannedExerciseSessionRecord(
            startTime = start,
            startZoneOffset = plus1,
            endTime = start.plusSeconds(45 * 60),
            endZoneOffset = plus1,
            metadata = Metadata.manualEntry(),
            blocks = blocks,
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
            title = title,
            notes = notes
        )

    private val intervals = listOf(
        PlannedExerciseBlock(
            repetitions = 1,
            description = "Warm up",
            steps = listOf(step(ExerciseCompletionGoal.DurationGoal(Duration.ofMinutes(10)), phase = PlannedExerciseStep.EXERCISE_PHASE_WARMUP))
        ),
        PlannedExerciseBlock(
            repetitions = 4,
            steps = listOf(
                step(
                    ExerciseCompletionGoal.DistanceGoal(Length.meters(1000.0)),
                    listOf(
                        ExercisePerformanceTarget.HeartRateTarget(150.0, 165.0),
                        ExercisePerformanceTarget.SpeedTarget(Velocity.metersPerSecond(3.5), Velocity.metersPerSecond(4.0))
                    ),
                    description = " Hard "
                ),
                step(ExerciseCompletionGoal.DurationGoal(Duration.ofSeconds(90)), phase = PlannedExerciseStep.EXERCISE_PHASE_RECOVERY)
            )
        )
    )

    @Test
    fun `a plan is read with its type, texts, times and blocks`() {
        val plan = record(intervals).toPlannedExerciseData()
        assertEquals("56", plan.type)
        assertEquals("Tempo run", plan.title)
        assertEquals("Keep it easy on the way out", plan.notes)
        assertEquals(start, plan.startTime)
        assertEquals(Duration.ofMinutes(45), plan.duration)
        assertTrue(plan.hasExplicitTime)
        assertEquals(null, plan.completedExerciseUuid)
        assertEquals(listOf(1, 4), plan.blocks.map { it.repetitions })
        assertEquals("Warm up", plan.blocks[0].description)
        assertEquals(listOf("active", "recovery"), plan.blocks[1].steps.map { it.phase })
        assertEquals("Hard", plan.blocks[1].steps[0].description)
        assertEquals(PlannedExerciseMeasure("distance", listOf("meters" to 1000.0)), plan.blocks[1].steps[0].completionGoal)
        assertEquals(listOf("heart_rate", "speed"), plan.blocks[1].steps[0].performanceTargets.map { it.type })
    }

    @Test
    fun `a plan for a day without a time says so`() {
        val record = PlannedExerciseSessionRecord(
            metadata = Metadata.manualEntry(),
            startDate = LocalDate.of(2026, 11, 18),
            duration = Duration.ofMinutes(30),
            blocks = emptyList(),
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_BIKING
        )
        val obj = json(record.toPlannedExerciseData())
        assertFalse(obj.getValue("has_explicit_time").jsonPrimitive.boolean)
        assertEquals(1800, obj.getValue("duration_seconds").jsonPrimitive.int)
        assertEquals("biking", obj.getValue("name").jsonPrimitive.content)
        assertFalse("a plan without blocks sends none", "blocks" in obj)
        assertFalse("title" in obj)
        assertFalse("notes" in obj)
    }

    @Test
    fun `the plan goes out with the keys of an exercise session plus its own`() {
        val plan = record(intervals).toPlannedExerciseData().copy(uuid = "plan-1", source = "com.example.coach", completedExerciseUuid = "session-9")
        val obj = json(plan)
        assertEquals(
            listOf(
                "type", "name", "title", "notes", "start_time", "end_time", "duration_seconds",
                "has_explicit_time", "completed_exercise_uuid", "uuid", "source", "blocks"
            ),
            obj.keys.toList()
        )
        assertEquals("56", obj.getValue("type").jsonPrimitive.content)
        assertEquals("running", obj.getValue("name").jsonPrimitive.content)
        assertEquals("2026-11-16T17:30:00Z", obj.getValue("start_time").jsonPrimitive.content)
        assertEquals("2026-11-16T18:15:00Z", obj.getValue("end_time").jsonPrimitive.content)
        assertEquals(2700, obj.getValue("duration_seconds").jsonPrimitive.int)
        assertTrue(obj.getValue("has_explicit_time").jsonPrimitive.boolean)
        assertEquals("session-9", obj.getValue("completed_exercise_uuid").jsonPrimitive.content)
    }

    @Test
    fun `blocks carry their steps with goal and targets`() {
        val blocks = json(record(intervals).toPlannedExerciseData()).getValue("blocks").jsonArray.map { it.jsonObject }
        assertEquals(setOf("repetitions", "description", "steps"), blocks[0].keys)
        assertEquals(setOf("repetitions", "steps"), blocks[1].keys)
        assertEquals(4, blocks[1].getValue("repetitions").jsonPrimitive.int)

        val warmUp = blocks[0].getValue("steps").jsonArray.single().jsonObject
        assertEquals(setOf("type", "phase", "completion_goal"), warmUp.keys)
        assertEquals(ExerciseSegment.EXERCISE_SEGMENT_TYPE_RUNNING.toString(), warmUp.getValue("type").jsonPrimitive.content)
        assertEquals("warmup", warmUp.getValue("phase").jsonPrimitive.content)
        assertEquals("""{"type":"duration","seconds":600}""", warmUp.getValue("completion_goal").toString())

        val hard = blocks[1].getValue("steps").jsonArray.first().jsonObject
        assertEquals("Hard", hard.getValue("description").jsonPrimitive.content)
        assertEquals(1000.0, hard.getValue("completion_goal").jsonObject.getValue("meters").jsonPrimitive.double, 1e-9)
        val targets = hard.getValue("performance_targets").jsonArray.map { it.jsonObject }
        assertEquals("""{"type":"heart_rate","min_bpm":150.0,"max_bpm":165.0}""", targets[0].toString())
        assertEquals("speed", targets[1].getValue("type").jsonPrimitive.content)
        assertEquals(3.5, targets[1].getValue("min_meters_per_second").jsonPrimitive.double, 1e-9)
        assertEquals(4.0, targets[1].getValue("max_meters_per_second").jsonPrimitive.double, 1e-9)
    }

    @Test
    fun `every completion goal has its own type and numbers`() {
        fun goal(goal: ExerciseCompletionGoal) = PlannedExerciseSupport.goalOf(goal)
        val goals = listOf(
            goal(ExerciseCompletionGoal.DistanceGoal(Length.meters(5000.0))),
            goal(ExerciseCompletionGoal.DurationGoal(Duration.ofMinutes(20))),
            goal(ExerciseCompletionGoal.DistanceAndDurationGoal(Length.meters(400.0), Duration.ofSeconds(100))),
            goal(ExerciseCompletionGoal.StepsGoal(3000)),
            goal(ExerciseCompletionGoal.RepetitionsGoal(12)),
            goal(ExerciseCompletionGoal.ActiveCaloriesBurnedGoal(Energy.kilocalories(250.0))),
            goal(ExerciseCompletionGoal.TotalCaloriesBurnedGoal(Energy.kilocalories(400.0))),
            goal(ExerciseCompletionGoal.ManualCompletion),
            goal(ExerciseCompletionGoal.UnknownGoal)
        )
        assertEquals(PlannedExerciseSupport.GOAL_TYPES, goals.map { it.type })
        assertEquals(listOf("meters" to 400.0, "seconds" to 100L), goals[2].values)
        assertEquals(listOf("steps" to 3000), goals[3].values)
        assertEquals(listOf("repetitions" to 12), goals[4].values)
        assertEquals(listOf("calories" to 250.0), goals[5].values)
        assertEquals(emptyList<Pair<String, Number>>(), goals[7].values)
    }

    @Test
    fun `every performance target has its own type and numbers`() {
        fun target(target: ExercisePerformanceTarget) = PlannedExerciseSupport.targetOf(target)
        val targets = listOf(
            target(ExercisePerformanceTarget.HeartRateTarget(120.0, 140.0)),
            target(ExercisePerformanceTarget.SpeedTarget(Velocity.metersPerSecond(2.5), Velocity.metersPerSecond(3.0))),
            target(ExercisePerformanceTarget.PowerTarget(Power.watts(180.0), Power.watts(220.0))),
            target(ExercisePerformanceTarget.CadenceTarget(85.0, 95.0)),
            target(ExercisePerformanceTarget.WeightTarget(Mass.kilograms(60.0))),
            target(ExercisePerformanceTarget.RateOfPerceivedExertionTarget(7)),
            target(ExercisePerformanceTarget.AmrapTarget),
            target(ExercisePerformanceTarget.UnknownTarget)
        )
        assertEquals(PlannedExerciseSupport.TARGET_TYPES, targets.map { it.type })
        assertEquals(listOf("min_watts" to 180.0, "max_watts" to 220.0), targets[2].values)
        assertEquals(listOf("min_per_minute" to 85.0, "max_per_minute" to 95.0), targets[3].values)
        assertEquals(listOf("kilograms" to 60.0), targets[4].values)
        assertEquals(listOf("rpe" to 7), targets[5].values)
    }

    @Test
    fun `every phase of Health Connect has a name`() {
        val constants = PlannedExerciseStep::class.java.fields
            .filter { it.name.startsWith("EXERCISE_PHASE_") && it.type == Int::class.javaPrimitiveType }
            .associate { it.getInt(null) to it.name.removePrefix("EXERCISE_PHASE_").lowercase() }
        assertEquals(6, constants.size)
        constants.forEach { (number, name) -> assertEquals(name, PlannedExerciseSupport.phaseName(number)) }
        assertEquals(constants.values.toSet(), PlannedExerciseSupport.PHASES.toSet())
        assertEquals("unknown", PlannedExerciseSupport.phaseName(99))
    }

    @Test
    fun `record metadata goes under metadata after the uuid`() {
        val source = record(intervals)
        val plan = source.toPlannedExerciseData().copy(uuid = "plan-1", source = "com.example.coach")
        val obj = json(plan, RecordMeta.of(source).toJson())
        assertEquals(listOf("uuid", "metadata", "source"), obj.keys.filter { it in setOf("uuid", "metadata", "source") })
        assertEquals("manual", obj.getValue("metadata").jsonObject.getValue("recording_method").jsonPrimitive.content)
        assertEquals("+01:00", obj.getValue("metadata").jsonObject.getValue("start_zone_offset").jsonPrimitive.content)
    }

    @Test
    fun `the published schema accepts a plan and names every key and type`() {
        val text = File("../docs/webhook-schema.json").readText()
        val everyKind = listOf(
            PlannedExerciseBlock(
                repetitions = 2,
                description = "Everything",
                steps = listOf(
                    step(ExerciseCompletionGoal.DistanceAndDurationGoal(Length.meters(400.0), Duration.ofSeconds(100))),
                    step(ExerciseCompletionGoal.StepsGoal(3000), listOf(ExercisePerformanceTarget.CadenceTarget(160.0, 175.0))),
                    step(ExerciseCompletionGoal.RepetitionsGoal(12), listOf(ExercisePerformanceTarget.WeightTarget(Mass.kilograms(60.0)), ExercisePerformanceTarget.AmrapTarget)),
                    step(ExerciseCompletionGoal.ActiveCaloriesBurnedGoal(Energy.kilocalories(250.0)), listOf(ExercisePerformanceTarget.PowerTarget(Power.watts(180.0), Power.watts(220.0)))),
                    step(ExerciseCompletionGoal.TotalCaloriesBurnedGoal(Energy.kilocalories(400.0)), listOf(ExercisePerformanceTarget.RateOfPerceivedExertionTarget(7))),
                    step(ExerciseCompletionGoal.ManualCompletion, listOf(ExercisePerformanceTarget.UnknownTarget), PlannedExerciseStep.EXERCISE_PHASE_COOLDOWN),
                    step(ExerciseCompletionGoal.UnknownGoal, phase = PlannedExerciseStep.EXERCISE_PHASE_REST)
                )
            )
        )
        val source = record(intervals + everyKind)
        val plan = source.toPlannedExerciseData().copy(uuid = "plan-1", source = "com.example.coach", completedExerciseUuid = "session-9")
        val payload = buildJsonObject {
            put("timestamp", start.toString())
            put("app_version", "1.36.0")
            put("source", "health_connect")
            putJsonArray("planned_exercise") { add(json(plan, RecordMeta.of(source).toJson())) }
        }
        val errors = mutableListOf<String>()
        JsonSchema.fromDefinition(text).validate(payload) { errors += "${it.objectPath}: ${it.message}" }
        assertEquals(emptyList<String>(), errors)

        val planned = Json.parseToJsonElement(text).jsonObject.getValue("properties").jsonObject
            .getValue("planned_exercise").jsonObject.getValue("items").jsonObject.getValue("properties").jsonObject
        assertTrue("the schema names every key of a plan", planned.keys.containsAll(json(plan, RecordMeta.of(source).toJson()).keys))
        val block = planned.getValue("blocks").jsonObject.getValue("items").jsonObject.getValue("properties").jsonObject
        assertEquals(PlannedExerciseSupport.BLOCK_KEYS.toSet(), block.keys)
        val stepSchema = block.getValue("steps").jsonObject.getValue("items").jsonObject.getValue("properties").jsonObject
        assertEquals(PlannedExerciseSupport.STEP_KEYS.toSet(), stepSchema.keys)
        fun types(of: JsonObject) = of.getValue("properties").jsonObject.getValue("type").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(PlannedExerciseSupport.GOAL_TYPES, types(stepSchema.getValue("completion_goal").jsonObject))
        assertEquals(PlannedExerciseSupport.TARGET_TYPES, types(stepSchema.getValue("performance_targets").jsonObject.getValue("items").jsonObject))
        assertEquals(PlannedExerciseSupport.PHASES, stepSchema.getValue("phase").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
    }
}
