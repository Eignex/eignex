package eignex

import (
	"encoding/json"
	"os"
	"reflect"
	"testing"
)

type ticketVector struct {
	Layout  TicketLayout `json:"layout"`
	Ticket  string       `json:"ticket"`
	Decoded struct {
		Proposal *int64         `json:"proposal"`
		Values   map[string]any `json:"values"`
		Given    map[string]any `json:"given"`
		Inputs   map[string]any `json:"inputs"`
	} `json:"decoded"`
}

func readVectors(t *testing.T) []ticketVector {
	t.Helper()
	text, err := os.ReadFile("../schema/ticket-vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var vectors []ticketVector
	if err := json.Unmarshal(text, &vectors); err != nil {
		t.Fatal(err)
	}
	return vectors
}

// normalized reads a value as JSON would, so int64 and float64 numbers compare equal.
func normalized(t *testing.T, value any) any {
	t.Helper()
	text, err := json.Marshal(value)
	if err != nil {
		t.Fatal(err)
	}
	var out any
	if err := json.Unmarshal(text, &out); err != nil {
		t.Fatal(err)
	}
	return out
}

func TestGoldenTicketsDecodeToTheirDecisions(t *testing.T) {
	for _, vector := range readVectors(t) {
		decoded, err := DecodeTicket(vector.Ticket, &vector.Layout)
		if err != nil {
			t.Fatalf("%s: %v", vector.Ticket, err)
		}
		if !reflect.DeepEqual(decoded.ID, vector.Decoded.Proposal) {
			t.Errorf("%s: proposal %v, want %v", vector.Ticket, decoded.ID, vector.Decoded.Proposal)
		}
		inputs := decoded.Inputs
		if inputs == nil {
			inputs = map[string]any{}
		}
		for name, pair := range map[string][2]any{
			"values": {decoded.Values, vector.Decoded.Values},
			"given":  {decoded.Given, vector.Decoded.Given},
			"inputs": {inputs, vector.Decoded.Inputs},
		} {
			if got, want := normalized(t, pair[0]), normalized(t, pair[1]); !reflect.DeepEqual(got, want) {
				t.Errorf("%s %s: %v, want %v", vector.Ticket, name, got, want)
			}
		}
	}
}

func TestDamagedOrForeignTicketsAreRejected(t *testing.T) {
	vector := readVectors(t)[0]
	for _, bad := range []string{vector.Ticket[:len(vector.Ticket)-1], vector.Ticket + "0", "0", "not-base62!"} {
		if _, err := DecodeTicket(bad, &vector.Layout); err == nil {
			t.Errorf("%q decoded", bad)
		}
	}
	foreign := vector.Layout
	foreign.Check ^= 1
	if _, err := DecodeTicket(vector.Ticket, &foreign); err == nil {
		t.Error("a foreign ticket decoded")
	}
}
