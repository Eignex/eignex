# SDKs

Clients for the Eignex server. Each SDK mirrors the model definition, the body of
`POST /v1/models`, as its own types and depends on none of Combo, Klause or Kumulant.

## How the definition types are made

`schema/model-definition.json` is the JSON Schema (draft 2020-12) of the model definition. The
server generates it from its own serializers, so it covers the embedded Combo, Kumulant and
Klause vocabularies. Each alternative of a vocabulary carries an `x-eignex-node` annotation:
its class, wire key, payload shape and operand names.

`codegen` reads the schema and writes each SDK's definition types. A library can split one
wire key over several classes and pick one by payload, such as Kumulant's wrappers by the kind
of their inner statistic. The SDKs have one variant per key instead, with field types widened
to cover each class, and leave the choice and its validation to the server.

`problem`, and a native `factor` inside a constraint, are plain JSON objects: Klause does not
yet expose a schema for its native factor vocabulary.

After changing a definition type or bumping a library:

```sh
./gradlew updateModelSchema generateSdk
```

`./gradlew check` fails while the committed schema or generated sources are stale.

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
```

Its tests run in the server build: every definition among the API reference's examples and
the route tests must reach the same server model through the SDK types, and the client runs
each kind of model against the server in-process.
