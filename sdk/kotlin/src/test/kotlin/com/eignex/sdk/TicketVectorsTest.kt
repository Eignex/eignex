package com.eignex.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TicketVectorsTest {
    private val vectors = Json.parseToJsonElement(File("../schema/ticket-vectors.json").readText()).jsonArray.map { it.jsonObject }
    private val json = Json { ignoreUnknownKeys = true }

    private fun JsonObject.layout() = json.decodeFromJsonElement(TicketLayout.serializer(), getValue("layout"))
    private fun JsonObject.ticket() = getValue("ticket").jsonPrimitive.content

    @Test
    fun `golden tickets decode to their decisions`() {
        for (vector in vectors) {
            val decoded = Tickets.decode(vector.ticket(), vector.layout())
            val expected = vector.getValue("decoded").jsonObject
            assertEquals(expected["proposal"]?.jsonPrimitive?.long, decoded.id?.value)
            assertEquals(expected["values"], decoded.values)
            assertEquals(expected["given"], decoded.given)
            assertEquals(expected.getValue("inputs").jsonObject, decoded.inputs ?: JsonObject(emptyMap()))
        }
    }

    @Test
    fun `damaged or foreign tickets are rejected`() {
        val vector = vectors.first()
        val layout = vector.layout()
        val ticket = vector.ticket()
        for (bad in listOf(ticket.dropLast(1), ticket + "0", "0")) {
            assertFailsWith<IllegalArgumentException>(bad) { Tickets.decode(bad, layout) }
        }
        assertFailsWith<IllegalArgumentException> { Tickets.decode(ticket, layout.copy(check = layout.check xor 1)) }
    }
}
