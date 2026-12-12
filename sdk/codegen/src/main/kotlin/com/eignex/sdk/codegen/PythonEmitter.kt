package com.eignex.sdk.codegen

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Emits Python definition types that describe the wire JSON itself: records and variant payloads
 * as `TypedDict`s and unions as type aliases, so definitions are plain dicts that `json.dumps`
 * sends unchanged and a type checker verifies. A union variant is `{key: payload}`, or its bare
 * key when it has a shorthand; a family's variants are named after the family root.
 */
class PythonEmitter(private val model: Model) {
    /** File name to contents. */
    fun emit(): Map<String, String> = mapOf("model.py" to buildString {
        appendLine(HEADER)
        appendLine("from __future__ import annotations")
        appendLine()
        appendLine("from collections.abc import Mapping, Sequence")
        appendLine("from typing import Literal, NotRequired, TypeAlias, TypedDict")
        appendLine()
        appendLine("JsonValue: TypeAlias = \"str | int | float | bool | None | Sequence[JsonValue] | Mapping[str, JsonValue]\"")
        appendLine("\"\"\"Any JSON value.\"\"\"")
        appendLine()
        appendLine("JsonObject: TypeAlias = \"Mapping[str, JsonValue]\"")
        appendLine("\"\"\"A JSON object with arbitrary members.\"\"\"")
        appendLine()
        appendLine()
        appendLine("class Empty(TypedDict):")
        appendLine("    \"\"\"An empty payload, `{}`.\"\"\"")
        for (declaration in model.declarations) {
            appendLine()
            appendLine()
            append(
                when (declaration) {
                    is Record -> typedDict(declaration.name, declaration.fields)
                    is Union -> union(declaration)
                    is Composite -> alias(declaration.name, declaration.members.joinToString(" | "))
                },
            )
        }
    })

    /** Examples of whole definitions, typed so a type checker verifies them against [Model.root]. */
    fun examples(examples: String): String = buildString {
        appendLine(HEADER.replace("sdk/schema/model-definition.json", "sdk/schema/definition-examples.json"))
        appendLine("from typing import TypedDict")
        appendLine()
        appendLine("from eignex.generated.model import ${model.root}")
        appendLine()
        appendLine()
        appendLine("class Example(TypedDict):")
        appendLine("    definition: ${model.root}")
        appendLine("    canonical: ${model.root}")
        appendLine()
        appendLine()
        append("examples: list[Example] = ")
        appendLine(literal(Json.parseToJsonElement(examples), ""))
    }

    private fun union(union: Union): String = buildString {
        val root = union.root ?: union.name
        if (union.root == null) {
            for (variant in union.variants) {
                append(variant("$root${variant.name}", variant))
                appendLine()
                appendLine()
            }
        }
        append(alias(union.name, union.variants.joinToString(" | ") { "$root${it.name}" }))
    }

    private fun variant(name: String, variant: Variant): String = buildString {
        val payload = when (variant.shape) {
            Shape.Fields -> if (variant.fields.isEmpty()) "Empty" else {
                append(typedDict("${name}Payload", variant.fields))
                appendLine()
                appendLine()
                "${name}Payload"
            }
            Shape.Operand -> render(variant.fields.single().type)
            Shape.Operands -> {
                val types = variant.fields.map { render(it.type) }
                "tuple[${types.joinToString()}] | list[${types.distinct().joinToString(" | ")}]"
            }
            Shape.Literal -> return alias(name, render(variant.fields.single().type))
        }
        if (variant.shorthand) {
            append(typedDict("${name}Keyed", listOf(Field(variant.key, Type.Ref(payload), true))))
            appendLine()
            appendLine()
            append(alias(name, "Literal[\"${variant.key}\"] | ${name}Keyed"))
        } else {
            append(typedDict(name, listOf(Field(variant.key, Type.Ref(payload), true))))
        }
    }

    private fun alias(name: String, type: String) = "$name: TypeAlias = \"${type.replace("\"", "'")}\"\n"

    private fun typedDict(name: String, fields: List<Field>): String = buildString {
        fun annotation(field: Field) = render(field.type).let { if (field.required) it else "NotRequired[$it]" }
        // A field named like a type would shadow it in the class body's annotations.
        val shadowing = TYPE_NAMES + model.declarations.map { it.name }
        if (fields.all { it.name.matches(IDENTIFIER) && it.name !in KEYWORDS && it.name !in shadowing }) {
            appendLine("class $name(TypedDict):")
            if (fields.isEmpty()) appendLine("    pass")
            for (field in fields) appendLine("    ${field.name}: ${annotation(field)}")
        } else {
            appendLine("$name = TypedDict(")
            appendLine("    \"$name\",")
            appendLine("    {")
            for (field in fields) appendLine("        \"${field.name}\": \"${annotation(field).replace("\"", "'")}\",")
            appendLine("    },")
            appendLine(")")
        }
    }

    private fun render(type: Type): String = when (type) {
        Type.Str -> "str"
        Type.Integer -> "int"
        Type.Number -> "float"
        Type.Bool -> "bool"
        Type.Json -> "JsonValue"
        Type.JsonObject -> "JsonObject"
        is Type.Nullable -> "${render(type.type)} | None"
        is Type.ListOf -> "Sequence[${render(type.item)}]"
        is Type.MapOf -> "Mapping[str, ${render(type.value)}]"
        is Type.Ref -> type.name
        is Type.Enum -> "Literal[${type.values.joinToString { "\"$it\"" }}]"
    }

    /** [element] as a Python literal. */
    private fun literal(element: JsonElement, indent: String): String = when (element) {
        JsonNull -> "None"
        is JsonPrimitive -> when {
            element.isString -> element.toString()
            element.content == "true" -> "True"
            element.content == "false" -> "False"
            else -> element.content
        }
        is JsonArray -> if (element.isEmpty()) "[]" else element.joinToString(",\n", "[\n", ",\n$indent]") {
            "$indent    ${literal(it, "$indent    ")}"
        }
        is JsonObject -> if (element.isEmpty()) "{}" else element.entries.joinToString(",\n", "{\n", ",\n$indent}") {
            "$indent    ${JsonPrimitive(it.key)}: ${literal(it.value, "$indent    ")}"
        }
    }

    companion object {
        const val HEADER = "# Generated by sdk/codegen from sdk/schema/model-definition.json. Do not edit."
        private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val TYPE_NAMES = setOf(
            "str", "int", "float", "bool", "list", "tuple", "dict", "Literal", "Mapping", "Sequence",
            "NotRequired", "TypeAlias", "TypedDict", "JsonValue", "JsonObject", "Empty",
        )
        private val KEYWORDS = setOf(
            "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class", "continue",
            "def", "del", "elif", "else", "except", "finally", "for", "from", "global", "if", "import", "in",
            "is", "lambda", "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with", "yield",
        )
    }
}
