package com.eignex.server

import com.eignex.combo.bandit.glm.LinearTrialOptimizerState
import com.eignex.kumulant.schema.statStateModule
import com.eignex.server.model.ModelState
import com.eignex.server.model.OptimizerState
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.*
import io.ktor.server.testing.TestApplication
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.test.*

class CheckpointTest {
    private val statistics = """{"statistics":{"latency":{"ewma":{"alpha":0.1}},"total":{"sum":{}}}}"""
    private val bandit = """{"stat":{"multiArmed":{"nbrArms":2,"policy":{"ucb1":{}}}},"seed":1}"""
    private val stateJson = Json { serializersModule = statStateModule; allowSpecialFloatingPointValues = true }
    private val linear = """, "learning":{"regression":{"bayesianRegression":{"featureSize":3}},"posterior":"multivariateGaussian"}"""

    private fun learned(learning: String) = """
        {"space":{"variables":{"workers":{"int":[1,8]}},
          "context":{"load":{"int":[1,8]}},
          "constraints":{"capacity":{"ge":[{"ref":"workers"},{"ref":"load"}]}},
          "interactions":[{"name":"workers_load",
            "lhs":{"kind":"IntContext","path":["context","load"]},
            "rhs":{"kind":"IntDecision","path":["workers"]}}]},
         "outcome":"reward","objective":{"maximize":"reward"},"stat":{"sum":{}},"seed":42$learning}
    """.trimIndent()

    /** Counts saves and keeps only what a durable backend would read back, not the live objects. */
    private inner class CountingStorage : ModelStorage {
        var saves = 0
        private val inner = InMemoryModelStorage()
        override fun load() = inner.load()
        override fun insert(model: StoredModel) = inner.insert(model)
        override fun delete(id: UUID) = inner.delete(id)
        override fun saveState(id: UUID, state: ModelState) {
            saves++
            inner.saveState(id, stateJson.decodeFromString(ModelState.serializer(), stateJson.encodeToString(ModelState.serializer(), state)))
        }
    }

    private fun server(storage: ModelStorage) = TestApplication { application { resourceApi(ServerState(storage = storage)) } }

    private suspend fun HttpClient.observe(model: UUID, proposal: JsonElement): HttpResponse {
        val workers = proposal.jsonObject.getValue("values").jsonObject.getValue("workers").jsonPrimitive.int
        return observe(model, proposal.jsonObject.getValue("id").jsonPrimitive.long, 3.0 * workers - 0.25 * workers * workers)
    }

    private suspend fun HttpClient.observe(model: UUID, proposal: Long, reward: Double = 1.0): HttpResponse =
        send("/v1/models/$model/observe", """{"proposal":$proposal,"values":{"reward":$reward}}""")

    private suspend fun HttpClient.estimates(model: UUID): List<Double> = (2..8).map { workers ->
        send("/v1/models/$model/evaluate", """{"values":{"workers":$workers},"given":{"load":2}}""")
            .objectBody().getValue("objective").jsonObject.getValue("estimate").jsonPrimitive.double
    }

    private fun assertClose(expected: List<Double>, actual: List<Double>) {
        assertEquals(expected.size, actual.size)
        for ((e, a) in expected.zip(actual)) assertEquals(e, a, 1e-9 * maxOf(1.0, kotlin.math.abs(e)))
    }

    private suspend fun HttpClient.errorCode(response: HttpResponse) =
        response.status to response.objectBody().getValue("code").jsonPrimitive.content

    private fun restarted(storage: ModelStorage, block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application { resourceApi(ServerState(storage = storage)) }
            block()
        }

    @Test
    fun `named statistics continue from their checkpoint after a restart`() {
        val storage = CountingStorage()
        lateinit var id: UUID
        lateinit var before: JsonObject
        restarted(storage) {
            id = client.model(statistics).id
            for (value in listOf(40, 44, 42)) {
                for (name in listOf("latency", "total")) {
                    client.send("/v1/models/$id/observe", """{"statistic":"$name","observation":{"value":$value}}""")
                }
            }
            before = client.get("/v1/models/$id").stateBody()
        }
        restarted(storage) {
            assertEquals(before, client.get("/v1/models/$id").stateBody())
            client.send("/v1/models/$id/observe", """{"statistic":"total","observation":{"value":4}}""")
            val total = client.get("/v1/models/$id").stateBody().getValue("statistics").jsonObject.getValue("total")
            assertEquals(130.0, total.jsonObject.getValue("sum").jsonPrimitive.double, 1e-9)
        }
    }

    @Test
    fun `a bandit keeps its arms after a restart`() {
        val storage = CountingStorage()
        lateinit var id: UUID
        lateinit var before: JsonObject
        restarted(storage) {
            id = client.model(bandit).id
            for ((arm, reward) in listOf(0 to 1.0, 1 to 4.0, 1 to 3.0, 0 to 0.5)) {
                client.send("/v1/models/$id/observe", """{"arm":$arm,"reward":$reward}""")
            }
            before = client.get("/v1/models/$id").stateBody()
        }
        restarted(storage) {
            assertEquals(before, client.get("/v1/models/$id").stateBody())
            val choice = client.send("/v1/models/$id/propose", "{}")
            assertEquals(HttpStatusCode.OK, choice.status)
        }
    }

