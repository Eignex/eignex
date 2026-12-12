package com.eignex.server.model

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SpecVersion
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ModelSchemaTest {
    private val committed = File("sdk/schema/model-definition.json")

    @Test
    fun `committed schema matches the definition serializers`() {
        val generated = Json.parseToJsonElement(Json.encodeToString(JsonObject.serializer(), ModelSchema.generate()))
        assertEquals(
            generated,
            Json.parseToJsonElement(committed.readText()),
            "sdk/schema/model-definition.json is stale; run ./gradlew updateModelSchema",
        )
    }

    @Test
    fun `committed ticket vectors match the ticket codec`() {
        assertEquals(
            com.eignex.server.TicketVectors.generate(),
            Json.parseToJsonElement(File("sdk/schema/ticket-vectors.json").readText()),
            "sdk/schema/ticket-vectors.json is stale; run ./gradlew updateModelSchema",
        )
    }

    @Test
    fun `schema is valid draft 2020-12`() {
        val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        val metaSchema = factory.getSchema(SchemaLocation.of("https://json-schema.org/draft/2020-12/schema"))
        assertTrue(metaSchema.validate(ObjectMapper().readTree(committed.readText())).isEmpty())
    }
}
