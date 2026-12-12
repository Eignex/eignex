import assert from "node:assert/strict";
import { test } from "node:test";
import { examples } from "./generated/examples.js";

// The compiler checks every example against ModelDefinition; this only confirms they were found.
test("definition examples type-check", () => {
    assert.ok(examples.length >= 30);
});
