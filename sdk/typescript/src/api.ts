import type { JsonObject, JsonValue, ModelDefinition } from "./generated/model.js";
import type { TicketLayout } from "./tickets.js";

/** Context and values for recommend, evaluate and propose requests. */
export interface Query {
    /** Context values held fixed for this request. */
    given?: JsonObject;
    /** A complete decision to evaluate. */
    values?: JsonObject;
    /** Proposals to return, from 1 to 64. */
    count?: number;
    /** Deadline including admission waiting; absent uses the server's default. */
    timeoutMillis?: number;
}

/** A model's definition, supported operations, state and ticket layout. */
export interface ModelDescription {
    definition: ModelDefinition;
    capabilities: string[];
    state: JsonObject;
    /** How the model packs decisions into tickets; absent when it makes no decisions. */
    ticket?: TicketLayout;
}

/** The result of recommending or evaluating a decision. */
export interface Decision {
    /** Such as `optimal`, `feasible`, `estimated`, `infeasible` or `unknown`. */
    status: string;
    values?: JsonObject;
    given?: JsonObject;
    inputs?: JsonObject;
    objective?: Objective;
    reason?: string;
}

/** A known objective's [value], or a learned one's [estimate]. */
export interface Objective {
    name: string;
    value?: JsonValue;
    estimate?: number | null;
}

/** Proposals and whether all that were requested could be made. */
export interface Proposals {
    /** `ready`, `partial` or `unavailable`. */
    status: string;
    proposals: Proposal[];
}

/**
 * One decision to try. Only the default learner keeps its proposals, so only its proposals have an
 * `id`; linear learning and bandit arms reserve nothing, and feedback echoes the proposal itself.
 */
export interface Proposal {
    id?: number;
    /** `pending`, `observed` or `cancelled`. */
    status?: string;
    values: JsonObject;
    given?: JsonObject;
    /** Statistical inputs as bound when proposed, keyed `name.value`. */
    inputs?: JsonObject;
    observed?: JsonObject;
}

/** Optional parts of an outcome report. */
export interface ObservationOptions {
    /** Positive finite observation weight. */
    weight?: number;
    /** Nonnegative finite measurement variance, in outcome units squared. */
    noiseVariance?: number;
}

/** A failed request: the HTTP `status` and the server's error `code`. */
export class EignexError extends Error {
    constructor(readonly status: number, readonly code: string, message: string) {
        super(message);
        this.name = "EignexError";
    }
}
