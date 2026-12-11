package com.eignex.sdk.codegen

/**
 * Emits Kotlin definition types: records as data classes, union families as sealed interfaces
 * with their variants nested in the family root, serialized through skema's compact vocabularies.
 */
class KotlinEmitter(private val model: Model, private val packageName: String) {
    private val unions = model.declarations.filterIsInstance<Union>()
    private val composites = model.declarations.filterIsInstance<Composite>()

    /** Composites each root union belongs to, as extra supertypes. */
    private val parents: Map<String, List<String>> = composites
        .flatMap { composite -> composite.members.map { it to composite.name } }
        .groupBy({ it.first }, { it.second })

    /** Every union, by variant key, that lists that key; a variant implements each of them. */
    private val memberships: Map<Pair<String, String>, List<String>> = unions
        .flatMap { union -> union.variants.map { (union.root ?: union.name) to it.key to union.name } }
        .groupBy({ it.first }, { it.second })

    /** File name to contents. */
    fun emit(): Map<String, String> =
        model.declarations.associate { "${it.name}.kt" to file(it) } + ("ModelCatalog.kt" to catalog())

    private fun file(declaration: Declaration): String = buildString {
        appendLine(HEADER)
        appendLine("package $packageName")
        appendLine()
        val body = when (declaration) {
            is Record -> record(declaration)
            is Union -> union(declaration)
            is Composite -> composite(declaration)
        }
        imports(body).forEach { appendLine("import $it") }
        appendLine()
        append(body)
    }

    private fun record(record: Record): String = buildString {
        appendLine("@Serializable")
        append(dataClass(record.name, record.fields, emptySet(), supertypes = emptyList(), indent = ""))
    }

    private fun union(union: Union): String = buildString {
        val supertypes = listOfNotNull(union.root) + parents[union.name].orEmpty()
        val supertype = supertypes.takeIf { it.isNotEmpty() }?.joinToString(prefix = " : ").orEmpty()
        appendLine("@Serializable(with = ${union.name}Serializer::class)")
        if (union.root != null) {
            appendLine("public sealed interface ${union.name}$supertype")
        } else {
            val scope = union.variants.map { it.name }.toSet()
            appendLine("public sealed interface ${union.name}$supertype {")
            union.variants.forEachIndexed { index, variant ->
                if (index > 0) appendLine()
                appendLine("    @Serializable")
                val supertypes = memberships.getValue(union.name to variant.key)
                append(dataClass(variant.name, variant.fields, scope, supertypes, indent = "    "))
            }
            appendLine("}")
        }
        appendLine()
        val root = union.root ?: union.name
        appendLine("public object ${union.name}Serializer : CompactSerializer<${union.name}>(")
        appendLine("    \"$packageName.${union.name}\",")
        appendLine("    ${union.name}::class,")
        appendLine("    ModelCatalog.catalog,")
        appendLine("    {")
        appendLine("        listOf(")
        for (variant in union.variants) appendLine("            ${node(root, variant)},")
        appendLine("        )")
        appendLine("    },")
        appendLine(")")
    }

    private fun composite(composite: Composite): String = buildString {
        appendLine("@Serializable(with = ${composite.name}Serializer::class)")
        appendLine("public sealed interface ${composite.name}")
        appendLine()
        appendLine("public object ${composite.name}Serializer : CompactSerializer<${composite.name}>(")
        appendLine("    \"$packageName.${composite.name}\",")
        appendLine("    ${composite.name}::class,")
        appendLine("    ModelCatalog.catalog,")
        appendLine("    { ${composite.members.joinToString(" + ") { "${it}Serializer.nodes" }} },")
        appendLine(")")
    }

