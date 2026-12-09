package com.eignex.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ServerConfigTest {
    @Test
    fun `environment variables override limits and solver budgets`() {
        val config = ServerConfig.fromEnvironment(mapOf(
            "EIGNEX_SERVER_MAX_MODELS" to "5",
            "EIGNEX_SERVER_MAX_TIMEOUT_MILLIS" to "60000",
            "EIGNEX_SOLVER_DECISIONS" to "500",
            "EIGNEX_SOLVER_DECISIONS_LIMIT" to "5000",
        ))
        assertEquals(5, config.maxModels)
        assertEquals(60_000, config.maxTimeoutMillis)
        assertEquals(500, config.solverDefaults.decisions)
        assertEquals(5_000, config.solverLimits.decisions)
        assertEquals(ServerConfig().solverDefaults.searchFlips, config.solverDefaults.searchFlips)
    }

    @Test
    fun `malformed values name their variable`() {
        val error = assertFailsWith<IllegalArgumentException> {
            ServerConfig.fromEnvironment(mapOf("EIGNEX_SERVER_WORKERS" to "two"))
        }
        assertTrue("EIGNEX_SERVER_WORKERS" in error.message.orEmpty())
    }

    @Test
    fun `solver defaults cannot exceed their limits`() {
        assertFailsWith<IllegalArgumentException> {
            ServerConfig.fromEnvironment(mapOf("EIGNEX_SOLVER_FOREST_TREES" to "500"))
        }
    }

    @Test
    fun `the default timeout must fit the maximum`() {
        assertFailsWith<IllegalArgumentException> {
            ServerConfig.fromEnvironment(mapOf("EIGNEX_SERVER_MAX_TIMEOUT_MILLIS" to "1000"))
        }
    }
}
