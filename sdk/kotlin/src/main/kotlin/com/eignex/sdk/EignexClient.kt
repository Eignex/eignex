package com.eignex.sdk

import com.eignex.sdk.model.ModelCatalog
import com.eignex.sdk.model.ModelDefinition
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.parameter
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Client for an Eignex server at [baseUrl], such as `http://localhost:8080`.
 *
 * Definitions use the generated [ModelDefinition] types. Observations and bandit proposal
 * requests depend on the kind of model, so they are JSON objects shaped as the API reference
 * describes. Every failed request throws [EignexException].
 */
public class EignexClient(
    baseUrl: String,
    private val http: HttpClient = HttpClient(CIO),
) : AutoCloseable {
    private val base = baseUrl.trimEnd('/')
    private val definitions: Json = ModelCatalog.json

    // Responses may gain fields; requests never carry unknown ones.
    private val responses: Json = Json(ModelCatalog.json) { ignoreUnknownKeys = true }

    /** Create a model and return its identifier. */
    public suspend fun createModel(definition: ModelDefinition): ModelId {
        val body = definitions.encodeToJsonElement(ModelDefinition.serializer(), definition)
        return send(HttpMethod.Post, "/v1/models", body, ModelReference.serializer()).id
    }

    /** Identifiers of every model on the server. */
    public suspend fun listModels(): List<ModelId> =
        send(HttpMethod.Get, "/v1/models", null, ListSerializer(ModelReference.serializer())).map { it.id }

    /** A model's definition, capabilities and state, with statistics read at [timestampNanos]. */
    public suspend fun getModel(id: ModelId, timestampNanos: Long? = null): ModelDescription =
        send(HttpMethod.Get, "/v1/models/$id", null, ModelDescription.serializer()) {
            timestampNanos?.let { parameter("timestampNanos", it) }
        }

    /** The best known decision for [query]'s context. */
    public suspend fun recommend(id: ModelId, query: Query = Query()): Decision =
        send(HttpMethod.Post, "/v1/models/$id/recommend", query.toJson(), Decision.serializer())

    /** The best known decision for [query]'s context, packed into a ticket that [Tickets.decode] reads. */
    public suspend fun recommendTicket(id: ModelId, query: Query = Query()): String =
        exchange(HttpMethod.Post, "/v1/models/$id/recommend/ticket", query.toJson())

    /** Check [query]'s supplied values and evaluate their objective. */
    public suspend fun evaluate(id: ModelId, query: Query): Decision =
        send(HttpMethod.Post, "/v1/models/$id/evaluate", query.toJson(), Decision.serializer())

    /** Decisions to try next, for a decision model with a measured outcome. */
    public suspend fun propose(id: ModelId, query: Query = Query()): Proposals =
        propose(id, query.toJson())

    /** One decision to try next, packed into a ticket that [Tickets.decode] reads and [observe] reports on. */
    public suspend fun proposeTicket(id: ModelId, query: Query = Query()): String =
        exchange(HttpMethod.Post, "/v1/models/$id/propose/ticket", query.toJson())

    /** Report the measured [values] of the decision in [ticket], keyed by outcome name. */
    public suspend fun observe(
        id: ModelId,
        ticket: String,
        values: JsonObject,
        weight: Double? = null,
        noiseVariance: Double? = null,
    ): JsonObject {
        val body = buildJsonObject {
            put("values", values)
            weight?.let { put("weight", it) }
            noiseVariance?.let { put("noiseVariance", it) }
        }
        return responses.decodeFromString(JsonObject.serializer(), exchange(HttpMethod.Post, "/v1/models/$id/observe/$ticket", body))
    }

    /** Decisions to try next, from a request shaped for the model, such as a bandit's context `{"x":[...]}`. */
    public suspend fun propose(id: ModelId, request: JsonObject): Proposals =
        send(HttpMethod.Post, "/v1/models/$id/propose", request, Proposals.serializer())

    /** Report a proposal's measured [values], keyed by outcome name. */
    public suspend fun observe(
        id: ModelId,
        proposal: ProposalId,
        values: JsonObject,
        weight: Double? = null,
        noiseVariance: Double? = null,
    ): JsonObject = observe(
        id,
        buildJsonObject {
            put("proposal", proposal.value)
            put("values", values)
            weight?.let { put("weight", it) }
            noiseVariance?.let { put("noiseVariance", it) }
        },
    )

    /**
     * Report the measured [values] of a [proposal], keyed by outcome name: by its identifier when the
     * model keeps it, otherwise by echoing the proposal's values, given and inputs.
     */
    public suspend fun observe(
        id: ModelId,
        proposal: Proposal,
        values: JsonObject,
        weight: Double? = null,
        noiseVariance: Double? = null,
    ): JsonObject = observe(
        id,
        buildJsonObject {
            val reference = proposal.id
            if (reference != null) put("proposal", reference.value) else put("proposal", buildJsonObject {
                put("values", proposal.values)
                proposal.given?.let { put("given", it) }
                proposal.inputs?.let { put("inputs", it) }
            })
            put("values", values)
            weight?.let { put("weight", it) }
            noiseVariance?.let { put("noiseVariance", it) }
        },
    )

    /** Add an observation shaped for the model, such as `{"value":42.0}`, and return the model's response. */
    public suspend fun observe(id: ModelId, observation: JsonObject): JsonObject =
        send(HttpMethod.Post, "/v1/models/$id/observe", observation, JsonObject.serializer())

    /** Restore a standalone statistic or bandit to its baseline. */
    public suspend fun reset(id: ModelId): JsonObject =
        send(HttpMethod.Post, "/v1/models/$id/reset", null, JsonObject.serializer())

    /** Release a pending proposal without adding evidence. */
    public suspend fun cancel(id: ModelId, proposal: ProposalId): JsonObject =
        send(HttpMethod.Delete, "/v1/models/$id/proposals/${proposal.value}", null, JsonObject.serializer())

    /** Release a model. */
    public suspend fun deleteModel(id: ModelId) {
        send<Unit>(HttpMethod.Delete, "/v1/models/$id", null, null)
    }

    override fun close(): Unit = http.close()

    private fun Query.toJson(): JsonObject = responses.encodeToJsonElement(Query.serializer(), this) as JsonObject

    private suspend fun <T> send(
        method: HttpMethod,
        path: String,
        body: JsonElement?,
        result: KSerializer<T>?,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): T {
        val text = exchange(method, path, body, configure)
        @Suppress("UNCHECKED_CAST")
        return if (result == null) Unit as T else responses.decodeFromString(result, text)
    }

    private suspend fun exchange(
        method: HttpMethod,
        path: String,
        body: JsonElement?,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): String {
        val response: HttpResponse = http.request(base + path) {
            this.method = method
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
            configure()
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val error = runCatching { responses.decodeFromString(ApiError.serializer(), text) }.getOrNull()
            throw EignexException(response.status.value, error?.code ?: "http_error", error?.message ?: text)
        }
        return text
    }
}
