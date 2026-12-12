package eignex

import (
	"bytes"
	"encoding/json"
	"fmt"
)

// The generated definition types decode through these helpers: unions by their wire key, and
// lists, maps and pointers of them element by element.

type decoder[T any] func(json.RawMessage) (T, error)

func isNull(raw json.RawMessage) bool {
	trimmed := bytes.TrimSpace(raw)
	return len(trimmed) == 0 || string(trimmed) == "null"
}

func decodeJSON[T any](raw json.RawMessage) (T, error) {
	var value T
	err := json.Unmarshal(raw, &value)
	return value, err
}

func listOf[T any](item decoder[T]) decoder[[]T] {
	return func(raw json.RawMessage) ([]T, error) {
		if isNull(raw) {
			return nil, nil
		}
		var items []json.RawMessage
		if err := json.Unmarshal(raw, &items); err != nil {
			return nil, err
		}
		out := make([]T, len(items))
		for i, element := range items {
			value, err := item(element)
			if err != nil {
				return nil, fmt.Errorf("[%d]: %w", i, err)
			}
			out[i] = value
		}
		return out, nil
	}
}

func mapOf[T any](value decoder[T]) decoder[map[string]T] {
	return func(raw json.RawMessage) (map[string]T, error) {
		if isNull(raw) {
			return nil, nil
		}
		var members map[string]json.RawMessage
		if err := json.Unmarshal(raw, &members); err != nil {
			return nil, err
		}
		out := make(map[string]T, len(members))
		for name, member := range members {
			decoded, err := value(member)
			if err != nil {
				return nil, fmt.Errorf("%q: %w", name, err)
			}
			out[name] = decoded
		}
		return out, nil
	}
}

func pointerOf[T any](value decoder[T]) decoder[*T] {
	return func(raw json.RawMessage) (*T, error) {
		if isNull(raw) {
			return nil, nil
		}
		decoded, err := value(raw)
		if err != nil {
			return nil, err
		}
		return &decoded, nil
	}
}

// members splits a JSON object into its members; an absent payload has none.
func members(raw json.RawMessage) (map[string]json.RawMessage, error) {
	if isNull(raw) {
		return map[string]json.RawMessage{}, nil
	}
	var out map[string]json.RawMessage
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// keyed splits a union value into its wire key and payload. A bare string is a key without a
// payload, and any other value than an object is a literal with an empty key.
func keyed(raw json.RawMessage) (string, json.RawMessage, error) {
	trimmed := bytes.TrimSpace(raw)
	switch {
	case len(trimmed) > 0 && trimmed[0] == '"':
		var key string
		err := json.Unmarshal(trimmed, &key)
		return key, nil, err
	case len(trimmed) > 0 && trimmed[0] == '{':
		var object map[string]json.RawMessage
		if err := json.Unmarshal(trimmed, &object); err != nil {
			return "", nil, err
		}
		if len(object) != 1 {
			return "", nil, fmt.Errorf("a union value has exactly one key, not %d", len(object))
		}
		for key, payload := range object {
			return key, payload, nil
		}
	}
	return "", trimmed, nil
}

// operands splits an operand array of n values.
func operands(raw json.RawMessage, n int) ([]json.RawMessage, error) {
	var out []json.RawMessage
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	if len(out) != n {
		return nil, fmt.Errorf("expected %d operands, not %d", n, len(out))
	}
	return out, nil
}

// marshalKeyed writes {key: payload}, or the bare key for a shorthand with an empty payload.
func marshalKeyed(key string, payload any, shorthand bool) ([]byte, error) {
	body, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	name, err := json.Marshal(key)
	if err != nil {
		return nil, err
	}
	if shorthand && string(body) == "{}" {
		return name, nil
	}
	return []byte("{" + string(name) + ":" + string(body) + "}"), nil
}

func unknownKey(union string, key string) error {
	if key == "" {
		return fmt.Errorf("%s has no literal form", union)
	}
	return fmt.Errorf("unknown %s %q", union, key)
}

func memberError(name string, err error) error {
	return fmt.Errorf("%q: %w", name, err)
}

func missingMember(name string) error {
	return fmt.Errorf("missing %q", name)
}

// wireKey is the key of a union value, for error messages.
func wireKey(raw json.RawMessage) string {
	key, _, _ := keyed(raw)
	return key
}
