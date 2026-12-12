# SDKs

Clients for the Eignex server in Kotlin, TypeScript, Python and Go. Each SDK mirrors the model definition,
the body of `POST /v1/models`, as its own types and depends on none of Combo, Klause or Kumulant.

## How the definition types are made

`schema/model-definition.json` is the JSON Schema (draft 2020-12) of the model definition. The
server generates it from its own serializers, so it covers the embedded Combo, Kumulant and
Klause vocabularies. Each alternative of a vocabulary carries an `x-eignex-node` annotation:
its class, wire key, payload shape and operand names.

`schema/definition-examples.json` holds every definition the server accepts among the API
reference's examples and the route tests, as written and as the server encodes it. Each SDK's
types are checked against them.

`codegen` reads the schema and writes each SDK's definition types. A library can split one
wire key over several classes and pick one by payload, such as Kumulant's wrappers by the kind
of their inner statistic. The SDKs have one variant per key instead, with field types widened
to cover each class, and leave the choice and its validation to the server.

`problem`, and a native `factor` inside a constraint, are plain JSON objects: Klause does not
yet expose a schema for its native factor vocabulary.

`schema/ticket-vectors.json` holds golden tickets with their layouts and the decisions they
decode to, covering every column type and role. Each SDK decodes tickets with its own small
decoder, following the layout described in the API reference, and must reproduce every vector.

After changing a definition type, the ticket codec, or bumping a library:

```sh
./gradlew updateModelSchema generateSdk
```

`./gradlew check` fails while the committed schema, ticket vectors or generated sources are stale.

## Kotlin

`kotlin` is a JVM library on Ktor's client and skema's compact JSON.

```kotlin
val eignex = EignexClient("http://localhost:8080")
val id = eignex.createModel(
    ModelDefinition(
        space = DecisionSpaceDef(
            variables = mapOf("workers" to VarSpec.Int(1, 8)),
            context = mapOf("load" to VarSpec.Int(1, 8)),
            constraints = mapOf("capacity" to BoolExpr.Ge(IntExpr.Ref("workers"), IntExpr.Ref("load"))),
        ),
        objective = ModelObjective(minimize = "workers"),
    ),
)
val decision = eignex.recommend(id, Query(given = buildJsonObject { put("load", 3) }))

// Tickets: one string per decision, decoded with the model's layout.
val model = eignex.getModel(id)
val ticket = eignex.recommendTicket(id, Query(given = buildJsonObject { put("load", 3) }))
val packed = Tickets.decode(ticket, model)
```

Its own tests decode the golden ticket vectors. Its other tests run in the server build: every definition among the API reference's examples and
the route tests must reach the same server model through the SDK types, and the client runs
each kind of model against the server in-process.

## TypeScript

`typescript` is an ES module with no runtime dependencies; it needs a global `fetch` (Node 18
or later, or a browser). Its definition types describe the wire JSON itself, so a definition is
a plain object literal that the compiler checks:

```ts
const eignex = new EignexClient("http://localhost:8080");
const id = await eignex.createModel({
    space: {
        variables: { workers: { int: [1, 8] } },
        context: { load: { int: [1, 8] } },
        constraints: { capacity: { ge: [{ ref: "workers" }, { ref: "load" }] } },
    },
    outcome: "latency",
    objective: { minimize: "latency" },
});
const ticket = await eignex.proposeTicket(id, { given: { load: 3 } });
const decision = decodeTicket(ticket, await eignex.getModel(id));
await eignex.observeTicket(id, ticket, { latency: 82.4 });
```

Decoded integers beyond 2^53 are decimal strings, so they stay exact.

```sh
cd sdk/typescript
npm ci
npm test                                     # compiles, type-checks the examples, decodes the vectors
EIGNEX_URL=http://localhost:8080 npm test    # also runs the client against a live server
```

## Python

`python` is the `eignex` package for Python 3.11 or later, with no runtime dependencies. Its
definition types are `TypedDict`s and type aliases that describe the wire JSON, so a definition
is a plain dict that `json.dumps` sends unchanged and mypy or another type checker verifies:

```python
eignex = EignexClient("http://localhost:8080")
model = eignex.create_model({
    "space": {
        "variables": {"workers": {"int": [1, 8]}},
        "context": {"load": {"int": [1, 8]}},
        "constraints": {"capacity": {"ge": [{"ref": "workers"}, {"ref": "load"}]}},
    },
    "outcome": "latency",
    "objective": {"minimize": "latency"},
})
ticket = eignex.propose_ticket(model, {"given": {"load": 3}})
decision = decode_ticket(ticket, eignex.get_model(model))
eignex.observe_ticket(model, ticket, {"latency": 82.4})
```

```sh
cd sdk/python
pip install -e '.[dev]'
mypy                                                          # type-checks the SDK and the examples
python -m unittest discover -s tests -t .                     # decodes the vectors
EIGNEX_URL=http://localhost:8080 python -m unittest discover -s tests -t .   # also runs the client
```

## Go

`go` is the module `github.com/Eignex/eignex/sdk/go`, package `eignex`, with no dependencies
beyond the standard library. Records are structs and each union is an interface whose variants
are structs, such as `VarSpecInt` and `BoolExprGe`; each variant writes its own wire key, and a
generated decoder per union reads it back. Generated files start with a `Code generated` line
and sit beside the hand-written client and ticket decoder.

```go
client := eignex.NewClient("http://localhost:8080")
outcome := "latency"
id, err := client.CreateModel(ctx, eignex.ModelDefinition{
    Space: &eignex.DecisionSpaceDef{
        Variables:   map[string]eignex.VarSpec{"workers": eignex.VarSpecInt{Min: 1, Max: 8}},
        Context:     map[string]eignex.VarSpec{"load": eignex.VarSpecInt{Min: 1, Max: 8}},
        Constraints: map[string]eignex.BoolExpr{"capacity": eignex.BoolExprGe{
            Left: eignex.IntExprRef{Name: "workers"}, Right: eignex.IntExprRef{Name: "load"}}},
    },
    Outcome:   &outcome,
    Objective: &eignex.ModelObjective{Minimize: &outcome},
})
ticket, err := client.ProposeTicket(ctx, id, eignex.Query{Given: map[string]any{"load": 3}})
model, err := client.GetModel(ctx, id)
decision, err := eignex.DecodeTicket(ticket, model.Ticket)
_, err = client.ObserveTicket(ctx, id, ticket, map[string]any{"latency": 82.4}, nil)
```

```sh
cd sdk/go
go vet ./... && go test ./...                         # round-trips the examples, decodes the vectors
EIGNEX_URL=http://localhost:8080 go test ./...        # also runs the client
```