    @Test
    fun `statistical inputs keep their evidence after a restart`() {
        val storage = CountingStorage()
        lateinit var id: UUID
        restarted(storage) {
            id = client.model(statistics).id
            client.send("/v1/models/$id/observe", """{"statistic":"latency","observation":{"value":42}}""")
        }
        val stored = storage.load().single().state!!.statistics.getValue("latency")
        assertEquals(1, stored.observations)
    }

    @Test
    fun `an unchanged model is not saved again`() {
        val storage = CountingStorage()
        val state = ServerState(storage = storage)
        testApplication {
            application { resourceApi(state) }
            val id = client.model(statistics).id
            client.send("/v1/models/$id/observe", """{"statistic":"total","observation":{"value":1}}""")
            runBlocking { state.checkpoint() }
            assertEquals(1, storage.saves)
            runBlocking { state.checkpoint() }
            client.get("/v1/models/$id")
            runBlocking { state.checkpoint() }
            assertEquals(1, storage.saves)
            client.send("/v1/models/$id/observe", """{"statistic":"total","observation":{"value":1}}""")
            runBlocking { state.checkpoint() }
            assertEquals(2, storage.saves)
        }
    }

    @Test
    fun `a checkpoint does not bring back a deleted model`() {
        val storage = CountingStorage()
        restarted(storage) {
            val id = client.model(statistics).id
            client.send("/v1/models/$id/observe", """{"statistic":"total","observation":{"value":1}}""")
            client.delete("/v1/models/$id")
        }
        assertEquals(emptyList(), storage.load())
    }

    @Test
    fun `a state that does not match the definition is rejected`() {
        val storage = InMemoryModelStorage()
        restarted(storage) {
            val id = client.model(statistics).id
            client.send("/v1/models/$id/observe", """{"statistic":"total","observation":{"value":1}}""")
        }
        val model = storage.load().single()
        val state = model.state!!
        storage.saveState(model.id, state.copy(statistics = state.statistics - "total"))
        assertFailsWith<IllegalArgumentException> { ServerState(storage = storage) }
    }

    @Test
    fun `model state round-trips through JSON with Kumulant's state module`() {
        val storage = InMemoryModelStorage()
        restarted(storage) {
            val id = client.model(statistics).id
            client.send("/v1/models/$id/observe", """{"statistic":"latency","observation":{"value":3}}""")
        }
        val state = storage.load().single().state!!
        val text = stateJson.encodeToString(ModelState.serializer(), state)
        assertEquals(state, stateJson.decodeFromString(ModelState.serializer(), text))
    }

    private fun continuesAfterRestart(learning: String) = runBlocking {
        val storage = CountingStorage()
        val twin = server(InMemoryModelStorage()).also { it.start() }
        val twinId = twin.client.model(learned(learning)).id
        var app = server(storage).also { it.start() }
        val id = app.client.model(learned(learning)).id
        val proposals = app.client.proposals(id, """{"count":4,"given":{"load":2}}""")
        assertEquals(proposals, twin.client.proposals(twinId, """{"count":4,"given":{"load":2}}"""))
        for (proposal in proposals.take(3)) {
            assertEquals(HttpStatusCode.OK, app.client.observe(id, proposal).status)
            assertEquals(HttpStatusCode.OK, twin.client.observe(twinId, proposal).status)
        }
        val pending = proposals.last()
        val ids = proposals.map { it.jsonObject.getValue("id").jsonPrimitive.long }
        val closed = ids.first()
        val issued = app.client.get("/v1/models/$id").stateBody()
        app.stop()

        app = server(storage).also { it.start() }
        val restored = app.client.get("/v1/models/$id").stateBody()
        assertEquals(issued["observations"], restored["observations"])
        assertEquals(issued["stat"], restored["stat"])
        assertEquals(listOf(pending), restored.getValue("proposals").jsonArray.toList())
        assertClose(twin.client.estimates(twinId), app.client.estimates(id))
        assertEquals(HttpStatusCode.Conflict to "proposal_closed", app.client.errorCode(app.client.observe(id, closed)))
        assertEquals(HttpStatusCode.NotFound to "unknown_proposal", app.client.errorCode(app.client.observe(id, ids.max() + 1)))

        assertEquals(HttpStatusCode.OK, app.client.observe(id, pending).status)
        assertEquals(HttpStatusCode.OK, twin.client.observe(twinId, pending).status)
        assertClose(twin.client.estimates(twinId), app.client.estimates(id))
        assertEquals(
            twin.client.send("/v1/models/$twinId/recommend", """{"given":{"load":2}}""").objectBody()["values"],
            app.client.send("/v1/models/$id/recommend", """{"given":{"load":2}}""").objectBody()["values"],
        )
        val next = app.client.proposals(id, """{"given":{"load":2}}""").single().jsonObject.getValue("id").jsonPrimitive.long
        assertEquals(ids.max() + 1, next)
        app.stop()
        twin.stop()
    }

