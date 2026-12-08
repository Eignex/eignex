package com.eignex.server.model

import com.eignex.combo.bo.SearchTransform
import com.eignex.combo.decisions.CompiledDecisionSpace
import com.eignex.combo.decisions.Context
import com.eignex.combo.decisions.DecisionSpaceDef
import com.eignex.combo.decisions.conditionedProblem
import com.eignex.combo.shared.LinearFeatureProjection
import com.eignex.klause.formats.json.ProblemJson
import com.eignex.skema.SchemaJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class NativeProblemDefinitionTest {
    @Test
    fun `canonical problem document survives model serialization without schema lowering`() {
        val problem = ProblemJson.default.decodeFromString(
            """
            {"bools":2,"ints":[{"lower":3000000000,"upper":3000000010,"values":[[3000000000,3000000002],[3000000009,3000000010]]}],
             "reals":[{}],"factors":[{"clause":{"literals":[0,2]}},
               {"table":{"vars":[0],"tuples":[[3000000000],[3000000010]]}}],
             "implied":[1],"symmetryBreaking":true,"settings":{"largeSpanThreshold":123456},
             "semantics":{"declared":{"format":"SMTLIB"},"effective":{"format":"SMTLIB","pinAbsentOptionalValues":false}}}
            """.trimIndent(),
        )
        val definition = ModelDefinition(problem = problem)
        val document = Json.parseToJsonElement(SchemaJson.encodeToString(definition)).jsonObject
        assertEquals(ProblemJson.default.encodeToJsonElement(problem), document["problem"])
        val restored = SchemaJson.decodeFromString<ModelDefinition>(document.toString()).problem!!
        assertEquals(
            ProblemJson.default.encodeToJsonElement(problem),
            ProblemJson.default.encodeToJsonElement(restored),
        )
        assertEquals(problem.factors.map { it::class }, restored.factors.map { it::class })
        assertEquals(123456L, restored.settings.largeSpanThreshold)
        assertTrue(restored.semantics.hasOverrides)
        val space = CompiledDecisionSpace.fromProblem(restored)
        assertSame(restored, space.problem)
        assertSame(restored, space.conditionedProblem(Context.Empty))
        assertEquals(3000000010L, space.problem.intBounds.upper(0))
        assertFalse(3000000005L in space.problem.intDomainOrNull(0)!!)
        assertEquals(Double.NEGATIVE_INFINITY, space.problem.realLower[0])
        assertEquals(4, SearchTransform(space).featureSize)
        assertEquals(4, LinearFeatureProjection(space).featureSize)
        assertFailsWith<IllegalArgumentException> {
            ModelDefinition(problem = problem, space = DecisionSpaceDef())
        }
    }
}
