package com.eignex.server.model

import com.eignex.klause.model.ModelJson
import com.eignex.kumulant.bandit.contextual.ContextualBanditSpec
import com.eignex.kumulant.bandit.univariate.UnivariateBanditSpec
import com.eignex.kumulant.schema.KumulantJson
import com.eignex.kumulant.schema.spec.StatSpec
import com.eignex.skema.serialization.JsonNodeCatalog
import com.eignex.skema.serialization.toJsonSchema
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/** JSON Schema of [ModelDefinition], the source the SDKs generate their definition types from. */
object ModelSchema {
    /** Every vocabulary a definition reaches; Kumulant and Klause share no wire names. */
    private val catalog = JsonNodeCatalog({ candidates, _ ->
        throw SerializationException("ambiguous operator '${candidates.first().name}'")
    }) { ModelJson.serializers + KumulantJson.serializers }

    // `stat` is decoded later as one of these three vocabularies, so its field is plain JSON to the
    // serializer. Generating them alongside the definition shares one set of definitions.
    @Serializable
    private class Roots(
        val definition: ModelDefinition,
        val stat: StatSpec,
        val univariateBandit: UnivariateBanditSpec,
        val contextualBandit: ContextualBanditSpec,
    )

    /** The schema of a model definition, with `stat` typed as a statistic or bandit specification. */
    fun generate(): JsonObject {
        val schema = Roots.serializer().toJsonSchema(catalog)
        val definitions = schema.getValue("\$defs").jsonObject
        val roots = definitions.getValue(ROOTS).jsonObject.getValue("properties").jsonObject
        val definitionName = roots.getValue("definition").jsonObject.reference()
        val definition = definitions.getValue(definitionName).jsonObject
        val properties = definition.getValue("properties").jsonObject
        val stat = buildJsonObject {
            put(
                "anyOf",
                JsonArray(
                    listOf("stat", "univariateBandit", "contextualBandit").map { roots.getValue(it) } +
                        buildJsonObject { put("type", "null") },
                ),
            )
        }
        val typedDefinition = JsonObject(definition + ("properties" to JsonObject(properties + ("stat" to stat))))
        return buildJsonObject {
            put("\$schema", schema.getValue("\$schema"))
            put("\$ref", "#/\$defs/$definitionName")
            put("\$defs", JsonObject(definitions - ROOTS + (definitionName to typedDefinition)))
        }
    }

    private fun JsonObject.reference(): String =
        getValue("\$ref").toString().trim('"').removePrefix("#/\$defs/")

    private val ROOTS = Roots.serializer().descriptor.serialName
}

private val schemaJson = Json { prettyPrint = true }

/** Write the schema to the path given as the only argument. */
fun main(args: Array<String>) {
    val target = File(args.single())
    target.parentFile.mkdirs()
    target.writeText(schemaJson.encodeToString(JsonObject.serializer(), ModelSchema.generate()) + "\n")
}
