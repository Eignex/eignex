package com.eignex.server.model

import kotlinx.serialization.Serializable

/** Per-model solver budgets; absent fields use the server's configured defaults. */
@Serializable
data class SolverSettings(
    /** Backtracking decisions for each static solve and each learned candidate minimization. */
    val decisions: Long? = null,
    /** Backtracking decisions per round of learned candidate search. */
    val searchDecisions: Long? = null,
    /** Local search flips per round of learned candidate search. */
    val searchFlips: Long? = null,
    /** Candidates generated per learned search round. */
    val candidateBatch: Int? = null,
    /** Candidates retained across learned search rounds; at least [candidateBatch]. */
    val candidatePool: Int? = null,
    /** Trees in the default learner's forest surrogate. */
    val forestTrees: Int? = null,
)

/** Effective solver budgets after applying a model's [SolverSettings] to the server defaults. */
data class SolverBudget(
    val decisions: Long = 100_000,
    val searchDecisions: Long = 10_000,
    val searchFlips: Long = 2_000,
    val candidateBatch: Int = 64,
    val candidatePool: Int = 256,
    val forestTrees: Int = 10,
) {
    init {
        require(decisions > 0 && searchDecisions > 0 && searchFlips > 0) { "solver budgets must be positive" }
        require(candidateBatch > 0 && forestTrees > 0) { "solver budgets must be positive" }
        require(candidatePool >= candidateBatch) { "solver.candidatePool must be at least solver.candidateBatch" }
    }

    /** Whether every budget is at most the corresponding one in [limits]. */
    fun within(limits: SolverBudget): Boolean =
        decisions <= limits.decisions && searchDecisions <= limits.searchDecisions &&
            searchFlips <= limits.searchFlips && candidateBatch <= limits.candidateBatch &&
            candidatePool <= limits.candidatePool && forestTrees <= limits.forestTrees

    /**
     * Apply [settings] to these defaults. With [limits], each requested value must lie between 1 and
     * its limit; without, stored settings are accepted as they were when the model was created.
     */
    fun resolve(settings: SolverSettings?, limits: SolverBudget?): SolverBudget {
        if (settings == null) return this
        fun <T : Comparable<T>> pick(name: String, requested: T?, default: T, limit: T?, one: T): T {
            if (requested == null) return default
            require(requested >= one && (limit == null || requested <= limit)) {
                "solver.$name must be between 1 and ${limit ?: "the server limit"}"
            }
            return requested
        }
        return SolverBudget(
            decisions = pick("decisions", settings.decisions, decisions, limits?.decisions, 1L),
            searchDecisions = pick("searchDecisions", settings.searchDecisions, searchDecisions, limits?.searchDecisions, 1L),
            searchFlips = pick("searchFlips", settings.searchFlips, searchFlips, limits?.searchFlips, 1L),
            candidateBatch = pick("candidateBatch", settings.candidateBatch, candidateBatch, limits?.candidateBatch, 1),
            candidatePool = pick("candidatePool", settings.candidatePool, candidatePool, limits?.candidatePool, 1),
            forestTrees = pick("forestTrees", settings.forestTrees, forestTrees, limits?.forestTrees, 1),
        )
    }
}
