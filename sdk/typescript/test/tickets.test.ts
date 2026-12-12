import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { decodeTicket, type TicketLayout } from "../src/index.js";

interface Vector {
    layout: TicketLayout;
    ticket: string;
    decoded: { proposal?: number; values: object; given: object; inputs: object };
}

const vectors: Vector[] = JSON.parse(readFileSync(new URL("../../../schema/ticket-vectors.json", import.meta.url), "utf8"));

test("golden tickets decode to their decisions", () => {
    for (const vector of vectors) {
        const decoded = decodeTicket(vector.ticket, vector.layout);
        assert.equal(decoded.id, vector.decoded.proposal);
        assert.deepEqual(decoded.values, vector.decoded.values);
        assert.deepEqual(decoded.given, vector.decoded.given);
        assert.deepEqual(decoded.inputs ?? {}, vector.decoded.inputs);
    }
});

test("damaged or foreign tickets are rejected", () => {
    const [{ layout, ticket }] = vectors;
    for (const bad of [ticket.slice(0, -1), ticket + "0", "0", "not-base62!"]) {
        assert.throws(() => decodeTicket(bad, layout), Error, bad);
    }
    assert.throws(() => decodeTicket(ticket, { ...layout, check: layout.check ^ 1 }));
});
