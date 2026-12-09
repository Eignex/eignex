package com.eignex.server

import com.eignex.server.model.SolverBudget

/** Operational limits and solver budgets, read from `EIGNEX_SERVER_*` and `EIGNEX_SOLVER_*` variables. */
internal data class ServerConfig(
    val host: String = "127.0.0.1",
    val port: Int = 8080,
    val maxModels: Int = 1000,
    val workers: Int = 2,
    val queueCapacity: Int = 64,
    val defaultTimeoutMillis: Long = 30_000,
    val maxTimeoutMillis: Long = 300_000,
    val maxBodyBytes: Long = 2L * 1024 * 1024,
    val checkpointIntervalMillis: Long = 60_000,
    val solverDefaults: SolverBudget = SolverBudget(),
    val solverLimits: SolverBudget = SolverBudget(
        decisions = 1_000_000, searchDecisions = 100_000, searchFlips = 20_000,
        candidateBatch = 256, candidatePool = 2_048, forestTrees = 100,
    ),
) {
    init {
        require(port in 1..65_535) { "EIGNEX_SERVER_PORT must be between 1 and 65535" }
        require(maxModels > 0) { "EIGNEX_SERVER_MAX_MODELS must be positive" }
        require(workers > 0) { "EIGNEX_SERVER_WORKERS must be positive" }
        require(queueCapacity >= 0) { "EIGNEX_SERVER_QUEUE_CAPACITY must not be negative" }
        require(maxTimeoutMillis > 0) { "EIGNEX_SERVER_MAX_TIMEOUT_MILLIS must be positive" }
        require(defaultTimeoutMillis in 1..maxTimeoutMillis) {
            "EIGNEX_SERVER_DEFAULT_TIMEOUT_MILLIS must be between 1 and EIGNEX_SERVER_MAX_TIMEOUT_MILLIS"
        }
        require(maxBodyBytes > 0) { "EIGNEX_SERVER_MAX_BODY_BYTES must be positive" }
        require(checkpointIntervalMillis > 0) { "EIGNEX_SERVER_CHECKPOINT_INTERVAL_MILLIS must be positive" }
        require(solverDefaults.within(solverLimits)) { "EIGNEX_SOLVER_* defaults must not exceed their limits" }
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): ServerConfig {
            fun long(name: String, default: Long): Long =
                environment[name]?.let { requireNotNull(it.toLongOrNull()) { "$name must be an integer" } } ?: default
            fun int(name: String, default: Int): Int =
                environment[name]?.let { requireNotNull(it.toIntOrNull()) { "$name must be an integer" } } ?: default
            fun solver(suffix: String, base: SolverBudget) = SolverBudget(
                decisions = long("EIGNEX_SOLVER_DECISIONS$suffix", base.decisions),
                searchDecisions = long("EIGNEX_SOLVER_SEARCH_DECISIONS$suffix", base.searchDecisions),
                searchFlips = long("EIGNEX_SOLVER_SEARCH_FLIPS$suffix", base.searchFlips),
                candidateBatch = int("EIGNEX_SOLVER_CANDIDATE_BATCH$suffix", base.candidateBatch),
                candidatePool = int("EIGNEX_SOLVER_CANDIDATE_POOL$suffix", base.candidatePool),
                forestTrees = int("EIGNEX_SOLVER_FOREST_TREES$suffix", base.forestTrees),
            )
            val defaults = ServerConfig()
            return ServerConfig(
                host = environment["EIGNEX_SERVER_HOST"] ?: defaults.host,
                port = int("EIGNEX_SERVER_PORT", defaults.port),
                maxModels = int("EIGNEX_SERVER_MAX_MODELS", defaults.maxModels),
                workers = int("EIGNEX_SERVER_WORKERS", defaults.workers),
                queueCapacity = int("EIGNEX_SERVER_QUEUE_CAPACITY", defaults.queueCapacity),
                defaultTimeoutMillis = long("EIGNEX_SERVER_DEFAULT_TIMEOUT_MILLIS", defaults.defaultTimeoutMillis),
                maxTimeoutMillis = long("EIGNEX_SERVER_MAX_TIMEOUT_MILLIS", defaults.maxTimeoutMillis),
                maxBodyBytes = long("EIGNEX_SERVER_MAX_BODY_BYTES", defaults.maxBodyBytes),
                checkpointIntervalMillis = long(
                    "EIGNEX_SERVER_CHECKPOINT_INTERVAL_MILLIS", defaults.checkpointIntervalMillis,
                ),
                solverDefaults = solver("", defaults.solverDefaults),
                solverLimits = solver("_LIMIT", defaults.solverLimits),
            )
        }
    }
}
