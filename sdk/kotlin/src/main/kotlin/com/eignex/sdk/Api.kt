package com.eignex.sdk

import com.eignex.sdk.model.ModelDefinition
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.jvm.JvmInline
import kotlin.uuid.Uuid

/** A model's server-assigned identifier. */
@JvmInline
@Serializable
public value class ModelId(public val value: Uuid) {
    override fun toString(): String = value.toString()
}

/** A proposal's identifier, issued in increasing order from 1 within its model. */
@JvmInline
@Serializable
public value class ProposalId(public val value: Long)

/** Context and values for recommending, evaluating or proposing decisions. */
@Serializable
public data class Query(
    /** Context values held fixed for this request. */
    val given: JsonObject? = null,
    /** A complete decision, when evaluating a supplied configuration. */
    val values: JsonObject? = null,
    /** Proposals to request, from 1 to 64. */
    val count: Int? = null,
    /** Deadline including admission waiting; absent uses the server's default. */
    val timeoutMillis: Long? = null,
)

/** A model's definition, the operations it supports, and its current state. */
@Serializable
public data class ModelDescription(
    val definition: ModelDefinition,
    val capabilities: List<String>,
    val state: JsonObject,
    /** How the model packs decisions into tickets; absent when it makes no decisions. */
    val ticket: TicketLayout? = null,
)

/** The result of recommending or evaluating a decision. */
@Serializable
public data class Decision(
    /** `optimal`, `feasible`, `best_found`, `estimated`, `infeasible`, `unbounded` or `unknown`. */
    val status: String,
    val values: JsonObject? = null,
    val given: JsonObject? = null,
    val objective: Objective? = null,
    /** Why a quadratic solve is `unknown`, when the server reports it. */
    val reason: String? = null,
)

/** An objective's value, or its estimate under a learned outcome. */
@Serializable
public data class Objective(
    val name: String,
    val value: JsonElement? = null,
    val estimate: Double? = null,
)

/** Decisions to try. */
@Serializable
public data class Proposals(
    /** `ready`, `partial` or `unavailable`. */
    val status: String,
    val proposals: List<Proposal>,
)

/**
 * One decision to try. Only the default learner keeps its proposals, so only its proposals have an
 * [id]; linear learning and bandit arms reserve nothing, and feedback echoes the proposal itself.
 */
@Serializable
public data class Proposal(
    val id: ProposalId? = null,
    /** `pending`, `observed` or `cancelled`. */
    val status: String? = null,
    val values: JsonObject,
    val given: JsonObject? = null,
    /** Statistical inputs as bound when proposed, keyed `name.value`. */
    val inputs: JsonObject? = null,
    val observed: JsonObject? = null,
)

/** A failed request: the HTTP [status] and the server's error [code]. */
public class EignexException(
    public val status: Int,
    public val code: String,
    message: String,
) : RuntimeException(message)

@Serializable
internal data class ModelReference(val id: ModelId)

@Serializable
internal data class ApiError(val code: String, val message: String)
