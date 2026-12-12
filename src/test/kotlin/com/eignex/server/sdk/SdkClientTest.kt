package com.eignex.server.sdk

import com.eignex.sdk.EignexClient
import com.eignex.sdk.EignexException
import com.eignex.sdk.ModelId
import com.eignex.sdk.Query
import com.eignex.sdk.Tickets
import com.eignex.sdk.model.BoolExpr
import com.eignex.sdk.model.DecisionSpaceDef
import com.eignex.sdk.model.IntExpr
import com.eignex.sdk.model.LinearLearning
import com.eignex.sdk.model.ModelDefinition
import com.eignex.sdk.model.ModelObjective
import com.eignex.sdk.model.RegressionPosterior
import com.eignex.sdk.model.StatSpec
import com.eignex.sdk.model.VarSpec
import com.eignex.server.resourceApi
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class SdkClientTest {
    private fun ApplicationTestBuilder.sdk(): EignexClient {
        application { resourceApi() }
        return EignexClient("", client)
    }

    @Test
    fun `statistic models observe and read back their definition`() = testApplication {
        val sdk = sdk()
        val definition = ModelDefinition(stat = StatSpec.Ewma(alpha = 0.1))
        val id = sdk.createModel(definition)
        sdk.observe(id, buildJsonObject { put("value", 42.0) })
        val model = sdk.getModel(id)
        assertEquals(definition, model.definition)
        assertEquals(42.0, model.state.getValue("mean").jsonPrimitive.double)
    }

    @Test
    fun `known objectives recommend the optimum for the given context`() = testApplication {
        val sdk = sdk()
        val id = sdk.createModel(
            ModelDefinition(
                space = DecisionSpaceDef(
                    variables = mapOf("workers" to VarSpec.Int(1, 8)),
                    context = mapOf("load" to VarSpec.Int(1, 8)),
                    constraints = mapOf("capacity" to BoolExpr.Ge(IntExpr.Ref("workers"), IntExpr.Ref("load"))),
                ),
                objective = ModelObjective(minimize = "workers"),
            ),
        )
        val decision = sdk.recommend(id, Query(given = buildJsonObject { put("load", 3) }))
        assertEquals("optimal", decision.status)
        assertEquals(3, assertNotNull(decision.values).getValue("workers").jsonPrimitive.int)
    }

    @Test
    fun `measured outcomes propose and accept feedback by proposal id`() = testApplication {
        val sdk = sdk()
        val id = sdk.createModel(
            ModelDefinition(
                space = DecisionSpaceDef(variables = mapOf("workers" to VarSpec.Int(1, 8))),
                outcome = "latency",
                objective = ModelObjective(minimize = "latency"),
                seed = 42,
            ),
        )
        val proposal = sdk.propose(id, Query(count = 2)).proposals.first()
        sdk.observe(id, assertNotNull(proposal.id), buildJsonObject { put("latency", 82.4) })
        assertEquals("estimated", sdk.recommend(id).status)
        val observed = sdk.getModel(id).state.getValue("observations").jsonPrimitive.int
        assertEquals(1, observed)
    }

    @Test
    fun `linear proposals carry no id and feedback echoes them`() = testApplication {
        val sdk = sdk()
        val id = sdk.createModel(
            ModelDefinition(
                space = DecisionSpaceDef(
                    variables = mapOf("workers" to VarSpec.Int(1, 8)),
                    context = mapOf("load" to VarSpec.Int(1, 8)),
                ),
                outcome = "latency",
                objective = ModelObjective(minimize = "latency"),
                learning = LinearLearning(StatSpec.BayesianRegression(featureSize = 2), RegressionPosterior.MultivariateGaussian),
                seed = 42,
            ),
        )
        val given = buildJsonObject { put("load", 3) }
        val proposals = sdk.propose(id, Query(given = given, count = 2)).proposals
        assertEquals(2, proposals.size)
        for (proposal in proposals) {
            assertNull(proposal.id)
            assertEquals(given, proposal.given)
            sdk.observe(id, proposal, buildJsonObject { put("latency", 40.0) })
        }
        assertEquals(2, sdk.getModel(id).state.getValue("observations").jsonPrimitive.int)
    }

    @Test
    fun `tickets decode with the model as the lookup and take feedback`() = testApplication {
        val sdk = sdk()
        val id = sdk.createModel(
            ModelDefinition(
                space = DecisionSpaceDef(
                    variables = mapOf("workers" to VarSpec.Int(1, 8)),
                    context = mapOf("load" to VarSpec.Int(1, 8)),
                ),
                outcome = "latency",
                objective = ModelObjective(minimize = "latency"),
                learning = LinearLearning(StatSpec.BayesianRegression(featureSize = 2), RegressionPosterior.MultivariateGaussian),
                seed = 42,
            ),
        )
        val model = sdk.getModel(id)
        val given = buildJsonObject { put("load", 4) }
        val ticket = sdk.proposeTicket(id, Query(given = given))
        val decision = Tickets.decode(ticket, model)
        assertNull(decision.id)
        assertEquals(given, decision.given)
        assertEquals(setOf("workers"), decision.values.keys)
        sdk.observe(id, ticket, buildJsonObject { put("latency", 40.0) })
        assertEquals(1, sdk.getModel(id).state.getValue("observations").jsonPrimitive.int)
        assertEquals(given, Tickets.decode(sdk.recommendTicket(id, Query(given = given)), model).given)
        val error = assertFailsWith<EignexException> { sdk.observe(id, ticket.dropLast(1), buildJsonObject { put("latency", 1.0) }) }
        assertEquals("invalid_ticket", error.code)
    }

    @Test
    fun `errors carry the status and code`() = testApplication {
        val sdk = sdk()
        val error = assertFailsWith<EignexException> { sdk.getModel(ModelId(Uuid.random())) }
        assertEquals(404, error.status)
        assertEquals("not_found", error.code)
    }

    @Test
    fun `deleted models leave the listing`() = testApplication {
        val sdk = sdk()
        val id = sdk.createModel(ModelDefinition(stat = StatSpec.Mean))
        assertEquals(listOf(id), sdk.listModels())
        sdk.deleteModel(id)
        assertEquals(emptyList(), sdk.listModels())
    }
}
