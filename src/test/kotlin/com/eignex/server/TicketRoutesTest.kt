package com.eignex.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.test.*

class TicketRoutesTest {
    private val linear = """, "learning":{"regression":{"bayesianRegression":{"featureSize":3}},"posterior":"multivariateGaussian"}"""

    private fun learned(learning: String) = """
        {"space":{"variables":{"workers":{"int":[1,8]}},
          "context":{"load":{"int":[1,8]}},
          "constraints":{"capacity":{"ge":[{"ref":"workers"},{"ref":"load"}]}},
          "interactions":[{"name":"workers_load",
            "lhs":{"kind":"IntContext","path":["context","load"]},
            "rhs":{"kind":"IntDecision","path":["workers"]}}]},
         "outcome":"reward","objective":{"maximize":"reward"},"seed":42$learning}
    """.trimIndent()

    private suspend fun HttpClient.layout(model: UUID): TicketLayout =
        wireJson.decodeFromJsonElement(get("/v1/models/$model").objectBody().getValue("ticket"))

    private suspend fun HttpClient.ticket(path: String, body: String = "{}"): String {
        val response = send(path, body)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.bodyAsText()
    }

    private suspend fun HttpClient.observe(model: UUID, ticket: String, reward: Double = 1.0): HttpResponse =
        send("/v1/models/$model/observe/$ticket", """{"values":{"reward":$reward}}""")

    private suspend fun HttpResponse.code() = status to objectBody().getValue("code").jsonPrimitive.content

    private suspend fun HttpClient.observations(model: UUID) =
        get("/v1/models/$model").objectBody().getValue("state").jsonObject.getValue("observations").jsonPrimitive.int

    @Test
    fun `a linear ticket packs the proposal and trains when observed`() = testApplication {
        application { resourceApi() }
        val model = client.model(learned(linear)).id
        val layout = client.layout(model)
        assertEquals(
            listOf("workers" to ColumnRole.Value, "load" to ColumnRole.Given),
            layout.columns.map { it.name to it.role },
        )
        val ticket = client.ticket("/v1/models/$model/propose/ticket", """{"given":{"load":3}}""")
        assertTrue(ticket.all { it.isLetterOrDigit() })
        val decoded = layout.decode(ticket)
        assertNull(decoded.proposal)
        assertEquals(buildJsonObject { put("load", 3) }, decoded.given)
        assertTrue(decoded.values.getValue("workers").jsonPrimitive.int in 3..8)

        repeat(2) { assertEquals(HttpStatusCode.OK, client.observe(model, ticket).status) }
        assertEquals(2, client.observations(model))
        val recommended = layout.decode(client.ticket("/v1/models/$model/recommend/ticket", """{"given":{"load":5}}"""))
        assertEquals(buildJsonObject { put("load", 5) }, recommended.given)
        assertEquals(HttpStatusCode.BadRequest, client.send("/v1/models/$model/propose/ticket", """{"count":2,"given":{"load":3}}""").status)
    }

    @Test
    fun `a forest ticket names its retained proposal`() = testApplication {
        application { resourceApi() }
        val model = client.model(learned("")).id
        val layout = client.layout(model)
        val ticket = client.ticket("/v1/models/$model/propose/ticket", """{"given":{"load":2}}""")
        val decoded = layout.decode(ticket)
        val pending = client.get("/v1/models/$model").stateBody().getValue("proposals").jsonArray.single().jsonObject
        assertEquals(pending.getValue("id").jsonPrimitive.long, decoded.proposal)
        assertEquals(pending["values"], decoded.values)
        assertEquals(pending["given"], decoded.given)

        assertEquals(HttpStatusCode.OK, client.observe(model, ticket).status)
        assertEquals(HttpStatusCode.Conflict to "proposal_closed", client.observe(model, ticket).code())
        // A recommendation reserves nothing, so the forest cannot take feedback for it.
        val recommended = client.ticket("/v1/models/$model/recommend/ticket", """{"given":{"load":2}}""")
        assertEquals(HttpStatusCode.BadRequest, client.observe(model, recommended).status)
    }

    @Test
    fun `a recommendation ticket decodes to the recommended decision`() = testApplication {
        application { resourceApi() }
        val model = client.model("""
            {"space":{"variables":{"workers":{"int":[-4,8]},"cache":"bool",
               "mode":{"nominal":["fast","safe","lean"]},"ratio":{"float":{"min":0.0,"max":1.0}}},
              "context":{"load":{"int":[1,8]}},
              "constraints":{"capacity":{"ge":[{"ref":"workers"},{"ref":"load"}]}}},
             "objective":{"minimize":"workers"}}
        """.trimIndent()).id
        val layout = client.layout(model)
        assertEquals(
            setOf(ColumnType.Int, ColumnType.Bool, ColumnType.Nominal, ColumnType.Float),
            layout.columns.map { it.type }.toSet(),
        )
        val recommendation = client.send("/v1/models/$model/recommend", """{"given":{"load":6}}""").objectBody()
        val decoded = layout.decode(client.ticket("/v1/models/$model/recommend/ticket", """{"given":{"load":6}}"""))
        assertEquals(recommendation["values"], decoded.values)
        assertEquals(recommendation["given"], decoded.given)
        assertEquals(HttpStatusCode.BadRequest to "unsupported_operation", client.observe(model, layout.encode(decoded)).code())
    }

