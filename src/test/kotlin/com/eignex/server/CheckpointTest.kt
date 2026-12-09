package com.eignex.server

import com.eignex.kumulant.schema.statStateModule
import com.eignex.server.model.ModelState
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.test.*

class CheckpointTest {
    private val statistics = """{"statistics":{"latency":{"ewma":{"alpha":0.1}},"total":{"sum":{}}}}"""
    private val bandit = """{"stat":{"multiArmed":{"nbrArms":2,"policy":{"ucb1":{}}}},"seed":1}"""
    private val stateJson = Json { serializersModule = statStateModule; allowSpecialFloatingPointValues = true }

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
}
