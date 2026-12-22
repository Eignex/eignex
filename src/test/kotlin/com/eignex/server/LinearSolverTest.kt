package com.eignex.server

import com.eignex.server.model.ModelDefinition
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Job
import kotlinx.serialization.json.*
import kotlin.test.*

class LinearSolverTest {
    private val linear = """
        "space":{"variables":{"x":{"int":[1,8]},"y":{"int":[1,8]},"z":{"int":[1,8]}},
          "constraints":{"distinct":{"allDifferent":[{"ref":"x"},{"ref":"y"},{"ref":"z"}]}}},
        "objective":{"maximize":"reward"},"outcome":"reward","seed":42,
        "learning":{"regression":{"bayesianRegression":{"featureSize":3}},"posterior":"multivariateGaussian"}
    """.trimIndent()

    @Test
    fun `linear proposals respect the model decision budget`() = testApplication {
        application { resourceApi() }
        val bounded = client.model("""{$linear,"solver":{"decisions":1}}""")
        val normal = client.model("{$linear}")
        assertEquals(1, client.proposals(normal.id).size)
        assertTrue(client.proposals(bounded.id).isEmpty())
    }

    @Test
    fun `cancelling a linear search leaves the next request usable`() {
        val definition = wireJson.decodeFromString<ModelDefinition>("{$linear}")
        ModelResource(definition).use { model ->
            fun propose(job: Job) = model.propose(emptyObject, OperationControl(job))
                .jsonObject.getValue("status").jsonPrimitive.content

            assertEquals("unavailable", propose(Job().apply { cancel() }))
            assertEquals("ready", propose(Job()))
        }
    }
}
