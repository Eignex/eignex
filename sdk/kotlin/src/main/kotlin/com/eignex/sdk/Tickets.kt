package com.eignex.sdk

import com.eignex.kencode.Base62
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.math.BigInteger

/** How a model packs a decision into a ticket, as [EignexClient.getModel] returns it. */
@Serializable
public data class TicketLayout(
    val version: Int,
    val check: Int,
    val columns: List<TicketColumn>,
)

/** One packed value: its [name] under `values`, `given` or `inputs`, its [type] and its [role]. */
@Serializable
public data class TicketColumn(
    val name: String,
    /** `bool`, `int`, `nominal`, `float`, `integer` or `real`. */
    val type: String,
    /** `value`, `given`, `input`, or `chosen` when the ticket says whether the caller gave it. */
    val role: String,
    val min: Long? = null,
    val max: Long? = null,
    val labels: List<String>? = null,
)

/** Reads tickets without contacting the server; the model's layout says how. */
public object Tickets {
    private const val VERSION = 1

    /** The decision in [ticket], as the proposal or recommendation [model] made it. */
    public fun decode(ticket: String, model: ModelDescription): Proposal =
        decode(ticket, requireNotNull(model.ticket) { "this model makes no tickets" })

    /** The decision in [ticket], packed as [layout] describes. Throws [IllegalArgumentException] when malformed. */
    public fun decode(ticket: String, layout: TicketLayout): Proposal {
        require(layout.version == VERSION) { "unsupported ticket layout version ${layout.version}" }
        val input = Bits(Base62.decode(ticket))
        require(input.read(8) == layout.version.toLong()) { "unsupported ticket version" }
        require(input.read(16) == layout.check.toLong()) { "the ticket belongs to another model" }
        val proposal = if (input.read(1) == 1L) ProposalId(input.varint().longValueExact()) else null
        val gave = layout.columns.filter { it.role == "chosen" }.associate { it.name to (input.read(1) == 1L) }
        val values = linkedMapOf<String, JsonElement>()
        val given = linkedMapOf<String, JsonElement>()
        val inputs = linkedMapOf<String, JsonElement>()
        for (column in layout.columns) {
            val target = when (column.role) {
                "value" -> values
                "given" -> given
                "input" -> inputs
                "chosen" -> if (gave.getValue(column.name)) given else values
                else -> throw IllegalArgumentException("unknown column role '${column.role}'")
            }
            target[column.name] = input.value(column)
        }
        input.finish()
        return Proposal(
            id = proposal,
            values = JsonObject(values),
            given = JsonObject(given),
            inputs = JsonObject(inputs).takeIf { it.isNotEmpty() },
        )
    }

    private fun bitsFor(largest: Long): Int = 64 - java.lang.Long.numberOfLeadingZeros(largest)

    private fun Bits.value(column: TicketColumn): JsonElement = when (column.type) {
        "bool" -> JsonPrimitive(read(1) == 1L)
        "int" -> {
            val min = requireNotNull(column.min)
            val max = requireNotNull(column.max)
            val value = min + read(bitsFor(max - min))
            require(value <= max) { "'${column.name}' outside its bounds" }
            JsonPrimitive(value)
        }
        "nominal" -> {
            val labels = requireNotNull(column.labels)
            val index = read(bitsFor(labels.size - 1L))
            require(index < labels.size) { "'${column.name}' has no such label" }
            JsonPrimitive(labels[index.toInt()])
        }
        "float" -> JsonPrimitive(Double.fromBits(read(64)))
        "integer" -> {
            val zigzag = varint()
            val value = if (zigzag.testBit(0)) zigzag.add(BigInteger.ONE).shiftRight(1).negate() else zigzag.shiftRight(1)
            if (value.bitLength() < 64) JsonPrimitive(value.toLong()) else JsonPrimitive(value.toString())
        }
        "real" -> when (read(2)) {
            0L -> JsonPrimitive(Double.fromBits(read(64)))
            1L -> JsonPrimitive(text())
            2L -> {
                val approximation = Double.fromBits(read(64))
                buildJsonObject {
                    put("exact", Json.parseToJsonElement(text()))
                    put("approximation", if (approximation.isNaN()) JsonNull else JsonPrimitive(approximation))
                }
            }
            else -> throw IllegalArgumentException("unknown real tag for '${column.name}'")
        }
        else -> throw IllegalArgumentException("unknown column type '${column.type}'")
    }

    /** Bits read most significant first. */
    private class Bits(private val bytes: ByteArray) {
        private var position = 0

        fun read(width: Int): Long {
            require(position + width <= bytes.size * 8) { "truncated ticket" }
            var value = 0L
            repeat(width) {
                value = (value shl 1) or ((bytes[position / 8].toInt() shr (7 - position % 8)) and 1).toLong()
                position++
            }
            return value
        }

        fun varint(): BigInteger {
            var value = BigInteger.ZERO
            var shift = 0
            while (true) {
                val byte = read(8).toInt()
                value = value.or(BigInteger.valueOf((byte and 0x7F).toLong()).shiftLeft(shift))
                if (byte and 0x80 == 0) return value
                shift += 7
                require(shift < 1 shl 16) { "oversized ticket integer" }
            }
        }

        fun text(): String {
            val length = varint().intValueExact()
            require(length <= bytes.size) { "truncated ticket" }
            return ByteArray(length) { read(8).toByte() }.toString(Charsets.UTF_8)
        }

        fun finish() {
            val rest = bytes.size * 8 - position
            require(rest < 8 && (rest == 0 || read(rest) == 0L)) { "trailing ticket data" }
        }
    }
}
