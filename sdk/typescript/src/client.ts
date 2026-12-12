import type { JsonObject, ModelDefinition } from "./generated/model.js";
import {
    EignexError,
    type Decision,
    type ModelDescription,
    type ObservationOptions,
    type Proposal,
    type Proposals,
    type Query,
} from "./api.js";

/**
 * Client for an Eignex server at `baseUrl`, such as `http://localhost:8080`. Definitions are the
 * plain JSON the generated `ModelDefinition` type describes. Observations and bandit proposal
 * requests depend on the kind of model, so they are JSON objects shaped as the API reference
 * describes. Every failed request throws `EignexError`.
 */
export class EignexClient {
    private readonly base: string;
    private readonly fetch: typeof fetch;

    constructor(baseUrl: string, options: { fetch?: typeof fetch } = {}) {
        this.base = baseUrl.replace(/\/+$/, "");
        this.fetch = options.fetch ?? globalThis.fetch.bind(globalThis);
    }

    /** Create a model and return its identifier. */
    async createModel(definition: ModelDefinition): Promise<string> {
        return (await this.json<{ id: string }>("POST", "/v1/models", definition)).id;
    }

    /** Identifiers of every model on the server. */
    async listModels(): Promise<string[]> {
        return (await this.json<{ id: string }[]>("GET", "/v1/models")).map((it) => it.id);
    }

    /** A model's definition, capabilities, state and ticket layout, with statistics read at `timestampNanos`. */
    getModel(id: string, timestampNanos?: bigint | number): Promise<ModelDescription> {
        const query = timestampNanos === undefined ? "" : `?timestampNanos=${timestampNanos}`;
        return this.json("GET", `/v1/models/${id}${query}`);
    }

    /** The best known decision for the query's context. */
    recommend(id: string, query: Query = {}): Promise<Decision> {
        return this.json("POST", `/v1/models/${id}/recommend`, query);
    }

    /** The best known decision, packed into a ticket that `decodeTicket` reads. */
    recommendTicket(id: string, query: Query = {}): Promise<string> {
        return this.text("POST", `/v1/models/${id}/recommend/ticket`, query);
    }

    /** Check the query's supplied values and evaluate their objective. */
    evaluate(id: string, query: Query): Promise<Decision> {
        return this.json("POST", `/v1/models/${id}/evaluate`, query);
    }

    /** Decisions to try next; a bandit takes a request shaped for it, such as its context `{"x":[...]}`. */
    propose(id: string, query: Query | JsonObject = {}): Promise<Proposals> {
        return this.json("POST", `/v1/models/${id}/propose`, query);
    }

    /** One decision to try next, packed into a ticket that `decodeTicket` reads and `observeTicket` reports on. */
    proposeTicket(id: string, query: Query = {}): Promise<string> {
        return this.text("POST", `/v1/models/${id}/propose/ticket`, query);
    }

    /** Add an observation shaped for the model, such as `{"value":42}`, and return the model's response. */
    observe(id: string, observation: JsonObject): Promise<JsonObject> {
        return this.json("POST", `/v1/models/${id}/observe`, observation);
    }

    /**
     * Report the measured `values` of a proposal, keyed by outcome name: by its identifier when the
     * model keeps it, otherwise by echoing the proposal's values, given and inputs.
     */
    observeProposal(id: string, proposal: Proposal, values: JsonObject, options: ObservationOptions = {}): Promise<JsonObject> {
        const reference = proposal.id ?? {
            values: proposal.values,
            ...(proposal.given && { given: proposal.given }),
            ...(proposal.inputs && { inputs: proposal.inputs }),
        };
        return this.observe(id, { proposal: reference, values, ...options });
    }

    /** Report the measured `values` of the decision in `ticket`, keyed by outcome name. */
    observeTicket(id: string, ticket: string, values: JsonObject, options: ObservationOptions = {}): Promise<JsonObject> {
        return this.json("POST", `/v1/models/${id}/observe/${encodeURIComponent(ticket)}`, { values, ...options });
    }

    /** Restore a standalone statistic or bandit to its baseline. */
    reset(id: string): Promise<JsonObject> {
        return this.json("POST", `/v1/models/${id}/reset`);
    }

    /** Release a pending proposal of the default learner without adding evidence. */
    cancel(id: string, proposal: number): Promise<JsonObject> {
        return this.json("DELETE", `/v1/models/${id}/proposals/${proposal}`);
    }

    /** Release a model. */
    async deleteModel(id: string): Promise<void> {
        await this.text("DELETE", `/v1/models/${id}`);
    }

    private async json<T>(method: string, path: string, body?: unknown): Promise<T> {
        return JSON.parse(await this.text(method, path, body)) as T;
    }

    private async text(method: string, path: string, body?: unknown): Promise<string> {
        const response = await this.fetch(this.base + path, {
            method,
            ...(body !== undefined && {
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(body),
            }),
        });
        const text = await response.text();
        if (!response.ok) {
            let error: { code?: string; message?: string } = {};
            try {
                error = JSON.parse(text);
            } catch {
                // Not a JSON error body; report the text.
            }
            throw new EignexError(response.status, error.code ?? "http_error", error.message ?? text);
        }
        return text;
    }
}
