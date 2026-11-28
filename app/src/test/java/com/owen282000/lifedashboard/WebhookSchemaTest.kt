package com.owen282000.lifedashboard

import io.github.optimumcode.json.schema.JsonSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards docs/webhook-schema.json against drifting from the app: every payload array the app
 * can emit must be declared in the published schema, so integrators can rely on it. The schema
 * is the one for both apps, so it takes the keys only the iOS app sends as well.
 */
class WebhookSchemaTest {

    @Test
    fun schemaCoversEveryPayloadKeyTheAppEmits() {
        val schemaFile = File("../docs/webhook-schema.json")
        assertTrue("schema file missing", schemaFile.exists())
        val schema = Json.parseToJsonElement(schemaFile.readText()).jsonObject
        val declaredKeys = schema.getValue("properties").jsonObject.keys

        val payloadKeys = listOf(
            "steps", "sleep", "heart_rate", "distance", "speed", "floors_climbed", "elevation_gained", "wheelchair_pushes",
            "power", "cycling_pedaling_cadence", "steps_cadence", "active_calories", "total_calories",
            "weight", "height", "blood_pressure", "blood_glucose", "oxygen_saturation",
            "body_temperature", "respiratory_rate", "resting_heart_rate", "exercise", "planned_exercise",
            "hydration", "nutrition", "mindfulness", "body_fat", "lean_body_mass",
            "bone_mass", "body_water_mass", "heart_rate_variability", "menstruation_period",
            "menstruation_flow", "basal_metabolic_rate", "vo2_max", "skin_temperature",
            "basal_body_temperature", "intermenstrual_bleeding", "ovulation_test",
            "cervical_mucus", "sexual_activity", "screen_time"
        )
        // One array per HealthDataType (blood pressure is one array) plus screen_time.
        org.junit.Assert.assertEquals(HealthDataType.entries.size + 1, payloadKeys.size)

        val missing = payloadKeys.filter { it !in declaredKeys }
        assertTrue("schema missing keys: $missing", missing.isEmpty())
    }

    @Test
    fun schemaDeclaresTheFieldsAReceiverReconcilesWith() {
        // These carry no records but decide what a receiver does with the ones it has: what to
        // drop (deleted_records), what it cannot know (deletions_unavailable), which payload is
        // newer (sequence), and when a backfill window may be treated as a snapshot
        // (window_complete). A receiver written against the schema must be able to find them.
        val schemaFile = File("../docs/webhook-schema.json")
        val schema = Json.parseToJsonElement(schemaFile.readText()).jsonObject
        val declaredKeys = schema.getValue("properties").jsonObject.keys

        val reconciliationKeys = listOf(
            "sequence", "deleted_records", "deletions_unavailable", "records_outside_window",
            "backfill", "window_start", "window_end", "window_complete",
            // What the phone can write and what it did with the last answer (Receive, 1.20.0).
            "writeback",
            // The zone daily_totals and screen_time cut their days in.
            "timezone"
        )

        val missing = reconciliationKeys.filter { it !in declaredKeys }
        assertTrue("schema missing keys: $missing", missing.isEmpty())
    }

    private fun errors(body: String): List<String> {
        val errors = mutableListOf<String>()
        JsonSchema.fromDefinition(File("../docs/webhook-schema.json").readText())
            .validate(Json.parseToJsonElement(body)) { errors += "${it.objectPath}: ${it.message}" }
        return errors
    }

    private fun iosPayload(content: String) =
        """{"timestamp":"2026-02-05T12:00:00Z","timezone":"Europe/Amsterdam","app_version":"1.12.0","source":"healthkit_ios","sequence":42,$content}"""

    private val stretch = """"start_time":"2026-02-05T08:00:00Z","end_time":"2026-02-05T09:00:00Z","uuid":"5B7A0C2E-8F3D-4B1A-9C6E-2D4F8A1B3C5D","source":"An iPhone""""

    @Test
    fun schemaAcceptsWhatOnlyAnIphoneSends() {
        val body = iosPayload(
            """
            "activity_rings":[
              {"date":"2026-02-05","move_kcal":412.3,"move_goal_kcal":500,"exercise_minutes":34,"exercise_goal_minutes":30,"stand_hours":9,"stand_goal_hours":12},
              {"date":"2026-02-04","move_minutes":41,"move_goal_minutes":60,"paused":true},
              {"date":"2026-02-03","move_kcal":120.5}
            ],
            "floors_climbed":[{"floors":3,$stretch}],
            "time_in_daylight":[{"minutes":12.5,$stretch}],
            "walking_speed":[{"meters_per_second":1.312,$stretch}],
            "walking_step_length":[{"meters":0.71,$stretch}],
            "walking_asymmetry":[{"percentage":2.5,$stretch}],
            "walking_double_support":[{"percentage":28.4,$stretch}],
            "walking_steadiness":[{"percentage":86,"classification":"ok",$stretch},{"percentage":31.5,"classification":"very_low",$stretch}],
            "sleeping_wrist_temperature":[{"celsius":35.82,$stretch}],
            "daily_totals":[{"date":"2026-02-05","steps":8421,"distance_meters":6210.4,"active_calories":412.0,"total_calories":2231.5,"floors_climbed":14,"time_in_daylight_minutes":73.6}]
            """.trimIndent()
        )
        assertEquals(emptyList<String>(), errors(body))
    }

    @Test
    fun schemaRefusesAnIphoneRecordThatIsNotAsDocumented() {
        val broken = listOf(
            // A day of rings is known by its date.
            """"activity_rings":[{"move_kcal":412.3}]""",
            """"activity_rings":[{"date":"2026-02-05","stand_hours":"9"}]""",
            // The value itself, and both ends of the stretch it was measured over.
            """"time_in_daylight":[{$stretch}]""",
            """"walking_speed":[{"meters_per_second":1.3,"time":"2026-02-05T08:00:00Z"}]""",
            """"walking_step_length":[{"meters":"0.71",$stretch}]""",
            // A percentage runs from 0 to 100, not from 0 to 1 and not past 100.
            """"walking_asymmetry":[{"percentage":120,$stretch}]""",
            """"walking_double_support":[{"percentage":-1,$stretch}]""",
            """"walking_steadiness":[{"percentage":86,"classification":"fine",$stretch}]""",
            """"walking_steadiness":[{"percentage":86,$stretch}]""",
            """"sleeping_wrist_temperature":[{"delta_celsius":0.3,$stretch}]""",
            """"daily_totals":[{"date":"2026-02-05","time_in_daylight_minutes":"73.6"}]"""
        )
        for (content in broken) {
            assertTrue("accepted: $content", errors(iosPayload(content)).isNotEmpty())
        }
    }
}
