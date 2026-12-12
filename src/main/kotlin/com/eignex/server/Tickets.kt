package com.eignex.server

import com.eignex.kencode.Base62
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.math.BigInteger
import java.util.zip.CRC32

/** Version of the ticket bit layout; a decoder rejects any other. */
internal const val TICKET_VERSION = 1

/**
 * How one model packs a decision into a ticket: a version byte, a 16-bit [check] that ties the
 * ticket to its model, then a bit stream. The stream holds a flag and varint for a proposal
 * identifier, one bit per [ColumnRole.Chosen] column saying whether the caller gave it, then each
 * column's value in order, padded with zero bits to a whole byte. Base62 turns the bytes into text.
 */
@Serializable
data class TicketLayout(
    val version: Int,
    /** Low 16 bits of a CRC-32 over the model identifier and its columns. */
    val check: Int,
    val columns: List<TicketColumn>,
)

/** One packed value, named as it appears in a decision's `values`, `given` or `inputs`. */
@Serializable
data class TicketColumn(
    val name: String,
    val type: ColumnType,
    val role: ColumnRole,
    /** Bounds of an [ColumnType.Int] column, packed as the offset from [min]. */
    val min: Long? = null,
    val max: Long? = null,
    /** Labels of a [ColumnType.Nominal] column, packed as the label's index. */
    val labels: List<String>? = null,
)

@Serializable
enum class ColumnType {
    /** One bit. */
    @SerialName("bool") Bool,

    /** The offset from `min` in the fewest bits that hold `max - min`. */
    @SerialName("int") Int,

    /** The label index in the fewest bits that hold the last index. */
    @SerialName("nominal") Nominal,

    /** An IEEE 754 binary64 value. */
    @SerialName("float") Float,

    /** An integer of any width: zigzag, then 7-bit groups low first, each with a continuation bit. */
    @SerialName("integer") Integer,

    /**
     * A two-bit tag, then 0: a binary64 number; 1: a rational as text; 2: a binary64 approximation
     * (NaN when it has none) and the exact Klause real as compact JSON text. Text is a varint byte
     * length and UTF-8 bytes.
     */
    @SerialName("real") Real,
}

@Serializable
enum class ColumnRole {
    /** A decision value, under `values`. */
    @SerialName("value") Value,

    /** A caller context, under `given`. */
    @SerialName("given") Given,

    /** A statistical input bound when the decision was made, under `inputs`. */
    @SerialName("input") Input,

    /** A native column the caller either gave or left to the solver, as the ticket's flag says. */
    @SerialName("chosen") Chosen,
}

/** A decoded ticket, in the shape of a proposal. */
internal data class Ticket(val proposal: Long?, val values: JsonObject, val given: JsonObject, val inputs: JsonObject)

internal fun ticketLayout(model: java.util.UUID, columns: List<TicketColumn>): TicketLayout {
    val crc = CRC32()
    crc.update(model.toString().toByteArray())
    crc.update(wireJson.encodeToString(columns).toByteArray())
    return TicketLayout(TICKET_VERSION, (crc.value and 0xFFFF).toInt(), columns)
}

private fun bitsFor(largest: Long): Int = 64 - java.lang.Long.numberOfLeadingZeros(largest)

internal fun TicketLayout.encode(ticket: Ticket): String {
    val out = BitWriter()
    out.write(version.toLong(), 8)
    out.write(check.toLong(), 16)
    out.write(if (ticket.proposal != null) 1 else 0, 1)
    ticket.proposal?.let { out.varint(BigInteger.valueOf(it)) }
    for (column in columns) if (column.role == ColumnRole.Chosen) out.write(if (column.name in ticket.given) 1 else 0, 1)
    for (column in columns) {
        val source = when (column.role) {
            ColumnRole.Value -> ticket.values
            ColumnRole.Given -> ticket.given
            ColumnRole.Input -> ticket.inputs
            ColumnRole.Chosen -> if (column.name in ticket.given) ticket.given else ticket.values
        }
        out.value(column, requireNotNull(source[column.name]) { "missing ticket column '${column.name}'" })
    }
    return Base62.encode(out.bytes())
}

internal fun TicketLayout.decode(text: String): Ticket = try {
    val input = BitReader(Base62.decode(text))
    require(input.read(8) == version.toLong()) { "unsupported ticket version" }
    require(input.read(16) == check.toLong()) { "the ticket belongs to another model" }
    val proposal = if (input.read(1) == 1L) input.varint().longValueExact() else null
    val given = columns.filter { it.role == ColumnRole.Chosen }.associate { it.name to (input.read(1) == 1L) }
    val values = mutableMapOf<String, JsonElement>()
    val givenValues = mutableMapOf<String, JsonElement>()
    val inputs = mutableMapOf<String, JsonElement>()
    for (column in columns) {
        val target = when (column.role) {
            ColumnRole.Value -> values
            ColumnRole.Given -> givenValues
            ColumnRole.Input -> inputs
            ColumnRole.Chosen -> if (given.getValue(column.name)) givenValues else values
        }
        target[column.name] = input.value(column)
    }
    input.finish()
    Ticket(proposal, JsonObject(values), JsonObject(givenValues), JsonObject(inputs))
} catch (error: IllegalArgumentException) {
    throw ApiException(HttpStatusCode.BadRequest, "invalid_ticket", error.message ?: "malformed ticket")
} catch (error: ArithmeticException) {
    throw ApiException(HttpStatusCode.BadRequest, "invalid_ticket", "malformed ticket")
}

