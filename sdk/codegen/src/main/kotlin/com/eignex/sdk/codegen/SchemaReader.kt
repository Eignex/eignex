package com.eignex.sdk.codegen

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Reads the server's model definition schema into a [Model].
 *
 * The libraries split some wire keys over several classes, resolved by payload: Kumulant's
 * wrappers by the modality of their inner statistic, Klause's `mul` by its first operand. The
 * SDKs have one variant per key in each union family instead, with field types widened to cover
 * every class behind that key, so they need no resolution rules and the server keeps validating.
 */
class SchemaReader(schema: JsonObject) {
    private val definitions: Map<String, JsonObject> =
        schema.getValue("\$defs").jsonObject.mapValues { it.value.jsonObject }
    private val rootDefinition = schema.getValue("\$ref").jsonPrimitive.content.removePrefix(DEFS)

    private val names: Map<String, String> = definitions.keys.associateWith { definition ->
        RENAMES[definition] ?: definition.substringAfterLast('.')
    }.also { names ->
        val duplicates = names.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        require(duplicates.isEmpty()) { "declarations share names $duplicates; add them to RENAMES" }
    }

    private class Node(
        val className: String,
        val key: String,
        val shape: Shape,
        val fields: List<Field>,
        val shorthand: Boolean,
    )

    private val nodes: Map<String, List<Node>> = definitions.mapNotNull { (name, definition) ->
        val branches = when {
            NODE in definition -> listOf(definition)
            "anyOf" in definition && definition.alternatives().all { NODE in it } -> definition.alternatives()
            else -> return@mapNotNull null
        }
        name to branches.map(::node)
    }.toMap()

    private val keys: Map<String, Set<String>> = nodes.mapValues { (_, nodes) -> nodes.map { it.key }.toSet() }

    /** Unions that share a class, grouped under the union holding every key of the group. */
    private val familyRoots: Map<String, String> = run {
        val parent = nodes.keys.associateWith { it }.toMutableMap()
        fun find(name: String): String = if (parent[name] == name) name else find(parent.getValue(name))
        val owners = mutableMapOf<String, String>()
        for ((union, unionNodes) in nodes) {
            for (node in unionNodes) {
                val owner = owners.putIfAbsent(node.className, union) ?: continue
                parent[find(owner)] = find(union)
            }
        }
        val families = nodes.keys.groupBy(::find)
        families.values.flatMap { members ->
            val root = members.maxBy { keys.getValue(it).size }
            for (member in members) {
                require(keys.getValue(root).containsAll(keys.getValue(member))) {
                    "union $member has keys outside its family root $root"
                }
            }
            members.map { it to root }
        }.toMap()
    }

    fun read(): Model {
        val declarations = (listOf(rootDefinition) + (definitions.keys - rootDefinition)).map { name ->
            val definition = definitions.getValue(name)
            when {
                name in nodes -> union(name)
                definition.isComposite() -> composite(name, definition)
                else -> record(name, definition)
            }
        }
        return Model(names.getValue(rootDefinition), declarations)
    }

    private fun composite(name: String, definition: JsonObject): Composite {
        val members = definition.alternatives().map { it.getValue("\$ref").jsonPrimitive.content.removePrefix(DEFS) }
        require(members.all { it in nodes && familyRoots[it] == it }) { "$name must combine root unions" }
        return Composite(names.getValue(name), members.map(names::getValue))
    }

    private fun JsonObject.isComposite(): Boolean =
        "anyOf" in this && alternatives().all { it.keys == setOf("\$ref") }

    private fun record(name: String, definition: JsonObject): Record {
        require(definition.type() == "object") { "$name is neither a record nor a union" }
        return Record(names.getValue(name), fields(definition))
    }

    private fun union(name: String): Union {
        val root = familyRoots.getValue(name)
        val familyNodes = familyRoots.filterValues { it == root }.keys.flatMap { nodes.getValue(it) }
        val variants = nodes.getValue(name).map { it.key }.distinct().map { key ->
            variant(name, key, familyNodes.filter { it.key == key }.distinctBy { it.className })
        }
        return Union(names.getValue(name), variants, names.getValue(root).takeIf { root != name })
    }

    private fun variant(union: String, key: String, candidates: List<Node>): Variant {
        val shape = candidates.map { it.shape }.distinct().singleOrNull()
            ?: error("$union.$key: classes ${candidates.map { it.className }} have different shapes")
        val fields = if (shape == Shape.Fields) {
            // A field is required only where every class behind the key requires it.
            val fieldNames = candidates.flatMap { node -> node.fields.map { it.name } }.distinct()
            fieldNames.map { field ->
                val all = candidates.map { node -> node.fields.firstOrNull { it.name == field } }
                val present = all.filterNotNull()
                Field(field, present.map { it.type }.reduce(::widen), all.all { it?.required == true })
            }
        } else {
            val arity = candidates.map { it.fields.size }.distinct().singleOrNull()
                ?: error("$union.$key: classes ${candidates.map { it.className }} have different arities")
            val types = (0 until arity).map { index -> candidates.map { it.fields[index].type }.reduce(::widen) }
            // Name the fields after the class whose operands already have the widened types.
            val named = candidates.firstOrNull { node -> node.fields.map { it.type } == types } ?: candidates.first()
            named.fields.mapIndexed { index, field -> Field(field.name, types[index], true) }
        }
        return Variant(variantName(key), key, shape, fields, candidates.any { it.shorthand })
    }

