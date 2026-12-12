package com.eignex.server

import com.eignex.util.time.epochNanos
import com.eignex.server.model.ModelDefinition
import com.eignex.server.model.ModelQuery
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.*
import kotlinx.serialization.json.*

internal fun Route.modelRoutes(state: ServerState) {
    route("/v1/models") {
        get { call.respond(state.models.list().map { mapOf("id" to it.id.toString()) }) }
        post {
            val definition = call.receive<ModelDefinition>()
            val info = state.create(definition)
            call.response.headers.append(HttpHeaders.Location, "/v1/models/${info.id}")
            call.respond(HttpStatusCode.Created, mapOf("id" to info.id.toString()))
        }
        get("/{id}") {
            val timestamp = call.request.queryParameters["timestampNanos"]?.let {
                requireNotNull(it.toLongOrNull()) { "timestampNanos must be an integer" }
            } ?: epochNanos()
            val id = call.resourceId()
            call.respond(state.models.access(id) { model, _ -> model.describe(id, timestamp) })
        }
        post("/{id}/recommend") {
            val query = call.receive<ModelQuery>()
            call.respond(state.models.access(call.resourceId(), query.timeoutMillis) { model, control -> model.recommend(query, control) })
        }
        post("/{id}/recommend/ticket") {
            val id = call.resourceId()
            val query = call.receive<ModelQuery>()
            call.respondText(state.models.access(id, query.timeoutMillis) { model, control -> model.recommendTicket(id, query, control) })
        }
        post("/{id}/propose/ticket") {
            val id = call.resourceId()
            val request = call.receive<JsonObject>()
            val timeout = request["timeoutMillis"]?.jsonPrimitive?.longOrNull
            call.respondText(state.models.access(id, timeout) { model, control -> model.proposeTicket(id, request, control) })
        }
        post("/{id}/observe/{ticket}") {
            val id = call.resourceId()
            val ticket = requireNotNull(call.parameters["ticket"])
            val request = call.receive<JsonObject>()
            call.respond(state.models.access(id) { model, control -> model.observeTicket(id, ticket, request, control) })
        }
        post("/{id}/evaluate") {
            val query = call.receive<ModelQuery>()
            call.respond(state.models.access(call.resourceId(), query.timeoutMillis) { model, control -> model.evaluate(query, control) })
        }
        post("/{id}/propose") {
            val request = call.receive<JsonObject>()
            val timeout = request["timeoutMillis"]?.jsonPrimitive?.longOrNull
            call.respond(state.models.access(call.resourceId(), timeout) { model, control -> model.propose(request, control) })
        }
        post("/{id}/observe") {
            val request = call.receive<JsonObject>()
            call.respond(state.models.access(call.resourceId()) { model, control -> model.observe(request, control) })
        }
        post("/{id}/reset") {
            call.respond(state.models.access(call.resourceId()) { model, _ -> model.reset() })
        }
        delete("/{id}/proposals/{proposal}") {
            val proposal = requireNotNull(call.parameters["proposal"]?.toLongOrNull()) { "invalid proposal identifier" }
            call.respond(state.models.access(call.resourceId()) { model, _ -> model.cancel(proposal) })
        }
        delete("/{id}") {
            state.delete(call.resourceId())
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
