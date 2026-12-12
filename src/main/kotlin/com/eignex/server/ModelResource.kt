package com.eignex.server

import com.eignex.util.time.epochNanos
import com.eignex.combo.decisions.DecisionCoordinates
import com.eignex.server.model.InsufficientStatisticalEvidence
import com.eignex.server.model.ModelDefinition
import com.eignex.server.model.ModelObjective
import com.eignex.server.model.ModelObservation
import com.eignex.server.model.ModelQuery
import com.eignex.server.model.ModelState
import com.eignex.server.model.ModelStatistics
import com.eignex.server.model.StatisticResource
import com.eignex.server.model.SolverBudget
import com.eignex.server.model.StatisticalObservation
import com.eignex.klause.model.BoolSpec
import com.eignex.klause.model.FloatSpec
import com.eignex.klause.model.IntSpec
import com.eignex.klause.model.NominalSpec
import com.eignex.klause.model.PresenceSpec
import com.eignex.klause.model.VarSpec
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.*

internal class ModelResource(
    val definition: ModelDefinition,
    private val budget: SolverBudget = SolverBudget(),
) : ManagedResource {
    override val type = "model"
    private val space = definition.space?.also(::requireSupportedSpace)
    private val variables = space?.toSchemaDef()?.entries.orEmpty().filterValues { it is VarSpec }
    private val native = definition.problem?.let(DecisionCoordinates::of)
    private val names = native?.let { it.boolVarIdByName.keys + it.intVarIdByName.keys + it.realHandles.values.map { h -> h.name } } ?: variables.keys
    private val contexts = if (native == null) space?.context.orEmpty().keys else definition.inputs.keys
    private val proposalContexts = mutableMapOf<Long, Set<String>>()
    private val statistics = ModelStatistics(definition)
    private val stat = definition.stat?.let { StatisticResource.create(it, definition.seed) }
    private val problem = if (definition.learned) null else definition.problem?.let { ProblemResource(it, budget) }
        ?: space?.takeIf { definition.inputs.isEmpty() }?.let { ProblemResource(it.toSchemaDef(), budget) }
    private val optimizer = if (!definition.learned) null else run {
        val rewards = stat?.let { tracker ->
            requireNotNull(tracker.series()) { "an outcome statistic must accept scalar observations" }
        }
        definition.problem?.let {
            OptimizerResource(it, definition.seed, !definition.objective!!.ascending, rewards, definition.learning, budget)
        } ?: OptimizerResource(requireNotNull(space), definition.seed, !definition.objective!!.ascending, rewards, definition.learning, budget)
    }
    /** Count of calls that may have changed learned state, so unchanged models are not checkpointed again. */
    var revision: Long = 0
        private set

    // A learned model's outcome statistic is its optimizer's reward statistic, saved with the optimizer.
    private val persistedStat = stat?.takeUnless { definition.learned }

    /** Whether the model has statistics, bandits or an optimizer whose state outlives a restart. */
    val persistent: Boolean get() = persistedStat != null || optimizer != null || definition.statistics.isNotEmpty()

    fun exportState(): ModelState =
        ModelState(persistedStat?.exportState(), statistics.exportState(), optimizer?.exportState())

    /** Replace statistics, bandit and optimizer state with [state]; a mismatch changes nothing. */
    fun restoreState(state: ModelState) {
        require((state.stat == null) == (persistedStat == null)) { "stored statistic does not match the definition" }
        require((state.optimizer == null) == (optimizer == null)) { "stored optimizer does not match the definition" }
        state.stat?.let { requireNotNull(persistedStat).validateState(it) }
        state.optimizer?.let { requireNotNull(optimizer).validateState(it) }
        // Native proposals split values from given by the columns the caller pinned, which their contexts record.
        val pinned = state.optimizer?.takeIf { native != null }?.let { requireNotNull(optimizer).pinnedColumns(it) }.orEmpty()
        statistics.restoreState(state.statistics)
        state.stat?.let { requireNotNull(persistedStat).restoreState(it) }
        state.optimizer?.let { requireNotNull(optimizer).restoreState(it) }
        proposalContexts.clear()
        for ((id, columns) in pinned) proposalContexts[id] = columns + definition.inputs.keys
    }

    val capabilities: List<String> = buildList {
        if (space != null || native != null) { add("evaluate"); add("recommend") }
        if (optimizer != null || stat?.canChoose == true) add("propose")
        if (optimizer != null || stat != null || definition.statistics.isNotEmpty()) add("observe")
        if (optimizer != null && !optimizer.learnsLinearly) add("cancel")
        if (space == null && native == null && (stat != null || definition.statistics.isNotEmpty())) add("reset")
    }

    fun describe(model: java.util.UUID, timestampNanos: Long = epochNanos()): JsonObject = buildJsonObject {
        put("definition", wireJson.encodeToJsonElement(definition))
        put("capabilities", JsonArray(capabilities.map(::JsonPrimitive)))
        ticketColumns?.let { put("ticket", wireJson.encodeToJsonElement(ticketLayout(model, it))) }
        put("state", snapshot(timestampNanos))
    }

    fun snapshot(timestampNanos: Long = epochNanos()): JsonElement {
        if (optimizer != null || definition.statistics.isNotEmpty()) {
            return buildJsonObject {
                optimizer?.let { backend ->
                    put("observations", backend.observationCount)
                    if (!backend.learnsLinearly) put("proposals", JsonArray(backend.trials.map { proposal(it, backend) }))
                }
                stat?.let { put("stat", it.snapshot(0L)) }
                if (definition.statistics.isNotEmpty()) put("statistics", statistics.snapshot(timestampNanos))
            }
        }
        return stat?.snapshot(timestampNanos) ?: buildJsonObject { }
    }

    fun recommend(query: ModelQuery, control: OperationControl): JsonElement {
        require(query.values.isEmpty() && query.count == 1) { "recommend accepts given and timeoutMillis" }
        if ((space != null || native != null) && optimizer == null) {
            validateGiven(query.given)
            return staticSelection(query.given) { resource, objective, given ->
                resource.recommend(objective, given, definition.seed.toLong(), control)
            }
        }
        optimizer?.let {
            return selection(it.recommend(learnedGiven(query.given), definition.objective!!.name, control), requestContexts(query.given))
        }
        unsupported("recommend")
    }

    fun evaluate(query: ModelQuery, control: OperationControl): JsonElement {
        require(query.count == 1) { "evaluate accepts values, given, and timeoutMillis" }
        validateGiven(query.given)
        require(query.values.keys == names - requestContexts(query.given)) { "values must assign every decision variable" }
        optimizer?.let { return selection(it.evaluate(query.values, learnedGiven(query.given), definition.objective!!.name, control), requestContexts(query.given)) }
        if (space != null || native != null) return staticSelection(query.given) { resource, objective, given ->
            resource.evaluate(query.values + given, objective, control)
        }
        unsupported("evaluate")
    }

    fun propose(request: JsonObject, control: OperationControl): JsonElement {
        revision++
        optimizer?.let {
            val query = wireJson.decodeFromJsonElement<ModelQuery>(request)
            require(query.values.isEmpty()) { "propose accepts given, count, and timeoutMillis" }
            val given = learnedGiven(query.given)
            val proposals = if (it.learnsLinearly) {
                it.sample(given, query.count, control).map { sample -> echoable(it.assignment(sample), requestContexts(query.given)) }
            } else it.propose(given, query.count, control).map { trial ->
                proposalContexts[trial.id] = requestContexts(query.given)
                proposal(trial, it)
            }
            return buildJsonObject {
                put("status", if (proposals.size == query.count) "ready" else if (proposals.isEmpty()) "unavailable" else "partial")
                put("proposals", JsonArray(proposals))
            }
        }
        if (stat?.canChoose == true) return buildJsonObject {
            put("status", "ready")
            put("proposals", buildJsonArray { add(buildJsonObject { put("values", stat.choose(request)) }) })
        }
        unsupported("propose")
    }

    fun observe(request: JsonObject, control: OperationControl): JsonElement {
        revision++
        if ("statistic" in request) {
            val observation = wireJson.decodeFromJsonElement<StatisticalObservation>(request)
            statistics.observe(observation.statistic, observation.observation)
            return snapshot()
        }
        optimizer?.let {
            val observation = wireJson.decodeFromJsonElement<ModelObservation>(request)
            val target = definition.objective!!.name
            require(observation.values.keys == setOf(target)) { "values must contain the observed outcome '$target'" }
            val value = observation.values.getValue(target).jsonPrimitive
            val number = requireNotNull(value.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }) {
                "'$target' must be a finite number"
            }
            if (it.learnsLinearly) {
                require(observation.noiseVariance == null) { "linear learning does not accept noiseVariance" }
                val proposal = requireNotNull(observation.proposal as? JsonObject) {
                    "linear learning keeps no proposals: send the proposal object, not an identifier"
                }
                val (values, given) = echoed(proposal)
                it.observe(values, given, number, observation.weight, control)
                return snapshot()
            }
            val id = requireNotNull((observation.proposal as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull) {
                "proposal must be a proposal identifier"
            }
            it.complete(id, number, observation.weight, observation.noiseVariance)
            forgetClosed(id, it)
            return snapshot()
        }
        stat?.let { return it.update(request) }
        unsupported("observe")
    }

    fun cancel(proposal: Long): JsonElement {
        optimizer?.takeUnless { it.learnsLinearly }?.let {
            revision++
            it.cancel(proposal)
            forgetClosed(proposal, it)
            return snapshot()
        }
        unsupported("cancel")
    }

    private fun forgetClosed(proposal: Long, backend: OptimizerResource) {
        if (backend.trials.none { it.id == proposal }) proposalContexts.remove(proposal)
    }

    fun reset(): JsonElement {
        revision++
        require(space == null && native == null && (stat != null || definition.statistics.isNotEmpty())) { "reset requires standalone statistics or a bandit" }
        statistics.reset()
        stat?.reset()
        return snapshot()
    }

    private fun staticSelection(
        given: JsonObject,
        operation: (ProblemResource, ModelObjective?, JsonObject) -> JsonObject,
    ): JsonObject {
        problem?.let {
            val bound = if (native != null) statisticalContext() else JsonObject(emptyMap())
            val result = operation(it, definition.objective, JsonObject(given + bound))
            return selection(result, requestContexts(given))
        }
        val resolved = try {
            statistics.resolve()
        } catch (error: InsufficientStatisticalEvidence) {
            throw ApiException(HttpStatusCode.Conflict, "insufficient_evidence", error.message.orEmpty())
        }
        val result = ProblemResource(resolved.schema, budget).use { operation(it, resolved.objective, given) }
        return JsonObject(selection(result) + ("inputs" to resolved.inputs))
    }

    private fun validateGiven(given: JsonObject) {
        if (native != null) {
            require(given.keys.all { it in names && it !in definition.inputs }) {
                "given must name native columns and cannot override statistical inputs"
            }
            return
        }
        val supplied = if (definition.learned) contexts - definition.inputs.keys else contexts
        require(given.keys == supplied) { "given must assign every caller context; statistical inputs cannot be overridden" }
    }

    private fun learnedGiven(given: JsonObject): JsonObject {
        validateGiven(given)
        return JsonObject(given + statisticalContext())
    }

    private fun statisticalContext(): JsonObject = try {
            statistics.context()
        } catch (error: InsufficientStatisticalEvidence) {
            throw ApiException(HttpStatusCode.Conflict, "insufficient_evidence", error.message.orEmpty())
        }

    private fun requestContexts(given: JsonObject): Set<String> =
        if (native == null) contexts else given.keys + definition.inputs.keys

    private fun boundInputs(assignment: JsonObject): Map<String, JsonElement> =
        if ((!definition.learned && native == null) || definition.inputs.isEmpty()) emptyMap() else mapOf(
            "inputs" to JsonObject(definition.inputs.map { (name, input) ->
                "$name.${input.value}" to assignment.getValue(name)
            }.toMap()),
        )

    private fun selection(result: JsonObject, givenNames: Set<String> = contexts): JsonObject {
        val assignment = result["values"] as? JsonObject ?: return result
        return JsonObject(result + mapOf(
            "values" to JsonObject(assignment.filterKeys { it in names && it !in givenNames }),
            "given" to JsonObject(assignment.filterKeys { it in givenNames && it !in definition.inputs }),
        ) + boundInputs(assignment) + ((result["objective"] as? JsonObject)?.let {
            mapOf("objective" to JsonObject(it + ("name" to JsonPrimitive(definition.objective!!.name))))
        } ?: emptyMap()))
    }

    private fun proposal(trial: com.eignex.combo.bo.Trial, backend: OptimizerResource): JsonObject = buildJsonObject {
        put("id", trial.id)
        val status = trial.status.name.lowercase()
        put("status", if (status == "completed") "observed" else status)
        val allValues = backend.assignment(trial.sample)
        val givenNames = proposalContexts[trial.id] ?: contexts
        put("values", JsonObject(allValues.filterKeys { it in names && it !in givenNames }))
        put("given", JsonObject(allValues.filterKeys { it in givenNames && it !in definition.inputs }))
        for ((name, value) in boundInputs(allValues)) put(name, value)
        trial.reward?.let { put("observed", buildJsonObject { put(definition.objective!!.name, it) }) }
    }

    /** A linear proposal: its configuration and context, which feedback echoes since nothing is retained. */
    private fun echoable(allValues: JsonObject, givenNames: Set<String>): JsonObject = buildJsonObject {
        put("values", JsonObject(allValues.filterKeys { it in names && it !in givenNames }))
        put("given", JsonObject(allValues.filterKeys { it in givenNames && it !in definition.inputs }))
        for ((name, value) in boundInputs(allValues)) put(name, value)
    }

    /** Decision values and full context of an [echoable] proposal, statistical inputs as they were bound. */
    private fun echoed(proposal: JsonObject): Pair<JsonObject, JsonObject> {
        val values = requireNotNull(proposal["values"] as? JsonObject) { "proposal must carry its values" }
        val given = proposal["given"]?.let { requireNotNull(it as? JsonObject) { "proposal given must be an object" } } ?: JsonObject(emptyMap())
        val inputs = proposal["inputs"]?.let { requireNotNull(it as? JsonObject) { "proposal inputs must be an object" } } ?: JsonObject(emptyMap())
        validateGiven(given)
        require(values.keys == names - requestContexts(given)) { "proposal values must assign every decision variable" }
        val keys = definition.inputs.mapValues { (name, input) -> "$name.${input.value}" }
        require(inputs.keys == keys.values.toSet()) { "proposal inputs must bind every statistical input" }
        return values to JsonObject(given + keys.mapValues { inputs.getValue(it.value) })
    }

    // Statistical inputs appear in decisions only where boundInputs reports them.
    private val reportsInputs = (definition.learned || native != null) && definition.inputs.isNotEmpty()

    private fun inputColumn(name: String): String? =
        definition.inputs[name]?.let { input -> if (reportsInputs) "$name.${input.value}" else "" }

    /** Columns of this model's tickets, or null when it makes no decisions. */
    private val ticketColumns: List<TicketColumn>? = when {
        native != null -> buildList {
            fun add(name: String, type: ColumnType) = when (val input = inputColumn(name)) {
                null -> add(TicketColumn(name, type, ColumnRole.Chosen))
                "" -> Unit
                else -> add(TicketColumn(input, type, ColumnRole.Input))
            }
            native.boolVarIdByName.keys.forEach { add(it, ColumnType.Bool) }
            native.intVarIdByName.keys.forEach { add(it, ColumnType.Integer) }
            native.realHandles.values.forEach { add(it.name, ColumnType.Real) }
        }
        space != null -> variables.mapNotNull { (name, spec) ->
            val column = when (spec) {
                BoolSpec, is PresenceSpec -> TicketColumn(name, ColumnType.Bool, ColumnRole.Value)
                is IntSpec -> TicketColumn(name, ColumnType.Int, ColumnRole.Value, spec.min.toLong(), spec.max.toLong())
                is NominalSpec -> TicketColumn(name, ColumnType.Nominal, ColumnRole.Value, labels = spec.labels)
                is FloatSpec -> TicketColumn(name, ColumnType.Float, ColumnRole.Value)
                else -> return@mapNotNull null
            }
            when (val input = inputColumn(name)) {
                null -> column.copy(role = if (name in contexts) ColumnRole.Given else ColumnRole.Value)
                "" -> null
                else -> column.copy(name = input, role = ColumnRole.Input)
            }
        }
        else -> null
    }

    private fun layout(model: java.util.UUID): TicketLayout =
        ticketLayout(model, ticketColumns ?: unsupported("tickets"))

    private fun JsonObject.ticket(proposal: Long?) = Ticket(
        proposal,
        this["values"]?.jsonObject ?: JsonObject(emptyMap()),
        this["given"]?.jsonObject ?: JsonObject(emptyMap()),
        this["inputs"]?.jsonObject ?: JsonObject(emptyMap()),
    )

    /** One proposal packed into a ticket; see [propose]. */
    fun proposeTicket(model: java.util.UUID, request: JsonObject, control: OperationControl): String {
        val layout = layout(model)
        require((request["count"]?.jsonPrimitive?.intOrNull ?: 1) == 1) { "a ticket holds one proposal" }
        val proposal = (propose(request, control) as JsonObject).getValue("proposals").jsonArray.firstOrNull()?.jsonObject
            ?: throw ApiException(HttpStatusCode.Conflict, "no_decision", "no proposal is available")
        return layout.encode(proposal.ticket(proposal["id"]?.jsonPrimitive?.long))
    }

    /** The recommended decision packed into a ticket; see [recommend]. */
    fun recommendTicket(model: java.util.UUID, query: ModelQuery, control: OperationControl): String {
        val layout = layout(model)
        val result = recommend(query, control) as JsonObject
        if (result["values"] !is JsonObject) throw ApiException(
            HttpStatusCode.Conflict, "no_decision", "the recommendation is ${result["status"]?.jsonPrimitive?.content}",
        )
        return layout.encode(result.ticket(null))
    }

    /** Report the outcome of the decision in [ticket]; [request] carries `values`, `weight` and `noiseVariance`. */
    fun observeTicket(model: java.util.UUID, ticket: String, request: JsonObject, control: OperationControl): JsonElement {
        val decoded = layout(model).decode(ticket)
        require("proposal" !in request && "statistic" !in request) { "the ticket names the proposal" }
        val proposal = decoded.proposal?.let(::JsonPrimitive) ?: buildJsonObject {
            put("values", decoded.values)
            put("given", decoded.given)
            if (decoded.inputs.isNotEmpty()) put("inputs", decoded.inputs)
        }
        return observe(JsonObject(request + ("proposal" to proposal)), control)
    }

    private fun unsupported(operation: String): Nothing =
        throw ApiException(HttpStatusCode.BadRequest, "unsupported_operation", "this model does not support $operation")

    override fun close() {
        problem?.close()
        optimizer?.close()
        stat?.close()
        statistics.close()
    }
}