    private fun node(branch: JsonObject): Node {
        val metadata = branch.getValue(NODE).jsonObject
        val key = metadata.getValue("key").jsonPrimitive.content
        val shape = Shape.valueOf(metadata.getValue("shape").jsonPrimitive.content)
        val operands = metadata["operands"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        val className = metadata.getValue("class").jsonPrimitive.content
        if (shape == Shape.Literal) {
            return Node(className, key, shape, listOf(Field(operands.single(), type(branch - NODE), true)), false)
        }
        val shorthand = "anyOf" in branch
        val operator = if (shorthand) branch.alternatives().first() else branch
        val payload = operator.getValue("properties").jsonObject.getValue(key).jsonObject
        val fields = when (shape) {
            Shape.Operand -> listOf(Field(operands.single(), type(payload), true))
            Shape.Operands -> payload.getValue("prefixItems").jsonArray.zip(operands) { item, operand ->
                Field(operand, type(item.jsonObject), true)
            }
            Shape.Fields -> when {
                // A fixed token, such as Kumulant's `{"input":"x"}`: one string field.
                "const" in payload -> return Node(className, key, Shape.Operand, listOf(Field(VALUE, type(payload), true)), false)
                payload.type() == "object" -> fields(payload)
                else -> return Node(className, key, Shape.Operand, listOf(Field(operands.firstOrNull() ?: VALUE, type(payload), true)), false)
            }
            Shape.Literal -> error("unreachable")
        }
        return Node(className, key, shape, fields, shorthand)
    }

    private fun fields(definition: JsonObject): List<Field> {
        val required = definition["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().toSet()
        return definition["properties"]?.jsonObject.orEmpty().map { (name, schema) ->
            Field(name, type(schema.jsonObject), name in required)
        }
    }

    private fun type(schema: JsonObject): Type {
        schema["\$ref"]?.let { return Type.Ref(names.getValue(it.jsonPrimitive.content.removePrefix(DEFS))) }
        schema["const"]?.let { return Type.Enum(listOf(it.jsonPrimitive.content)) }
        schema["enum"]?.let { values -> return Type.Enum(values.jsonArray.map { it.jsonPrimitive.content }) }
        schema["anyOf"]?.let { alternatives ->
            val (nulls, values) = alternatives.jsonArray.map { it.jsonObject }.partition { it.type() == "null" }
            require(nulls.size == 1 && values.size == 1) { "unsupported alternatives $schema" }
            return Type.Nullable(type(values.single()))
        }
        return when (schema.type()) {
            null -> if (schema.isEmpty() || schema["type"] is JsonArray) Type.Json else error("unsupported schema $schema")
            "string" -> Type.Str
            "integer" -> Type.Integer
            "number" -> Type.Number
            "boolean" -> Type.Bool
            "array" -> {
                require("prefixItems" !in schema) { "unsupported tuple $schema" }
                Type.ListOf(type(schema.getValue("items").jsonObject))
            }
            "object" -> {
                require(schema["properties"]?.jsonObject.isNullOrEmpty()) { "unsupported inline object $schema" }
                val members = schema["additionalProperties"]?.jsonObject
                if (members.isNullOrEmpty()) Type.JsonObject else Type.MapOf(type(members))
            }
            else -> error("unsupported schema $schema")
        }
    }

    /** The narrowest type covering both [a] and [b]. */
    private fun widen(a: Type, b: Type): Type = when {
        a == b -> a
        a is Type.Nullable || b is Type.Nullable -> Type.Nullable(widen(a.nonNull(), b.nonNull()))
        a is Type.Enum && b is Type.Enum -> Type.Enum((a.values + b.values).distinct())
        a is Type.ListOf && b is Type.ListOf -> Type.ListOf(widen(a.item, b.item))
        a is Type.MapOf && b is Type.MapOf -> Type.MapOf(widen(a.value, b.value))
        setOf(a, b) == setOf(Type.Integer, Type.Number) -> Type.Number
        a is Type.Ref && b is Type.Ref -> Type.Ref(names.getValue(covering(definition(a.name), definition(b.name))))
        a is Type.Ref && literal(definition(a.name)) == b -> a
        b is Type.Ref && literal(definition(b.name)) == a -> b
        else -> error("cannot widen $a and $b")
    }

    private fun covering(a: String, b: String): String {
        val root = familyRoots[a]
        require(root != null && root == familyRoots[b]) { "cannot widen unrelated $a and $b" }
        val needed = keys.getValue(a) + keys.getValue(b)
        return familyRoots.filterValues { it == root }.keys.filter { keys.getValue(it).containsAll(needed) }
            .minBy { keys.getValue(it).size }
    }

    private fun literal(union: String): Type? =
        nodes[union]?.singleOrNull { it.shape == Shape.Literal }?.fields?.single()?.type

    private fun definition(name: String): String = names.entries.single { it.value == name }.key

    private fun Type.nonNull(): Type = if (this is Type.Nullable) type else this

    private fun JsonObject.alternatives(): List<JsonObject> = getValue("anyOf").jsonArray.map { it.jsonObject }

    private fun JsonObject.type(): String? = (get("type") as? JsonPrimitive)?.contentOrNull

    private operator fun JsonObject.minus(key: String): JsonObject = JsonObject(this.filterKeys { it != key })

    companion object {
        private const val DEFS = "#/\$defs/"
        private const val NODE = "x-eignex-node"
        private const val VALUE = "value"

        /** Declarations whose simple names collide with another library's. */
        private val RENAMES = mapOf("com.eignex.kumulant.schema.expr.BoolExpr" to "StatBoolExpr")

        fun variantName(key: String): String = key.replaceFirstChar { it.uppercaseChar() }

        fun read(schema: JsonElement): Model = SchemaReader(schema.jsonObject).read()
    }
}
