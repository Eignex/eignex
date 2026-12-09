package com.eignex.server

import com.eignex.server.model.SolverBudget
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.test.*

class SolverSettingsRoutesTest {
    private val search = """
        "space": {
          "spaces": {"child":{"variables":{"x":{"int":[1,4]},"y":{"int":[1,4]}},"constraints":{"product":{"eq":[{"mul":[{"ref":"x"},{"ref":"y"}]},4]},"distinct":{"allDifferent":[{"ref":"x"},{"ref":"y"}]}}}}
        },
        "objective": {"minimize":"child.x"}
    """.trimIndent()

    @Test
    fun `solver settings are stored with the model definition`() = testApplication {
        application { resourceApi() }
        val model = client.model("""{$search, "solver":{"decisions":5000,"forestTrees":4}}""")
        val solver = client.get("/v1/models/${model.id}").objectBody().getValue("definition").jsonObject.getValue("solver").jsonObject
        assertEquals(5000, solver.getValue("decisions").jsonPrimitive.int)
        assertEquals(4, solver.getValue("forestTrees").jsonPrimitive.int)
    }

    @Test
    fun `settings above the server limit are rejected without creating a model`() = testApplication {
        application { resourceApi(ServerState(ServerConfig(
            solverDefaults = SolverBudget(decisions = 100),
            solverLimits = ServerConfig().solverLimits.copy(decisions = 1_000),
        ))) }
        val response = client.send("/v1/models", """{$search, "solver":{"decisions":1001}}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("invalid_request", response.objectBody().getValue("code").jsonPrimitive.content)
        assertTrue("solver.decisions" in response.objectBody().getValue("message").jsonPrimitive.content)
        assertEquals("[]", client.get("/v1/models").bodyAsText())
    }

    @Test
    fun `a model's decision budget bounds its search`() = testApplication {
        application { resourceApi() }
        val bounded = client.model("""{$search, "solver":{"decisions":1}}""")
        val unbounded = client.model("{$search}")
        val status = { response: JsonObject -> response.getValue("status").jsonPrimitive.content }
        assertEquals("optimal", status(client.send("/v1/models/${unbounded.id}/recommend", "{}").objectBody()))
        assertNotEquals("optimal", status(client.send("/v1/models/${bounded.id}/recommend", "{}").objectBody()))
    }

    @Test
    fun `request deadlines above the configured maximum are rejected`() = testApplication {
        application { resourceApi(ServerState(ServerConfig(defaultTimeoutMillis = 500, maxTimeoutMillis = 1_000))) }
        val model = client.model("{$search}")
        val response = client.send("/v1/models/${model.id}/recommend", """{"timeoutMillis":1001}""")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue("1000" in response.objectBody().getValue("message").jsonPrimitive.content)
    }

    @Test
    fun `bodies above the configured size are rejected`() = testApplication {
        application { resourceApi(ServerState(ServerConfig(maxBodyBytes = 64))) }
        val response = client.send("/v1/models", "{$search}")
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }
}
