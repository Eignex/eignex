package com.eignex.sdk.codegen

/**
 * Emits Go definition types: records as structs, unions as interfaces with a marker method, and
 * each variant as a struct that writes its own `{key: payload}`. Every union gets a decoder that
 * dispatches on the wire key, and every struct a member decoder, since `encoding/json` cannot
 * decode into an interface. The output is already in gofmt's layout.
 */
class GoEmitter(private val model: Model, private val packageName: String) {
    private val unions = model.declarations.filterIsInstance<Union>()
    private val composites = model.declarations.filterIsInstance<Composite>()
    private val records = model.declarations.filterIsInstance<Record>().map { it.name }.toSet()

    private val parents: Map<String, List<String>> = composites
        .flatMap { composite -> composite.members.map { it to composite.name } }
        .groupBy({ it.first }, { it.second })

    /** Every union, by family root and variant key, that lists that key. */
    private val memberships: Map<Pair<String, String>, List<String>> = unions
        .flatMap { union -> union.variants.map { (union.root ?: union.name) to it.key to union.name } }
        .groupBy({ it.first }, { it.second })

    /** File name to contents. */
    fun emit(): Map<String, String> = mapOf("model_gen.go" to buildString {
        appendLine(HEADER)
        appendLine()
        appendLine("package $packageName")
        appendLine()
        appendLine("import \"encoding/json\"")
        for (declaration in model.declarations) {
            appendLine()
            append(
                when (declaration) {
                    is Record -> struct(declaration.name, declaration.fields) + "\n" +
                        decodeMembers(declaration.name, declaration.fields) + "\n" + recordUnmarshal(declaration.name)
                    is Union -> union(declaration)
                    is Composite -> composite(declaration)
                },
            )
        }
    })

    private fun union(union: Union): String = buildString {
        val root = union.root ?: union.name
        val embedded = listOfNotNull(union.root) + parents[union.name].orEmpty()
        appendLine("// ${union.name} is one of: ${union.variants.joinToString { "$root${it.name}" }}.")
        appendLine("type ${union.name} interface {")
        for (parent in embedded) appendLine("\t$parent")
        appendLine("\tis${union.name}()")
        appendLine("}")
        if (union.root == null) {
            for (variant in union.variants) {
                appendLine()
                append(variant(root, variant))
            }
        }
        appendLine()
        appendLine("func unmarshal${union.name}(raw json.RawMessage) (${union.name}, error) {")
        if (union.root != null) {
            appendLine("\tvalue, err := unmarshal$root(raw)")
            appendLine("\tif err != nil || value == nil {")
            appendLine("\t\treturn nil, err")
            appendLine("\t}")
            appendLine("\tif narrowed, ok := value.(${union.name}); ok {")
            appendLine("\t\treturn narrowed, nil")
            appendLine("\t}")
            appendLine("\treturn nil, unknownKey(\"${union.name}\", wireKey(raw))")
            appendLine("}")
            return@buildString
        }
        appendLine("\tif isNull(raw) {")
        appendLine("\t\treturn nil, nil")
        appendLine("\t}")
        appendLine("\tkey, payload, err := keyed(raw)")
        appendLine("\tif err != nil {")
        appendLine("\t\treturn nil, err")
        appendLine("\t}")
        appendLine("\tswitch key {")
        for (variant in union.variants) {
            val name = "$root${variant.name}"
            appendLine("\tcase \"${if (variant.shape == Shape.Literal) "" else variant.key}\":")
            appendLine("\t\tvar value $name")
            when (variant.shape) {
                Shape.Fields -> {
                    appendLine("\t\tif err := value.decodeMembers(payload); err != nil {")
                    appendLine("\t\t\treturn nil, memberError(\"${variant.key}\", err)")
                    appendLine("\t\t}")
                }
                Shape.Operand, Shape.Literal -> {
                    val field = variant.fields.single()
                    appendLine("\t\tif value.${goName(field.name)}, err = ${decoder(field.type, field.required)}(payload); err != nil {")
                    appendLine("\t\t\treturn nil, memberError(\"${variant.key}\", err)")
                    appendLine("\t\t}")
                }
                Shape.Operands -> {
                    appendLine("\t\tvalues, err := operands(payload, ${variant.fields.size})")
                    appendLine("\t\tif err != nil {")
                    appendLine("\t\t\treturn nil, memberError(\"${variant.key}\", err)")
                    appendLine("\t\t}")
                    variant.fields.forEachIndexed { index, field ->
                        appendLine("\t\tif value.${goName(field.name)}, err = ${decoder(field.type, field.required)}(values[$index]); err != nil {")
                        appendLine("\t\t\treturn nil, memberError(\"${variant.key}\", err)")
                        appendLine("\t\t}")
                    }
                }
            }
            appendLine("\t\treturn value, nil")
        }
        appendLine("\t}")
        appendLine("\treturn nil, unknownKey(\"${union.name}\", key)")
        appendLine("}")
    }