    private fun node(root: String, variant: Variant): String {
        val arguments = buildList {
            add("\"${variant.key}\"")
            if (variant.shape != Shape.Fields) {
                add("JsonNodeShape.${variant.shape.name}")
                variant.fields.forEach { add("\"${it.name}\"") }
            }
            if (variant.shape == Shape.Literal && variant.fields.single().type == Type.Number) {
                add("mapping = ModelCatalog.WholeNumbers(\"${variant.fields.single().name}\")")
            }
        }
        return "jsonNode<$root.${variant.name}>(${arguments.joinToString()})"
    }

    private fun dataClass(
        name: String,
        fields: List<Field>,
        scope: Set<String>,
        supertypes: List<String>,
        indent: String,
    ): String = buildString {
        val inherits = supertypes.takeIf { it.isNotEmpty() }?.joinToString(prefix = " : ").orEmpty()
        val enums = fields.mapNotNull { field -> enumOf(field.type)?.let { enumName(field) to it } }
        val inner = scope + enums.map { it.first }
        if (fields.isEmpty()) {
            appendLine("${indent}public data object $name$inherits")
            return@buildString
        }
        appendLine("${indent}public data class $name(")
        for (field in fields) {
            val type = render(field.type, field, inner)
            val declared = if (field.required) type else type.removeSuffix("?") + "? = null"
            appendLine("$indent    public val ${identifier(field.name)}: $declared,")
        }
        append("$indent)$inherits")
        if (enums.isEmpty()) {
            appendLine()
            return@buildString
        }
        appendLine(" {")
        enums.forEachIndexed { index, (enumName, values) ->
            if (index > 0) appendLine()
            appendLine("$indent    @Serializable")
            appendLine("$indent    public enum class $enumName { ${values.joinToString { identifier(it) }} }")
        }
        appendLine("$indent}")
    }

    private fun render(type: Type, field: Field, scope: Set<String>): String = when (type) {
        Type.Str -> qualified("String", "kotlin.String", scope)
        Type.Integer -> qualified("Long", "kotlin.Long", scope)
        Type.Number -> qualified("Double", "kotlin.Double", scope)
        Type.Bool -> qualified("Boolean", "kotlin.Boolean", scope)
        Type.Json -> qualified("JsonElement", "kotlinx.serialization.json.JsonElement", scope)
        Type.JsonObject -> qualified("JsonObject", "kotlinx.serialization.json.JsonObject", scope)
        is Type.Nullable -> render(type.type, field, scope) + "?"
        is Type.ListOf -> qualified("List", "kotlin.collections.List", scope) + "<${render(type.item, field, scope)}>"
        is Type.MapOf -> qualified("Map", "kotlin.collections.Map", scope) +
            "<${qualified("String", "kotlin.String", scope)}, ${render(type.value, field, scope)}>"
        is Type.Ref -> qualified(type.name, "$packageName.${type.name}", scope)
        is Type.Enum -> enumName(field)
    }

    private fun qualified(simple: String, full: String, scope: Set<String>) = if (simple in scope) full else simple

    private fun enumOf(type: Type): List<String>? = when (type) {
        is Type.Enum -> type.values
        is Type.Nullable -> enumOf(type.type)
        is Type.ListOf -> enumOf(type.item)
        is Type.MapOf -> enumOf(type.value)
        else -> null
    }

    private fun enumName(field: Field) = field.name.replaceFirstChar { it.uppercaseChar() }

