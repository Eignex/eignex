package com.eignex.server

import com.eignex.combo.bandit.glm.LinearTrialOptimizer
import com.eignex.combo.bo.BayesianOptimizer
import com.eignex.combo.bo.ForestSurrogate
import com.eignex.combo.bo.model.BatchForestConfig
import com.eignex.combo.bo.LocalAndRandomSearch
import com.eignex.combo.bo.OutcomeSpec
import com.eignex.combo.bo.SearchTransform
import com.eignex.combo.bo.Trial
import com.eignex.combo.bo.TrialStatus
import com.eignex.combo.decisions.BanditSample
import com.eignex.combo.decisions.CompiledDecisionSpace
import com.eignex.combo.decisions.DecisionCoordinates
import com.eignex.combo.decisions.compileSpace
import com.eignex.combo.decisions.conditionedProblem
import com.eignex.combo.decisions.minimizeNative
import com.eignex.combo.decisions.pinFloats
import com.eignex.combo.decisions.solveNative
import com.eignex.combo.bandit.glm.LinearLearning
import com.eignex.server.model.ModelDefinition
import com.eignex.server.model.ModelObjective
import com.eignex.server.model.OptimizerState
import com.eignex.server.model.SolverBudget
import com.eignex.combo.shared.HybridDescentSession
import com.eignex.combo.shared.LinearFeatureProjection
import com.eignex.combo.shared.NoFeasibleSampleException
import com.eignex.klause.backtrack.BacktrackParams
import com.eignex.klause.backtrack.BacktrackSolver
import com.eignex.klause.compile.compile
import com.eignex.klause.ir.Problem
import com.eignex.klause.localsearch.LocalSearchParams
import com.eignex.klause.model.*
import com.eignex.klause.propagation.bake
import com.eignex.klause.schema.*
import com.eignex.klause.solver.SolveResult
import com.eignex.klause.solver.objective.LinearObjective
import com.eignex.klause.solver.result.MinimizeResult
import com.eignex.klause.solver.result.QuadraticOptimizationResult
import com.eignex.klause.util.ExecutionControl
import com.eignex.kumulant.core.SeriesStat
import io.ktor.http.HttpStatusCode
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlinx.serialization.json.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class ProblemResource private constructor(
    private val compiled: DecisionCoordinates,
    private val entries: Map<String, SchemaEntry>,
    private val budget: SolverBudget,
) : ManagedResource {
    constructor(schema: com.eignex.skema.SchemaDef<SchemaEntry>, budget: SolverBudget = SolverBudget()) : this(
        compileInput { DecisionCoordinates.of(schema.compile()) }, schema.entries.also(::requireScalarVariables), budget,
    )
    constructor(problem: Problem, budget: SolverBudget = SolverBudget()) : this(DecisionCoordinates.of(problem), emptyMap(), budget)

    override val type = "klause.problem"
    private val native = if (compiled.schema == null) CompiledDecisionSpace.fromProblem(compiled.problem) else null
    private val session = if (native == null) BacktrackSolver(compiled.problem.bake()).session() else null

    fun recommend(goal: ModelObjective?, given: JsonObject, seed: Long, control: OperationControl): JsonObject {
        native?.let { return recommendNative(it, goal, given, seed, control) }
        val pins = realValues(entries, given)
        if (pins.isEmpty()) return recommend(requireNotNull(session), goal, given, seed, control)
        return BacktrackSolver(compiled.pinFloats(pins).bake()).session().use {
            recommend(it, goal, given, seed, control)
        }
    }

    private fun recommend(
        session: com.eignex.klause.solver.Session<BacktrackParams>,
        goal: ModelObjective?, given: JsonObject, seed: Long, control: OperationControl,
    ): JsonObject {
        val params = BacktrackParams(
            maxDecisions = budget.decisions, randomSeed = seed,
            assumptions = assumptions(compiled, entries, given), cancellation = control.cancellation,
        )
        if (goal == null) return selection(session.solve(params), null)
        val objective = when (val spec = entries.getValue(goal.name)) {
            is IntSpec -> compiled.minimize(IntHandle(goal.name, spec.min.toLong(), spec.max.toLong()))
            BoolSpec -> compiled.minimize(BoolHandle(goal.name))
            is FloatSpec -> compiled.minimize(FloatHandle(goal.name, spec.min, spec.max))
            else -> throw IllegalArgumentException("the objective must be numeric or Boolean")
        }
        val result = session.minimize(if (goal.ascending) objective else objective.negated(), params)
        control.checkpoint()
        return buildJsonObject {
            put("status", when (result) {
                is MinimizeResult.Optimal -> if (entries.values.any { it is FloatSpec }) "best_found" else "optimal"
                is MinimizeResult.BestFound -> "best_found"
                is MinimizeResult.Infeasible -> "infeasible"
                is MinimizeResult.Unbounded -> "unbounded"
                is MinimizeResult.Unknown -> "unknown"
            })
            result.assignment?.let { sample ->
                val assignment = values(compiled, entries, sample)
                put("values", assignment)
                put("objective", buildJsonObject { put("name", goal.name); put("value", assignment.getValue(goal.name)) })
            }
        }
    }

    fun evaluate(input: Map<String, JsonElement>, goal: ModelObjective?, control: OperationControl): JsonObject {
        val result = checkedAssignment(
            compiled, entries, JsonObject(input),
            BacktrackParams(maxDecisions = budget.decisions, cancellation = control.cancellation),
        )
        control.checkpoint()
        return selection(result, goal)
    }

    private fun selection(result: SolveResult, goal: ModelObjective?): JsonObject = buildJsonObject {
        put("status", when (result) {
            is SolveResult.Sat -> "feasible"
            is SolveResult.Unsat -> "infeasible"
            is SolveResult.Unknown -> "unknown"
        })
        if (result is SolveResult.Sat) {
            val assignment = values(compiled, entries, result.assignment)
            put("values", assignment)
            goal?.let { put("objective", buildJsonObject { put("name", it.name); put("value", assignment.getValue(it.name)) }) }
        }
    }

    private fun recommendNative(
        space: CompiledDecisionSpace, goal: ModelObjective?, given: JsonObject, seed: Long, control: OperationControl,
    ): JsonObject {
        if (goal == null) return selection(space.solveNative(readContext(space, given),
            BacktrackParams(maxDecisions = budget.decisions, randomSeed = seed, cancellation = control.cancellation)), null)
        val objective = goal?.let { space.coordinates.objective(it.name) } ?: LinearObjective()
        val result = space.minimizeNative(
            if (goal?.ascending == false) objective.negated() else objective, readContext(space, given),
            BacktrackParams(maxDecisions = budget.decisions, randomSeed = seed, cancellation = control.cancellation),
        )
        control.checkpoint()
        return buildJsonObject {
            put("status", when (result) {
                is QuadraticOptimizationResult.Optimal -> if (goal == null) "feasible" else "optimal"
                is QuadraticOptimizationResult.BestFound -> if (goal == null) "feasible" else "best_found"
                is QuadraticOptimizationResult.UnattainedLimit -> "unattained_limit"
                is QuadraticOptimizationResult.Unbounded -> "unbounded"
                is QuadraticOptimizationResult.Infeasible -> "infeasible"
                is QuadraticOptimizationResult.Unknown -> "unknown"
            })
            if (result is QuadraticOptimizationResult.Unknown) put("reason", result.reason.toString())
            if (result is QuadraticOptimizationResult.WithIncumbent) {
                val assignment = values(compiled, entries, result.incumbent.sample)
                put("values", assignment)
                goal?.let { put("objective", buildJsonObject { put("name", it.name); put("value", assignment.getValue(it.name)) }) }
            }
        }
    }

    override fun close() { session?.close() }
}

