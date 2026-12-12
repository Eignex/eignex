package com.eignex.server.sdk

import com.eignex.sdk.model.ModelCatalog
import com.eignex.server.model.ModelDefinition
import com.eignex.server.model.StatisticResource
import com.eignex.skema.SchemaJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.eignex.sdk.model.ModelDefinition as SdkDefinition

class SdkConformanceTest {
    // Every definition the server accepts among the API reference's examples and the route tests' bodies.
    private val accepted: List<JsonObject> by lazy {
        val sources = listOf(File("docs/api.md")) + File("src/test/kotlin").walk().filter { it.extension == "kt" }.sortedBy { it.invariantSeparatorsPath }
        val blocks = Regex("```json\\n(.*?)```|\"\"\"(.*?)\"\"\"", RegexOption.DOT_MATCHES_ALL)
        sources.flatMap { source -> blocks.findAll(source.readText()).map { it.groupValues[1] + it.groupValues[2] } }
            .mapNotNull { text -> runCatching { SchemaJson.parseToJsonElement(text.trimIndent()).jsonObject }.getOrNull() }
            .filter { definition -> runCatching { accepts(definition) }.isSuccess }
            .distinct()
    }

    // `stat` is checked when the model is built, after decoding.
    private fun accepts(definition: JsonElement) {
        val decoded = SchemaJson.decodeFromJsonElement(ModelDefinition.serializer(), definition)
        decoded.stat?.let { StatisticResource.create(it, decoded.seed) }
    }

    private fun server(definition: JsonElement): JsonElement = SchemaJson.encodeToJsonElement(
        ModelDefinition.serializer(),
        SchemaJson.decodeFromJsonElement(ModelDefinition.serializer(), definition),
    )

    // Kumulant keeps some nested specifications as received, so `{"linUcb":{}}` and its shorthand
    // `"linUcb"` both survive the server's encoding; they mean the same.
    private fun shorthand(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> element.entries.singleOrNull()
            ?.takeIf { (_, value) -> value == JsonObject(emptyMap()) }
            ?.let { JsonPrimitive(it.key) }
            ?: JsonObject(element.mapValues { shorthand(it.value) })

        is JsonArray -> JsonArray(element.map(::shorthand))

        else -> element
    }

    private fun sdk(definition: JsonElement): JsonElement = ModelCatalog.json.encodeToJsonElement(
        SdkDefinition.serializer(),
        ModelCatalog.json.decodeFromJsonElement(SdkDefinition.serializer(), definition),
    )

    @Test
    fun `sdk types round trip every accepted definition to the same server model`() {
        assertTrue(accepted.size >= 30, "only ${accepted.size} definitions found")
        for (definition in accepted) {
            assertEquals(shorthand(server(definition)), shorthand(server(sdk(definition))), definition.toString())
        }
    }

    /**
     * Every accepted definition as written and as the server encodes it, which the other SDKs'
     * types must accept. `./gradlew updateModelSchema` rewrites the committed file.
     */
    @Test
    fun `committed definition examples match the accepted definitions`() {
        val examples = JsonArray(accepted.map { definition ->
            JsonObject(mapOf("definition" to definition, "canonical" to server(definition)))
        })
        val committed = File("sdk/schema/definition-examples.json")
        if (System.getProperty("eignex.updateExamples") == "true") {
            committed.writeText(Json { prettyPrint = true }.encodeToString(JsonArray.serializer(), examples) + "\n")
        }
        assertEquals(examples, Json.parseToJsonElement(committed.readText()), "${committed.path} is stale; run ./gradlew updateModelSchema")
    }

    @Test
    fun `sdk types read the server's canonical encoding of every accepted definition`() {
        for (definition in accepted) {
            val canonical = server(definition)
            assertEquals(shorthand(canonical), shorthand(server(sdk(canonical))), canonical.toString())
        }
    }
}