    private fun catalog(): String = buildString {
        appendLine(HEADER)
        appendLine("package $packageName")
        appendLine()
        appendLine("import com.eignex.skema.schemaJsonConfig")
        appendLine("import com.eignex.skema.serialization.JsonNodeCatalog")
        appendLine("import com.eignex.skema.serialization.JsonPayloadMapping")
        appendLine("import kotlinx.serialization.KSerializer")
        appendLine("import kotlinx.serialization.json.Json")
        appendLine("import kotlinx.serialization.json.JsonElement")
        appendLine("import kotlinx.serialization.json.JsonObject")
        appendLine("import kotlinx.serialization.json.JsonPrimitive")
        appendLine("import kotlinx.serialization.json.double")
        appendLine("import kotlinx.serialization.json.jsonObject")
        appendLine("import kotlinx.serialization.json.jsonPrimitive")
        appendLine("import kotlin.reflect.KClass")
        appendLine()
        val shared = composites.flatMap { composite ->
            composite.members.flatMap { member ->
                (model.byName.getValue(member) as Union).variants.map { it.key to "$member.${it.name}" }
            }.groupBy({ it.first }, { it.second }).values.filter { it.size > 1 }.flatten()
        }.distinct()
        appendLine("/** Compact vocabularies of the model definition, and the JSON format the server reads. */")
        appendLine("public object ModelCatalog {")
        if (shared.isNotEmpty()) {
            appendLine("    // Variants whose key another member of a composite also uses, tried in member order.")
            appendLine("    private val shared: Map<KClass<*>, KSerializer<*>> = mapOf(")
            for (variant in shared) appendLine("        $variant::class to $variant.serializer(),")
            appendLine("    )")
            appendLine()
        }
        appendLine("    public val catalog: JsonNodeCatalog = JsonNodeCatalog(")
        if (shared.isNotEmpty()) {
            appendLine("        resolve = { candidates, payload ->")
            appendLine("            candidates.firstOrNull { candidate ->")
            appendLine("                val serializer = shared[candidate.type] ?: return@firstOrNull false")
            appendLine("                runCatching { json.decodeFromJsonElement(serializer, payload) }.isSuccess")
            appendLine("            } ?: candidates.first()")
            appendLine("        },")
        }
        appendLine("        serializers = {")
        appendLine("            listOf(")
        for (union in unions + composites) appendLine("                ${union.name}Serializer,")
        appendLine("            )")
        appendLine("        },")
        appendLine("    )")
        appendLine()
        appendLine("    public val json: Json = Json { schemaJsonConfig() }")
        appendLine()
        appendLine("    /** A number literal; whole numbers print without a fraction, as the server writes them. */")
        appendLine("    internal class WholeNumbers(private val field: String) : JsonPayloadMapping {")
        appendLine("        override fun encode(body: JsonObject): JsonElement {")
        appendLine("            val literal = body.values.single().jsonPrimitive")
        appendLine("            val whole = literal.double.toLong()")
        appendLine("            return if (whole.toDouble().toBits() == literal.double.toBits()) JsonPrimitive(whole) else literal")
        appendLine("        }")
        appendLine()
        appendLine("        override fun decode(payload: JsonElement): JsonObject = JsonObject(mapOf(field to payload))")
        appendLine()
        appendLine("        override fun payloadSchema(body: JsonObject): JsonObject =")
        appendLine("            body.getValue(\"properties\").jsonObject.getValue(field).jsonObject")
        appendLine("    }")
        appendLine("}")
    }

    private fun imports(body: String): List<String> = listOf(
        "com.eignex.skema.serialization.CompactSerializer" to "CompactSerializer<",
        "com.eignex.skema.serialization.JsonNodeShape" to "JsonNodeShape.",
        "com.eignex.skema.serialization.jsonNode" to "jsonNode<",
        "kotlinx.serialization.Serializable" to "@Serializable",
        "kotlinx.serialization.json.JsonElement" to "JsonElement",
        "kotlinx.serialization.json.JsonObject" to "JsonObject",
    ).filter { (_, usage) ->
        Regex("(?<![.\\w])${Regex.escape(usage)}").containsMatchIn(body)
    }.map { it.first }

    private fun identifier(name: String) = if (name in KEYWORDS || !name.matches(IDENTIFIER)) "`$name`" else name

    companion object {
        const val HEADER = "// Generated by sdk/codegen from sdk/schema/model-definition.json. Do not edit."

        private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

        private val KEYWORDS = setOf(
            "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface",
            "is", "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias",
            "typeof", "val", "var", "when", "while",
        )
    }
}
