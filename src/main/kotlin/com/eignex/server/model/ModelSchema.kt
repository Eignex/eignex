package com.eignex.server.model

import com.eignex.klause.model.ModelJson
import com.eignex.kumulant.bandit.contextual.ContextualBanditSpec
import com.eignex.kumulant.bandit.univariate.UnivariateBanditSpec
import com.eignex.kumulant.schema.KumulantJson
import com.eignex.kumulant.schema.spec.StatSpec
import com.eignex.skema.serialization.CompactSerializer
import com.eignex.skema.serialization.JsonNode
import com.eignex.skema.serialization.JsonNodeCatalog
import com.eignex.skema.serialization.toJsonSchema
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/** JSON Schema of [ModelDefinition], the source the SDKs generate their definition types from. */
object ModelSchema {
    private val vocabularies: List<CompactSerializer<*>> = ModelJson.serializers + KumulantJson.serializers

    /** Every vocabulary a definition reaches; Kumulant and Klause share no wire names. */
    private val catalog = JsonNodeCatalog({ candidates, _ ->
        throw SerializationException("ambiguous operator '${candidates.first().name}'")
    }) { vocabularies }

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
        val statistic = buildJsonObject {
            put("anyOf", JsonArray(listOf("stat", "univariateBandit", "contextualBandit").map { roots.getValue(it) }))
        }
        val stat = buildJsonObject {
            val reference = buildJsonObject { put("\$ref", "#/\$defs/$STATISTIC") }
            put("anyOf", JsonArray(listOf(reference, buildJsonObject { put("type", "null") })))
        }
        val typedDefinition = JsonObject(definition + ("properties" to JsonObject(properties + ("stat" to stat))))
        val all = definitions - ROOTS + (definitionName to typedDefinition) + (STATISTIC to statistic)
        val annotated = all.mapValues { (name, definition) -> annotate(name, definition.jsonObject) }
        return buildJsonObject {
            put("\$schema", schema.getValue("\$schema"))
            put("\$ref", "#/\$defs/$definitionName")
            put("\$defs", JsonObject(merged(annotated)))
        }
    }

    // Descriptors that share a serial name get suffixed copies; identical copies collapse into one.
    private fun merged(definitions: Map<String, JsonElement>): Map<String, JsonElement> {
        val duplicates = definitions.keys.mapNotNull { name ->
            val original = name.substringBeforeLast('_')
            name.takeIf { original != name && definitions[original] == definitions[name] }?.let { it to original }
        }.toMap()
        fun rewrite(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(
                element.mapValues { (key, value) ->
                    val target = (value as? JsonPrimitive)?.content?.removePrefix("#/\$defs/")
                    if (key == "\$ref" && target in duplicates) JsonPrimitive("#/\$defs/${duplicates[target]}") else rewrite(value)
                },
            )

            is JsonArray -> JsonArray(element.map(::rewrite))

            else -> element
        }
        return (definitions - duplicates.keys).mapValues { (_, definition) -> rewrite(definition) }
    }

    /**
     * Name each alternative of a compact vocabulary after its class, with its operand fields and the
     * fields its key implies. The wire form alone loses these, and the SDK generators need them.
     */
    private fun annotate(name: String, definition: JsonObject): JsonObject {
        val vocabulary = vocabularies.firstOrNull { it.serialName == name } ?: return definition
        // A vocabulary of one node is that node's schema, without a list of alternatives.
        vocabulary.nodes.singleOrNull()?.let { return JsonObject(definition + (NODE to it.metadata())) }
        val alternatives = definition.getValue("anyOf") as JsonArray
        check(alternatives.size == vocabulary.nodes.size) { "$name: alternatives do not match its nodes" }
        val nodes = alternatives.zip(vocabulary.nodes) { alternative, node ->
            JsonObject(alternative.jsonObject + (NODE to node.metadata()))
        }
        return JsonObject(definition + ("anyOf" to JsonArray(nodes)))
    }

    private fun JsonNode.metadata(): JsonObject = buildJsonObject {
        put("class", requireNotNull(type.qualifiedName))
        put("key", name)
        put("shape", shape.name)
        if (operands.isNotEmpty()) put("operands", JsonArray(operands.map(::JsonPrimitive)))
        if (fixed.isNotEmpty()) put("fixed", JsonObject(fixed))
    }

    private fun JsonObject.reference(): String =
        getValue("\$ref").toString().trim('"').removePrefix("#/\$defs/")

    private val ROOTS = Roots.serializer().descriptor.serialName

    /** A standalone statistic or bandit: the `stat` field. */
    private const val STATISTIC = "com.eignex.server.model.Statistic"

    /** Annotation keyword for a vocabulary node; JSON Schema ignores unknown keywords. */
    const val NODE = "x-eignex-node"
}

private val schemaJson = Json { prettyPrint = true }

/** Write the schema to the path given as the only argument. */
/** Write the model schema to the first argument and the golden ticket vectors to the second. */
fun main(args: Array<String>) {
    val (schema, vectors) = args.map(::File)
    schema.parentFile.mkdirs()
    schema.writeText(schemaJson.encodeToString(JsonObject.serializer(), ModelSchema.generate()) + "\n")
    vectors.writeText(schemaJson.encodeToString(JsonArray.serializer(), com.eignex.server.TicketVectors.generate()) + "\n")
}