private fun BitWriter.value(column: TicketColumn, element: JsonElement) {
    when (column.type) {
        ColumnType.Bool -> write(if (element.jsonPrimitive.boolean) 1 else 0, 1)
        ColumnType.Int -> {
            val min = requireNotNull(column.min)
            write(element.jsonPrimitive.long - min, bitsFor(requireNotNull(column.max) - min))
        }
        ColumnType.Nominal -> {
            val labels = requireNotNull(column.labels)
            val index = labels.indexOf(element.jsonPrimitive.content)
            require(index >= 0) { "unknown label for '${column.name}'" }
            write(index.toLong(), bitsFor(labels.size - 1L))
        }
        ColumnType.Float -> write(element.jsonPrimitive.double.toRawBits(), 64)
        ColumnType.Integer -> varint(zigzag(java.math.BigDecimal(element.jsonPrimitive.content).toBigIntegerExact()))
        ColumnType.Real -> when {
            element is JsonObject -> {
                write(2, 2)
                val approximation = element["approximation"]?.jsonPrimitive?.doubleOrNull ?: Double.NaN
                write(approximation.toRawBits(), 64)
                text(element.getValue("exact").toString())
            }
            element.jsonPrimitive.isString -> {
                write(1, 2)
                text(element.jsonPrimitive.content)
            }
            else -> {
                write(0, 2)
                write(element.jsonPrimitive.double.toRawBits(), 64)
            }
        }
    }
}

private fun BitReader.value(column: TicketColumn): JsonElement = when (column.type) {
    ColumnType.Bool -> JsonPrimitive(read(1) == 1L)
    ColumnType.Int -> {
        val min = requireNotNull(column.min)
        val max = requireNotNull(column.max)
        val value = min + read(bitsFor(max - min))
        require(value <= max) { "'${column.name}' outside its bounds" }
        JsonPrimitive(value)
    }
    ColumnType.Nominal -> {
        val labels = requireNotNull(column.labels)
        val index = read(bitsFor(labels.size - 1L))
        require(index < labels.size) { "'${column.name}' has no such label" }
        JsonPrimitive(labels[index.toInt()])
    }
    ColumnType.Float -> JsonPrimitive(Double.fromBits(read(64)))
    ColumnType.Integer -> {
        val value = unzigzag(varint())
        if (value.bitLength() < 64) JsonPrimitive(value.toLong()) else JsonPrimitive(value.toString())
    }
    ColumnType.Real -> when (read(2)) {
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
}

private val TWO = BigInteger.TWO

private fun zigzag(value: BigInteger): BigInteger =
    if (value.signum() >= 0) value.shiftLeft(1) else value.negate().shiftLeft(1).subtract(BigInteger.ONE)

private fun unzigzag(value: BigInteger): BigInteger =
    if (value.testBit(0)) value.add(BigInteger.ONE).divide(TWO).negate() else value.shiftRight(1)

/** Bits written most significant first. */
private class BitWriter {
    private val bytes = java.io.ByteArrayOutputStream()
    private var current = 0
    private var used = 0

    fun write(value: Long, width: Int) {
        for (bit in width - 1 downTo 0) {
            current = (current shl 1) or ((value ushr bit) and 1L).toInt()
            if (++used == 8) {
                bytes.write(current)
                current = 0
                used = 0
            }
        }
    }

    fun varint(value: BigInteger) {
        var rest = value
        do {
            val group = rest.toInt() and 0x7F
            rest = rest.shiftRight(7)
            write(((if (rest.signum() > 0) 0x80 else 0) or group).toLong(), 8)
        } while (rest.signum() > 0)
    }

    fun text(value: String) {
        val utf8 = value.toByteArray()
        varint(BigInteger.valueOf(utf8.size.toLong()))
        for (byte in utf8) write(byte.toLong() and 0xFF, 8)
    }

    fun bytes(): ByteArray {
        if (used > 0) write(0, 8 - used)
        return bytes.toByteArray()
    }
}

private class BitReader(private val bytes: ByteArray) {
    private var position = 0

    fun read(width: Int): Long {
        require(position + width <= bytes.size * 8) { "truncated ticket" }
        var value = 0L
        repeat(width) {
            val bit = (bytes[position / 8].toInt() shr (7 - position % 8)) and 1
            value = (value shl 1) or bit.toLong()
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

    /** Require that only zero padding, less than a byte, remains. */
    fun finish() {
        val rest = bytes.size * 8 - position
        require(rest < 8 && (rest == 0 || read(rest) == 0L)) { "trailing ticket data" }
    }
}