internal class OptimizerResource private constructor(
    private val space: CompiledDecisionSpace,
    private val entries: Map<String, SchemaEntry>,
    seed: Int,
    maximize: Boolean,
    rewards: SeriesStat<*>? = null,
    learning: LinearLearning? = null,
    private val budget: SolverBudget = SolverBudget(),
) : ManagedResource {
    override val type = if (learning == null) "combo.forest_ei" else "combo.linear"
    constructor(
        definition: com.eignex.combo.decisions.DecisionSpaceDef, seed: Int, maximize: Boolean,
        rewards: SeriesStat<*>? = null, learning: LinearLearning? = null, budget: SolverBudget = SolverBudget(),
    ) : this(compileInput { definition.compileSpace() }, definition.toSchemaDef().entries.also(::requireScalarVariables), seed, maximize, rewards, learning, budget)

    constructor(
        problem: Problem, seed: Int, maximize: Boolean,
        rewards: SeriesStat<*>? = null, learning: LinearLearning? = null, budget: SolverBudget = SolverBudget(),
    ) : this(CompiledDecisionSpace.fromProblem(problem), emptyMap(), seed, maximize, rewards, learning, budget)
    private var activeControl: OperationControl? = null
    private val cancellation = ExecutionControl { activeControl?.cancellation?.invoke() ?: false }
    private val search = HybridDescentSession.klause(
        space,
        localSearch = LocalSearchParams(maxFlips = budget.searchFlips, cancellation = cancellation),
        backtrack = BacktrackParams(maxDecisions = budget.searchDecisions, cancellation = cancellation),
        candidateBatchSize = budget.candidateBatch,
        poolCapacity = budget.candidatePool,
    )
    private val projection = SearchTransform(space)
    private val forest = if (learning == null) BayesianOptimizer(
        projection, ForestSurrogate(BatchForestConfig(nbrTrees = budget.forestTrees)),
        acquisitionOptimizer = LocalAndRandomSearch(projection, search),
        exploration = search,
        randomSeed = seed,
        outcome = OutcomeSpec(maximize = maximize),
        rewards = rewards,
    ) else null
    private val linearSession = if (space.coordinates.schema != null) BacktrackSolver(space.problem.bake()).session() else null
    private val linear = learning?.let { config ->
        LinearTrialOptimizer(
            LinearFeatureProjection(space), config, search,
            { objective, pinned ->
                requireNotNull(linearSession).minimize(objective, BacktrackParams(
                    maxDecisions = budget.decisions, assumptions = pinned, cancellation = cancellation,
                )).assignment
            }, seed, maximize, rewards,
            contextOptimizer = { objective, pinned, context ->
                if (space.coordinates.schema == null) {
                    (space.minimizeNative(objective, context, BacktrackParams(
                        maxDecisions = budget.decisions, assumptions = pinned, cancellation = cancellation,
                    )) as? QuadraticOptimizationResult.WithIncumbent)?.incumbent?.sample
                } else BacktrackSolver(space.conditionedProblem(context).bake()).minimize(
                    objective, BacktrackParams(
                        maxDecisions = budget.decisions, assumptions = pinned, cancellation = cancellation,
                    ),
                ).assignment
            },
        )
    }
    /** Whether outcomes train a linear posterior, which keeps nothing per proposal. */
    val learnsLinearly: Boolean get() = linear != null

    val observationCount: Long get() = linear?.observationCount ?: requireNotNull(forest).store.revision

    fun recommend(given: JsonObject, target: String, control: OperationControl): JsonObject {
        val context = readContext(space, given)
        requireEvidence()
        activeControl = control
        val sample = try {
            linear?.recommend(context) ?: requireNotNull(forest).recommendOrThrow(context)
        } catch (_: NoFeasibleSampleException) {
            return buildJsonObject { put("status", "unknown") }
        } finally { activeControl = null }
        control.checkpoint()
        return prediction(sample, context, target)
    }

    fun evaluate(input: JsonObject, given: JsonObject, target: String, control: OperationControl): JsonObject {
        val context = readContext(space, given)
        val result = checkedAssignment(
            space.coordinates, entries, JsonObject(input + given),
            BacktrackParams(maxDecisions = budget.decisions, cancellation = control.cancellation),
        )
        control.checkpoint()
        return when (result) {
            is SolveResult.Sat -> {
                requireEvidence()
                prediction(BanditSample(result.assignment), context, target)
            }
            is SolveResult.Unsat -> buildJsonObject { put("status", "infeasible") }
            is SolveResult.Unknown -> buildJsonObject { put("status", "unknown") }
        }
    }

    private fun requireEvidence() {
        if (observationCount == 0L) throw ApiException(
            HttpStatusCode.Conflict, "insufficient_evidence", "observe an outcome before requesting an estimate",
        )
    }

    private fun prediction(sample: BanditSample, context: com.eignex.combo.decisions.Context, target: String): JsonObject =
        buildJsonObject {
            put("status", "estimated")
            put("values", values(space.coordinates, entries, sample.sample))
            put("objective", buildJsonObject { put("name", target); put("estimate", (linear?.predict(sample, context) ?: requireNotNull(forest).predict(sample, context)).let { if (it.isFinite()) JsonPrimitive(it) else JsonNull }) })
        }

    override fun close() {
        linearSession?.close()
    }

    /** Reserve up to [count] forest trials under [given]; linear learning proposes through [sample]. */
    fun propose(given: JsonObject, count: Int, control: OperationControl): com.eignex.combo.bo.TrialBatch {
        val context = readContext(space, given)
        activeControl = control
        return try { forestFor().suggest(count, context) } finally { activeControl = null }
    }

    /** Up to [count] distinct linear proposals under [given], none of which the optimizer keeps. */
    fun sample(given: JsonObject, count: Int, control: OperationControl): List<BanditSample> {
        val context = readContext(space, given)
        activeControl = control
        return try { linearFor().propose(count, context) } finally { activeControl = null }
    }

    /**
     * Train linear learning on the configuration [input] under [given], the context it was proposed
     * for. The configuration must satisfy the constraints under that context.
     */
    fun observe(input: JsonObject, given: JsonObject, value: Double, weight: Double, control: OperationControl) {
        val linear = linearFor()
        val context = readContext(space, given)
        val result = checkedAssignment(
            space.coordinates, entries, JsonObject(input + given),
            BacktrackParams(maxDecisions = budget.decisions, cancellation = control.cancellation),
        )
        control.checkpoint()
        val sample = when (result) {
            is SolveResult.Sat -> BanditSample(result.assignment)
            is SolveResult.Unsat -> throw ApiException(
                HttpStatusCode.BadRequest, "infeasible_proposal", "the proposal violates the model's constraints",
            )
            is SolveResult.Unknown -> throw ApiException(
                HttpStatusCode.UnprocessableEntity, "unverified_proposal", "the proposal could not be checked within the solver budget",
            )
        }
        linear.observe(sample, context, value, weight)
    }

    /** Forest trials the optimizer still tracks: every pending one, and closed ones until a restart. */
    val trials: List<Trial> get() = forest?.trials.orEmpty()
    fun assignment(sample: BanditSample): JsonObject = values(space.coordinates, entries, sample.sample)

    fun complete(id: Long, value: Double, weight: Double, noiseVariance: Double?) {
        pending(id)
        forestFor().complete(id, value, weight, noiseVariance)
    }

    fun cancel(id: Long) {
        pending(id)
        forestFor().cancel(id)
    }

    private fun pending(id: Long) {
        val forest = forestFor()
        val trial = forest.trials.firstOrNull { it.id == id }
        if (trial?.status == TrialStatus.Pending) return
        // Identifiers are issued in order, so an untracked one below the next identifier was closed and forgotten.
        if (trial != null || id in 1 until forest.nextTrialId) {
            throw ApiException(HttpStatusCode.Conflict, "proposal_closed", "proposal is already closed")
        }
        throw ApiException(HttpStatusCode.NotFound, "unknown_proposal", "unknown proposal")
    }

    fun exportState(): OptimizerState =
        linear?.let { OptimizerState.Linear(it.exportState()) } ?: OptimizerState.Forest(requireNotNull(forest).exportState())

    /** Check that [state] fits this optimizer without changing it. */
    fun validateState(state: OptimizerState) = when (state) {
        is OptimizerState.Forest -> forestFor().validateState(state.state)
        is OptimizerState.Linear -> linearFor().validateState(state.state)
    }

    /** Replace history or posterior, forest pending trials and outcome statistic with [state]; a mismatch changes nothing. */
    fun restoreState(state: OptimizerState) = when (state) {
        is OptimizerState.Forest -> forestFor().restoreState(state.state)
        is OptimizerState.Linear -> linearFor().restoreState(state.state)
    }

    private fun forestFor(): BayesianOptimizer =
        requireNotNull(forest) { "stored forest state does not match linear learning" }

    private fun linearFor(): LinearTrialOptimizer =
        requireNotNull(linear) { "stored linear state does not match forest learning" }

    /** Names of the native columns each pending trial in [state] pinned, keyed by trial id. */
    fun pinnedColumns(state: OptimizerState): Map<Long, Set<String>> {
        val coordinates = space.coordinates
        val bools = coordinates.boolVarIdByName.entries.associate { (name, id) -> id to name }
        val ints = coordinates.intVarIdByName.entries.associate { (name, id) -> id to name }
        val reals = coordinates.realHandles.mapValues { it.value.name }
        fun name(names: Map<Int, String>, id: Int) = requireNotNull(names[id]) { "unknown native column $id" }
        val pending = (state as? OptimizerState.Forest)?.state?.pending.orEmpty()
        return pending.associate { trial ->
            val context = trial.context
            trial.id to (context.nativeBools.keys.map { name(bools, it) } + context.nativeInts.keys.map { name(ints, it) } +
                context.nativeReals.keys.map { name(reals, it) }).toSet()
        }
    }
}

