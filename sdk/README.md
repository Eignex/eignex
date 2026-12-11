# SDKs

`schema/model-definition.json` is the JSON Schema (draft 2020-12) of the body of
`POST /v1/models`. The server generates it from its own serializers, so it covers the embedded
Combo, Kumulant and Klause model vocabularies. The SDKs generate their model definition types
from it and depend on none of those libraries.

`problem`, and a native `factor` inside a constraint, are plain JSON objects in the schema:
Klause does not yet expose a schema for its native factor vocabulary.

Regenerate the schema after changing a definition type or bumping a library:

```sh
./gradlew updateModelSchema
```

`./gradlew check` fails while the committed schema is stale.
