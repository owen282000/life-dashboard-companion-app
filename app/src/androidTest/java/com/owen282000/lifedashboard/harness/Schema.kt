package com.owen282000.lifedashboard.harness

import androidx.test.platform.app.InstrumentationRegistry
import io.github.optimumcode.json.schema.JsonSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * docs/webhook-schema.json, copied into the test APK's assets by the build (see
 * app/build.gradle.kts). Draft-07; `format` is an assertion there, which matters for the
 * dozens of date-time fields.
 *
 * That file is the Life Dashboard Protocol's schema, unchanged. It leaves every object open,
 * because a receiver must ignore a field it does not know. For the app that would let a
 * misspelled key through, so the suite closes every object that lists its properties: a key
 * the protocol does not name fails the test. An object whose additionalProperties is a schema
 * of its own, a map, keeps it.
 */
object Schema {

    private val schema: JsonSchema by lazy {
        val text = InstrumentationRegistry.getInstrumentation().context.assets
            .open("webhook-schema.json").bufferedReader().use { it.readText() }
        JsonSchema.fromDefinition(closed(Json.parseToJsonElement(text)).toString())
    }

    private fun closed(element: JsonElement): JsonElement = when (element) {
        is JsonArray -> JsonArray(element.map(::closed))
        is JsonObject -> {
            val children = element.mapValues { (_, value) -> closed(value) }
            val open = children["additionalProperties"].let { it == null || it == JsonPrimitive(true) }
            if ("properties" in children && open) {
                JsonObject(children + ("additionalProperties" to JsonPrimitive(false)))
            } else {
                JsonObject(children)
            }
        }
        else -> element
    }

    /** The validation errors for [body], empty when it is valid. Also kept as a witness when not. */
    fun errors(body: String, name: String = "payload"): List<String> {
        val errors = mutableListOf<String>()
        schema.validate(Json.parseToJsonElement(body)) { errors += "${it.objectPath}: ${it.message}" }
        if (errors.isNotEmpty()) Witness.save("schema-errors-$name.txt", errors.joinToString("\n") + "\n\n" + body)
        return errors
    }
}