private val log = LoggerFactory.getLogger(ServerState::class.java)

internal class ServerState(
    val config: ServerConfig = ServerConfig(),
    private val storage: ModelStorage = InMemoryModelStorage(),
) : AutoCloseable {
    private val checkpointMutex = Mutex()
    private val runner = OperationRunner(
        config.workers, config.queueCapacity, config.defaultTimeoutMillis, config.maxTimeoutMillis,
    )
    val models = ResourceStore<ModelResource>(runner, config.maxModels)

    // Revision of each model's last saved state; a model whose revision is unchanged is not saved again.
    private val savedRevisions = ConcurrentHashMap<UUID, Long>()
    private val checkpoints = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Limits apply when a model is created; stored models keep the settings they were accepted with.
        for (model in storage.load()) {
            val resource = ModelResource(model.definition, config.solverDefaults.resolve(model.definition.solver, null))
            model.state?.let {
                try {
                    resource.restoreState(it)
                } catch (e: IllegalArgumentException) {
                    resource.close()
                    throw IllegalArgumentException("stored state of model ${model.id} does not match its definition", e)
                }
            }
            models.restore(model.id, resource)
            savedRevisions[model.id] = resource.revision
        }
        checkpoints.launch {
            while (isActive) {
                delay(config.checkpointIntervalMillis)
                try {
                    checkpoint()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("checkpoint failed; retrying in ${config.checkpointIntervalMillis} ms", e)
                }
            }
        }
    }

    /** Save the state of every model that changed since its last checkpoint. */
    suspend fun checkpoint() = checkpointMutex.withLock {
        for (id in models.ids()) {
            val (revision, state) = try {
                models.inspect(id) { model ->
                    if (!model.persistent || model.revision == savedRevisions[id]) null
                    else model.revision to model.exportState()
                }
            } catch (e: IllegalStateException) {
                // Combo cannot export integers beyond Long; other models are still saved.
                log.warn("state of model $id cannot be exported", e)
                null
            } ?: continue
            storage.saveState(id, state)
            savedRevisions[id] = revision
        }
    }

    suspend fun create(definition: ModelDefinition): ResourceInfo {
        val budget = config.solverDefaults.resolve(definition.solver, config.solverLimits)
        return models.create(persist = { id -> storage.insert(StoredModel(id, definition)) }) {
            ModelResource(definition, budget)
        }
    }

    suspend fun delete(id: UUID) = models.delete(id) {
        storage.delete(id)
        savedRevisions.remove(id)
    }

    override fun close() {
        checkpoints.cancel()
        try {
            runBlocking { checkpoint() }
        } catch (e: Exception) {
            log.warn("final checkpoint failed", e)
        }
        models.close()
        runner.close()
        storage.close()
    }
}
