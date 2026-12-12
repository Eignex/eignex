package com.eignex.server

import kotlinx.serialization.json.*
import java.util.UUID

/**
 * Golden tickets every SDK decoder must reproduce: each vector holds a layout, a ticket and the
 * decision it decodes to. They cover every column type and role, with and without a proposal.
 */
internal object TicketVectors {
    private val model = UUID.fromString("00000000-0000-4000-8000-000000000001")

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private val cases: List<Pair<List<TicketColumn>, Ticket>> = listOf(
        listOf(
            TicketColumn("cache", ColumnType.Bool, ColumnRole.Value),
            TicketColumn("workers", ColumnType.Int, ColumnRole.Value, 1, 8),
            TicketColumn("load", ColumnType.Int, ColumnRole.Given, 1, 8),
        ) to Ticket(1, json("""{"cache":true,"workers":6}"""), json("""{"load":3}"""), JsonObject(emptyMap())),
        listOf(
            TicketColumn("mode", ColumnType.Nominal, ColumnRole.Value, labels = listOf("fast", "safe", "lean")),
            TicketColumn("offset", ColumnType.Int, ColumnRole.Value, -40, -10),
            TicketColumn("fixed", ColumnType.Int, ColumnRole.Value, 7, 7),
            TicketColumn("ratio", ColumnType.Float, ColumnRole.Value),
            TicketColumn("demand", ColumnType.Float, ColumnRole.Given),
            TicketColumn("load.mean", ColumnType.Float, ColumnRole.Input),
        ) to Ticket(
            null,
            json("""{"mode":"lean","offset":-27,"fixed":7,"ratio":0.1}"""),
            json("""{"demand":-2.5E-12}"""),
            json("""{"load.mean":4.25}"""),
        ),
        listOf(
            TicketColumn("bools.0", ColumnType.Bool, ColumnRole.Chosen),
            TicketColumn("ints.0", ColumnType.Integer, ColumnRole.Chosen),
            TicketColumn("ints.1", ColumnType.Integer, ColumnRole.Chosen),
            TicketColumn("ints.2", ColumnType.Integer, ColumnRole.Chosen),
            TicketColumn("reals.0", ColumnType.Real, ColumnRole.Chosen),
            TicketColumn("reals.1", ColumnType.Real, ColumnRole.Chosen),
            TicketColumn("reals.2", ColumnType.Real, ColumnRole.Chosen),
            TicketColumn("reals.3", ColumnType.Real, ColumnRole.Chosen),
        ) to Ticket(
            9_007_199_254_740_993,
            json("""{"bools.0":false,"ints.0":-300,"ints.2":0,"reals.0":1.5,"reals.2":{"exact":{"exp":"1"},"approximation":2.718281828459045}}"""),
            json("""{"ints.1":"-123456789012345678901234567890","reals.1":"1/3","reals.3":{"exact":{"pi":{}},"approximation":null}}"""),
            JsonObject(emptyMap()),
        ),
    )

    fun generate(): JsonArray = buildJsonArray {
        for ((columns, ticket) in cases) {
            val layout = ticketLayout(model, columns)
            val text = layout.encode(ticket)
            check(layout.decode(text) == ticket) { "ticket vector does not round-trip" }
            add(buildJsonObject {
                put("layout", wireJson.encodeToJsonElement(layout))
                put("ticket", text)
                put("decoded", buildJsonObject {
                    ticket.proposal?.let { put("proposal", it) }
                    put("values", ticket.values)
                    put("given", ticket.given)
                    put("inputs", ticket.inputs)
                })
            })
        }
    }
}
