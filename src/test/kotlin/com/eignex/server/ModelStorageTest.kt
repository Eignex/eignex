package com.eignex.server

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.test.*

class ModelStorageTest {
    private val definition = """{"stat":{"sum":{}},"seed":3}"""

    @Test
    fun `models return with their definitions after a restart`() {
        val storage = InMemoryModelStorage()
        lateinit var id: UUID
        lateinit var created: JsonElement
        testApplication {
            application { resourceApi(ServerState(storage = storage)) }
            id = client.model(definition).id
            created = client.get("/v1/models/$id").objectBody().getValue("definition")
        }
        testApplication {
            application { resourceApi(ServerState(storage = storage)) }
            assertEquals(listOf(id), client.get("/v1/models").let { wireJson.parseToJsonElement(it.bodyAsText()) }.jsonArray.map { UUID.fromString(it.jsonObject.getValue("id").jsonPrimitive.content) })
            assertEquals(created, client.get("/v1/models/$id").objectBody().getValue("definition"))
        }
    }

    @Test
    fun `deleted models stay deleted after a restart`() {
        val storage = InMemoryModelStorage()
        lateinit var id: UUID
        testApplication {
            application { resourceApi(ServerState(storage = storage)) }
            id = client.model(definition).id
            assertEquals(HttpStatusCode.NoContent, client.delete("/v1/models/$id").status)
        }
        testApplication {
            application { resourceApi(ServerState(storage = storage)) }
            assertEquals(HttpStatusCode.NotFound, client.get("/v1/models/$id").status)
        }
    }

    @Test
    fun `a failed storage write creates no model and keeps its capacity`() = testApplication {
        val storage = object : ModelStorage by InMemoryModelStorage() {
            var failing = true
            override fun insert(model: StoredModel) = if (failing) error("storage unavailable") else Unit
        }
        application { resourceApi(ServerState(ServerConfig(maxModels = 1), storage)) }
        assertEquals(HttpStatusCode.InternalServerError, client.send("/v1/models", definition).status)
        assertEquals("[]", client.get("/v1/models").bodyAsText())
        storage.failing = false
        assertEquals(HttpStatusCode.Created, client.send("/v1/models", definition).status)
    }

    @Test
    fun `a failed storage delete keeps the model`() = testApplication {
        val storage = object : ModelStorage by InMemoryModelStorage() {
            override fun delete(id: UUID) = error("storage unavailable")
        }
        application { resourceApi(ServerState(storage = storage)) }
        val model = client.model(definition)
        assertEquals(HttpStatusCode.InternalServerError, client.delete("/v1/models/${model.id}").status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/models/${model.id}").status)
    }
}