    private fun variant(root: String, variant: Variant): String = buildString {
        val name = "$root${variant.name}"
        val wire = when (variant.shape) {
            Shape.Fields -> "{\"${variant.key}\": {...}}"
            Shape.Operand -> "{\"${variant.key}\": ${variant.fields.single().name}}"
            Shape.Operands -> "{\"${variant.key}\": [${variant.fields.joinToString { it.name }}]}"
            Shape.Literal -> "a bare ${variant.fields.single().name}"
        }
        appendLine("// $name is $wire${if (variant.shorthand) ", or \"${variant.key}\" when empty" else ""}.")
        append(struct(name, variant.fields, tags = variant.shape == Shape.Fields))
        appendLine()
        // gofmt aligns the bodies of consecutive one-line functions.
        val signatures = markers(root, variant).map { "func ($name) is$it()" }
        val width = signatures.maxOf { it.length }
        for (signature in signatures) appendLine("${signature.padEnd(width)} {}")
        appendLine()
        appendLine("// MarshalJSON writes the variant under its wire key.")
        appendLine("func (value $name) MarshalJSON() ([]byte, error) {")
        when (variant.shape) {
            Shape.Fields -> {
                appendLine("\ttype payload $name")
                appendLine("\treturn marshalKeyed(\"${variant.key}\", payload(value), ${variant.shorthand})")
            }
            Shape.Operand -> appendLine("\treturn marshalKeyed(\"${variant.key}\", value.${goName(variant.fields.single().name)}, false)")
            Shape.Operands -> appendLine(
                "\treturn marshalKeyed(\"${variant.key}\", []any{${variant.fields.joinToString { "value.${goName(it.name)}" }}}, false)",
            )
            Shape.Literal -> appendLine("\treturn json.Marshal(value.${goName(variant.fields.single().name)})")
        }
        appendLine("}")
        if (variant.shape == Shape.Fields) {
            appendLine()
            append(decodeMembers(name, variant.fields))
        }
    }

    /** Unions, and the composites containing them, that a variant belongs to. */
    private fun markers(root: String, variant: Variant): List<String> {
        val listed = memberships.getValue(root to variant.key)
        return (listed + listed.flatMap { parents[it].orEmpty() }).distinct()
    }

    private fun composite(composite: Composite): String = buildString {
        appendLine("// ${composite.name} is any value of: ${composite.members.joinToString()}.")
        appendLine("type ${composite.name} interface {")
        appendLine("\tis${composite.name}()")
        appendLine("}")
        appendLine()
        appendLine("// A key that several members use decodes as the first member that accepts its payload.")
        appendLine("func unmarshal${composite.name}(raw json.RawMessage) (${composite.name}, error) {")
        appendLine("\tif isNull(raw) {")
        appendLine("\t\treturn nil, nil")
        appendLine("\t}")
        appendLine("\tvar first error")
        for (member in composite.members) {
            appendLine("\tif value, err := unmarshal$member(raw); err == nil {")
            appendLine("\t\treturn value, nil")
            appendLine("\t} else if first == nil {")
            appendLine("\t\tfirst = err")
            appendLine("\t}")
        }
        appendLine("\treturn nil, first")
        appendLine("}")
    }

