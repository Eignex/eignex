package eignex

import "fmt"

// Query holds context and values for recommend, evaluate and propose requests.
type Query struct {
	// Given holds context values held fixed for this request.
	Given map[string]any `json:"given,omitempty"`
	// Values is a complete decision to evaluate.
	Values map[string]any `json:"values,omitempty"`
	// Count is the number of proposals to return, from 1 to 64; zero means one.
	Count int `json:"count,omitempty"`
	// TimeoutMillis bounds the request including admission waiting; zero uses the server's default.
	TimeoutMillis int64 `json:"timeoutMillis,omitempty"`
}

// ModelDescription is a model's definition, supported operations, state and ticket layout.
type ModelDescription struct {
	Definition   ModelDefinition `json:"definition"`
	Capabilities []string        `json:"capabilities"`
	State        map[string]any  `json:"state"`
	// Ticket says how the model packs decisions into tickets; nil when it makes no decisions.
	Ticket *TicketLayout `json:"ticket,omitempty"`
}

// Decision is the result of recommending or evaluating a decision.
type Decision struct {
	// Status is such as optimal, feasible, estimated, infeasible or unknown.
	Status    string         `json:"status"`
	Values    map[string]any `json:"values,omitempty"`
	Given     map[string]any `json:"given,omitempty"`
	Inputs    map[string]any `json:"inputs,omitempty"`
	Objective *Objective     `json:"objective,omitempty"`
	Reason    string         `json:"reason,omitempty"`
}

// Objective is a known objective's Value, or a learned one's Estimate.
type Objective struct {
	Name     string   `json:"name"`
	Value    any      `json:"value,omitempty"`
	Estimate *float64 `json:"estimate,omitempty"`
}

// Proposals holds proposals and whether all that were requested could be made.
type Proposals struct {
	// Status is ready, partial or unavailable.
	Status    string     `json:"status"`
	Proposals []Proposal `json:"proposals"`
}

// Proposal is one decision to try. Only the default learner keeps its proposals, so only its
// proposals have an ID; linear learning and bandit arms reserve nothing, and feedback echoes the
// proposal itself.
type Proposal struct {
	ID *int64 `json:"id,omitempty"`
	// Status is pending, observed or cancelled.
	Status string         `json:"status,omitempty"`
	Values map[string]any `json:"values"`
	Given  map[string]any `json:"given,omitempty"`
	// Inputs holds statistical inputs as bound when proposed, keyed name.value.
	Inputs   map[string]any `json:"inputs,omitempty"`
	Observed map[string]any `json:"observed,omitempty"`
}

// ObservationOptions are the optional parts of an outcome report.
type ObservationOptions struct {
	// Weight is a positive finite observation weight; zero means the default.
	Weight float64
	// NoiseVariance is the measurement variance in outcome units squared; nil means none.
	NoiseVariance *float64
}

// Error is a failed request: the HTTP Status and the server's error Code.
type Error struct {
	Status  int
	Code    string
	Message string
}

func (e *Error) Error() string {
	return fmt.Sprintf("eignex: %d %s: %s", e.Status, e.Code, e.Message)
}
