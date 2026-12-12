import assert from "node:assert/strict";
import { test } from "node:test";
import { EignexClient, EignexError, decodeTicket } from "../src/index.js";

// Runs against a live server when EIGNEX_URL names one, such as http://localhost:8080.
const url = process.env.EIGNEX_URL;

test("a linear model proposes, takes echoed and ticket feedback, and decodes tickets", { skip: !url }, async () => {
    const client = new EignexClient(url!);
    const id = await client.createModel({
        space: {
            variables: { workers: { int: [1, 8] } },
            context: { load: { int: [1, 8] } },
            constraints: { capacity: { ge: [{ ref: "workers" }, { ref: "load" }] } },
        },
        outcome: "latency",
        objective: { minimize: "latency" },
        learning: { regression: { bayesianRegression: { featureSize: 2 } }, posterior: "multivariateGaussian" },
        seed: 42,
    });
    try {
        const given = { load: 3 };
        const { proposals } = await client.propose(id, { given, count: 2 });
        assert.equal(proposals.length, 2);
        for (const proposal of proposals) {
            assert.equal(proposal.id, undefined);
            await client.observeProposal(id, proposal, { latency: 40 });
        }
        const model = await client.getModel(id);
        const ticket = await client.proposeTicket(id, { given });
        const decision = decodeTicket(ticket, model);
        assert.deepEqual(decision.given, given);
        assert.ok((decision.values.workers as number) >= 3);
        await client.observeTicket(id, ticket, { latency: 35 }, { weight: 2 });
        assert.equal((await client.getModel(id)).state.observations, 3);
        assert.equal((await client.recommend(id, { given })).status, "estimated");
        await assert.rejects(client.observeTicket(id, ticket.slice(0, -1), { latency: 1 }), (error: EignexError) => {
            assert.equal(error.code, "invalid_ticket");
            return true;
        });
    } finally {
        await client.deleteModel(id);
    }
});

test("a known objective recommends and evaluates", { skip: !url }, async () => {
    const client = new EignexClient(url!);
    const id = await client.createModel({
        space: { variables: { workers: { int: [1, 8] }, cache: "bool" }, context: { load: { int: [1, 8] } },
            constraints: { capacity: { ge: [{ ref: "workers" }, { ref: "load" }] } } },
        objective: { minimize: "workers" },
    });
    const decision = await client.recommend(id, { given: { load: 5 } });
    assert.equal(decision.status, "optimal");
    assert.equal(decision.values?.workers, 5);
    const ticket = decodeTicket(await client.recommendTicket(id, { given: { load: 5 } }), await client.getModel(id));
    assert.deepEqual(ticket.values, decision.values);
    assert.equal((await client.evaluate(id, { values: { workers: 2, cache: true }, given: { load: 5 } })).status, "infeasible");
    await client.deleteModel(id);
    await assert.rejects(client.getModel(id), (error: EignexError) => error.status === 404);
});