    @Test
    fun `native tickets keep exact contexts and the columns the caller gave`() = testApplication {
        application { resourceApi() }
        val model = client.model("""
            {"problem":{"bools":1,"reals":[{}]},"outcome":"reward",
             "objective":{"maximize":"reward"},"seed":42$linear}
        """.trimIndent().replace("\"featureSize\":3", "\"featureSize\":2")).id
        val layout = client.layout(model)
        assertTrue(layout.columns.all { it.role == ColumnRole.Chosen })
        val ticket = client.ticket("/v1/models/$model/propose/ticket", """{"given":{"reals.0":{"exact":{"pi":{}}}}}""")
        val decoded = layout.decode(ticket)
        assertEquals(setOf("bools.0"), decoded.values.keys)
        val real = decoded.given.getValue("reals.0").jsonObject
        assertEquals(Json.parseToJsonElement("""{"pi":{}}"""), real["exact"])
        assertEquals(Math.PI, real.getValue("approximation").jsonPrimitive.double, 1e-9)
        assertEquals(HttpStatusCode.OK, client.observe(model, ticket).status)
        assertEquals(1, client.observations(model))
    }

    @Test
    fun `tickets carry the statistical inputs they were made under`() = testApplication {
        application { resourceApi() }
        val model = client.model(learned(linear).replace(""""seed":42""", """
            "statistics":{"demand":"mean"},"inputs":{"load":{"statistic":"demand","value":"mean"}},"seed":42
        """.trimIndent())).id
        client.send("/v1/models/$model/observe", """{"statistic":"demand","observation":{"value":2}}""")
        val layout = client.layout(model)
        assertEquals(ColumnRole.Input, layout.columns.single { it.name == "load.mean" }.role)
        val ticket = client.ticket("/v1/models/$model/propose/ticket")
        assertEquals(buildJsonObject { put("load.mean", 2) }, layout.decode(ticket).inputs)
        client.send("/v1/models/$model/observe", """{"statistic":"demand","observation":{"value":6}}""")
        assertEquals(HttpStatusCode.OK, client.observe(model, ticket).status)
        assertEquals(1, client.observations(model))
    }

    @Test
    fun `malformed and foreign tickets are rejected`() = testApplication {
        application { resourceApi() }
        val model = client.model(learned(linear)).id
        val other = client.model(learned(linear)).id
        val ticket = client.ticket("/v1/models/$other/propose/ticket", """{"given":{"load":3}}""")
        assertNotEquals(client.layout(model).check, client.layout(other).check)
        for (bad in listOf(ticket, ticket.dropLast(1), ticket + "0", "not-base62!", "0")) {
            assertEquals(HttpStatusCode.BadRequest to "invalid_ticket", client.observe(model, bad).code(), bad)
        }
        val own = client.ticket("/v1/models/$model/propose/ticket", """{"given":{"load":3}}""")
        val proposal = """{"proposal":1,"values":{"reward":1}}"""
        assertEquals(HttpStatusCode.BadRequest, client.send("/v1/models/$model/observe/$own", proposal).status)
        assertEquals(0, client.observations(model))
    }

    @Test
    fun `models without a decision space have no tickets`() = testApplication {
        application { resourceApi() }
        val bandit = client.model("""{"stat":{"multiArmed":{"nbrArms":2,"policy":{"ucb1":{}}}},"seed":1}""").id
        assertNull(client.get("/v1/models/$bandit").objectBody()["ticket"])
        assertEquals(HttpStatusCode.BadRequest to "unsupported_operation", client.send("/v1/models/$bandit/propose/ticket", "{}").code())
        assertEquals(0, client.get("/v1/models/$bandit").stateBody().let { it["observations"]?.jsonPrimitive?.int ?: 0 })
    }

    @Test
    fun `every column type round-trips through the golden vectors`() {
        for (vector in TicketVectors.generate()) {
            val layout = wireJson.decodeFromJsonElement<TicketLayout>(vector.jsonObject.getValue("layout"))
            val decoded = layout.decode(vector.jsonObject.getValue("ticket").jsonPrimitive.content)
            assertEquals(vector.jsonObject.getValue("decoded").jsonObject["proposal"]?.jsonPrimitive?.long, decoded.proposal)
            assertEquals(vector.jsonObject.getValue("ticket").jsonPrimitive.content, layout.encode(decoded))
        }
    }
}