    /** A struct whose columns gofmt would align: names, then types, then tags. */
    private fun struct(name: String, fields: List<Field>, tags: Boolean = true): String = buildString {
        if (fields.isEmpty()) {
            appendLine("type $name struct{}")
            return@buildString
        }
        appendLine("type $name struct {")
        val rows = fields.map { field ->
            val tag = if (tags) "`json:\"${field.name}${if (field.required) "" else ",omitempty"}\"`" else null
            Triple(goName(field.name), goType(field.type, field.required), tag)
        }
        val nameWidth = rows.maxOf { it.first.length }
        val typeWidth = rows.maxOf { it.second.length }
        for ((fieldName, type, tag) in rows) {
            val line = if (tag == null) "${fieldName.padEnd(nameWidth)} $type" else "${fieldName.padEnd(nameWidth)} ${type.padEnd(typeWidth)} $tag"
            appendLine("\t$line")
        }
        appendLine("}")
    }

    private fun decodeMembers(name: String, fields: List<Field>): String = buildString {
        appendLine("func (value *$name) decodeMembers(raw json.RawMessage) error {")
        appendLine("\t${if (fields.isEmpty()) "_" else "found"}, err := members(raw)")
        appendLine("\tif err != nil {")
        appendLine("\t\treturn err")
        appendLine("\t}")
        for (field in fields) {
            appendLine("\tif member, ok := found[\"${field.name}\"]; ok {")
            appendLine("\t\tif value.${goName(field.name)}, err = ${decoder(field.type, field.required)}(member); err != nil {")
            appendLine("\t\t\treturn memberError(\"${field.name}\", err)")
            appendLine("\t\t}")
            if (field.required) {
                appendLine("\t} else {")
                appendLine("\t\treturn missingMember(\"${field.name}\")")
            }
            appendLine("\t}")
        }
        appendLine("\treturn nil")
        appendLine("}")
    }

    private fun recordUnmarshal(name: String): String = buildString {
        appendLine("// UnmarshalJSON decodes the record, including the unions it holds.")
        appendLine("func (value *$name) UnmarshalJSON(raw []byte) error {")
        appendLine("\treturn value.decodeMembers(raw)")
        appendLine("}")
    }

    /** Whether a Go value of [type] can be absent without a pointer. */
    private fun nilable(type: Type): Boolean = when (type) {
        Type.Json, Type.JsonObject, is Type.ListOf, is Type.MapOf -> true
        is Type.Ref -> type.name !in records
        else -> false
    }

    private fun goType(type: Type, required: Boolean): String {
        val base = if (type is Type.Nullable) type.type else type
        val pointer = (!required || type is Type.Nullable) && !nilable(base)
        return (if (pointer) "*" else "") + render(base)
    }

    private fun render(type: Type): String = when (type) {
        Type.Str, is Type.Enum -> "string"
        Type.Integer -> "int64"
        Type.Number -> "float64"
        Type.Bool -> "bool"
        Type.Json -> "any"
        Type.JsonObject -> "map[string]any"
        is Type.Nullable -> goType(type, required = true)
        is Type.ListOf -> "[]${goType(type.item, required = true)}"
        is Type.MapOf -> "map[string]${goType(type.value, required = true)}"
        is Type.Ref -> type.name
    }

    /** An expression for the decoder of a value of [type], matching [goType]. */
    private fun decoder(type: Type, required: Boolean): String {
        val base = if (type is Type.Nullable) type.type else type
        val plain = when (base) {
            is Type.ListOf -> "listOf(${decoder(base.item, required = true)})"
            is Type.MapOf -> "mapOf(${decoder(base.value, required = true)})"
            is Type.Ref -> if (base.name in records) "decodeJSON[${base.name}]" else "unmarshal${base.name}"
            else -> "decodeJSON[${render(base)}]"
        }
        val pointer = (!required || type is Type.Nullable) && !nilable(base)
        return if (pointer) "pointerOf($plain)" else plain
    }

    private fun goName(name: String): String = name.replaceFirstChar { it.uppercaseChar() }

    companion object {
        const val HEADER = "// Code generated by sdk/codegen from sdk/schema/model-definition.json. DO NOT EDIT."
    }
}
