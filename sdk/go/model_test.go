package eignex

import (
	"encoding/json"
	"os"
	"reflect"
	"testing"
)

// shorthand treats {"key": {}} as its shorthand "key", which means the same.
func shorthand(value any) any {
	switch value := value.(type) {
	case map[string]any:
		if len(value) == 1 {
			for key, member := range value {
				if object, ok := member.(map[string]any); ok && len(object) == 0 {
					return key
				}
			}
		}
		out := make(map[string]any, len(value))
		for key, member := range value {
			out[key] = shorthand(member)
		}
		return out
	case []any:
		out := make([]any, len(value))
		for i, member := range value {
			out[i] = shorthand(member)
		}
		return out
	}
	return value
}

func TestDefinitionExamplesRoundTrip(t *testing.T) {
	text, err := os.ReadFile("../schema/definition-examples.json")
	if err != nil {
		t.Fatal(err)
	}
	var examples []map[string]json.RawMessage
	if err := json.Unmarshal(text, &examples); err != nil {
		t.Fatal(err)
	}
	if len(examples) < 30 {
		t.Fatalf("only %d examples", len(examples))
	}
	for _, example := range examples {
		for _, form := range []string{"definition", "canonical"} {
			var definition ModelDefinition
			if err := json.Unmarshal(example[form], &definition); err != nil {
				t.Errorf("%s %s: %v", form, example[form], err)
				continue
			}
			encoded, err := json.Marshal(definition)
			if err != nil {
				t.Errorf("%s %s: %v", form, example[form], err)
				continue
			}
			var got, want any
			if err := json.Unmarshal(encoded, &got); err != nil {
				t.Fatal(err)
			}
			if err := json.Unmarshal(example[form], &want); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(shorthand(got), shorthand(want)) {
				t.Errorf("%s round trip\n got %s\nwant %s", form, encoded, example[form])
			}
		}
	}
}