    @Test
    fun `a forest learned model continues after a restart`() = continuesAfterRestart("")

    @Test
    fun `a linear learned model continues after a restart`() = continuesAfterRestart(linear)

    @Test
    fun `closed and never issued proposals are told apart before a restart`() {
        for (learning in listOf("", linear)) testApplication {
            application { resourceApi() }
            val id = client.model(learned(learning)).id
            val proposals = client.proposals(id, """{"count":2,"given":{"load":2}}""").map { it.jsonObject.getValue("id").jsonPrimitive.long }
            client.observe(id, proposals[0])
            assertEquals(HttpStatusCode.OK, client.delete("/v1/models/$id/proposals/${proposals[1]}").status)
            for (proposal in proposals) {
                assertEquals(HttpStatusCode.Conflict to "proposal_closed", client.errorCode(client.observe(id, proposal)))
            }
            for (proposal in listOf(0L, proposals.max() + 1)) {
                assertEquals(HttpStatusCode.NotFound to "unknown_proposal", client.errorCode(client.observe(id, proposal)))
            }
        }
    }

    @Test
    fun `a cancelled proposal is checkpointed and stays closed after a restart`() {
        val storage = CountingStorage()
        lateinit var id: UUID
        var proposal = 0L
        val state = ServerState(storage = storage)
        testApplication {
            application { resourceApi(state) }
            id = client.model(learned(linear)).id
            proposal = client.proposals(id, """{"given":{"load":2}}""").single().jsonObject.getValue("id").jsonPrimitive.long
            runBlocking { state.checkpoint() }
            client.delete("/v1/models/$id/proposals/$proposal")
            runBlocking { state.checkpoint() }
            assertEquals(2, storage.saves)
        }
        restarted(storage) {
            assertEquals(HttpStatusCode.Conflict to "proposal_closed", client.errorCode(client.observe(id, proposal)))
            assertTrue(client.get("/v1/models/$id").stateBody().getValue("proposals").jsonArray.isEmpty())
        }
    }

    @Test
    fun `a forest model saves its observations and a linear model a state that does not grow`() {
        fun shape(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapValues { shape(it.value) })
            is JsonArray -> JsonArray(element.map(::shape))
            else -> JsonNull
        }
        val storage = InMemoryModelStorage()
        val state = ServerState(storage = storage)
        val saved = mutableListOf<List<OptimizerState>>()
        testApplication {
            application { resourceApi(state) }
            val models = listOf(client.model(learned("")).id, client.model(learned(linear)).id)
            for (round in 1..3) {
                for (model in models) {
                    for (proposal in client.proposals(model, """{"count":2,"given":{"load":2}}""")) client.observe(model, proposal)
                }
                runBlocking { state.checkpoint() }
                saved += storage.load().map { it.state!!.optimizer!! }
            }
        }
        val forests = saved.map { (it[0] as OptimizerState.Forest).state }
        assertEquals(listOf(2, 4, 6), forests.map { it.observations.size })
        assertTrue(forests.all { it.pending.isEmpty() })
        val linears = saved.map { (it[1] as OptimizerState.Linear).state }
        assertEquals(listOf(2L, 4L, 6L), linears.map { it.observations })
        val shapes = linears.map { shape(stateJson.encodeToJsonElement(LinearTrialOptimizerState.serializer(), it)) }
        assertEquals(1, shapes.distinct().size)
    }

    @Test
    fun `a pending native proposal keeps its given columns after a restart`() {
        for (learning in listOf("", """, "learning":{"regression":{"bayesianRegression":{"featureSize":2}},"posterior":"multivariateGaussian"}""")) {
            val storage = CountingStorage()
            lateinit var id: UUID
            lateinit var proposal: JsonElement
            restarted(storage) {
                id = client.model("""
                    {"problem":{"bools":1,"reals":[{}]},"outcome":"reward",
                     "objective":{"maximize":"reward"},"seed":42$learning}
                """.trimIndent()).id
                proposal = client.proposals(id, """{"given":{"reals.0":0.5}}""").single()
            }
            restarted(storage) {
                assertEquals(listOf(proposal), client.get("/v1/models/$id").stateBody().getValue("proposals").jsonArray.toList())
                val id0 = proposal.jsonObject.getValue("id").jsonPrimitive.long
                assertEquals(HttpStatusCode.OK, client.observe(id, id0).status)
            }
        }
    }

    @Test
    fun `an optimizer state of the other kind is rejected`() {
        val storage = InMemoryModelStorage()
        restarted(storage) {
            client.model(learned(""))
            client.model(learned(linear))
        }
        val (forest, linearModel) = storage.load()
        storage.saveState(linearModel.id, forest.state!!)
        assertFailsWith<IllegalArgumentException> { ServerState(storage = storage) }
    }
}
