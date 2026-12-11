package com.eignex.sdk.codegen

/** A wire type, independent of any target language. */
sealed interface Type {
    data object Str : Type
    data object Integer : Type
    data object Number : Type
    data object Bool : Type

    /** Any JSON value. */
    data object Json : Type

    /** A JSON object with arbitrary members. */
    data object JsonObject : Type

    data class Nullable(val type: Type) : Type
    data class ListOf(val item: Type) : Type
    data class MapOf(val value: Type) : Type

    /** A named record or union. */
    data class Ref(val name: String) : Type

    /** A string enum, named after the field that declares it. */
    data class Enum(val values: List<String>) : Type
}

data class Field(val name: String, val type: Type, val required: Boolean)

/** How a variant's fields appear under its key. */
enum class Shape {
    /** An object of named fields. */
    Fields,

    /** One field's value. */
    Operand,

    /** An array of field values in order. */
    Operands,

    /** A bare value without a key. */
    Literal,
}

/**
 * One alternative of a union family, identified by its wire [key]. [shorthand] variants also
 * encode as the bare key when every field is absent.
 */
data class Variant(
    val name: String,
    val key: String,
    val shape: Shape,
    val fields: List<Field>,
    val shorthand: Boolean,
)

sealed interface Declaration {
    val name: String
}

data class Record(override val name: String, val fields: List<Field>) : Declaration

/**
 * A union of [variants]. A family's root union declares every variant; a [root] names the union
 * whose variants are a superset of this one's.
 */
data class Union(
    override val name: String,
    val variants: List<Variant>,
    val root: String?,
) : Declaration

/** A union of whole [members] unions; a key in several members resolves to the first that decodes it. */
data class Composite(override val name: String, val members: List<String>) : Declaration

/** Every declaration a model definition reaches, and the name of the definition itself. */
data class Model(val root: String, val declarations: List<Declaration>) {
    val byName: Map<String, Declaration> = declarations.associateBy { it.name }
}
