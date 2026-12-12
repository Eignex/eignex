package eignex

import (
	"context"
	"errors"
	"os"
	"testing"
)

// The client tests run against a live server when EIGNEX_URL names one, such as http://localhost:8080.
func liveClient(t *testing.T) *Client {
	t.Helper()
	url := os.Getenv("EIGNEX_URL")
	if url == "" {
		t.Skip("EIGNEX_URL is not set")
	}
	return NewClient(url)
}

func capacity() map[string]BoolExpr {
	return map[string]BoolExpr{"capacity": BoolExprGe{Left: IntExprRef{Name: "workers"}, Right: IntExprRef{Name: "load"}}}
}

func TestLinearModelTakesEchoedAndTicketFeedback(t *testing.T) {
	client, ctx := liveClient(t), context.Background()
	outcome, seed := "latency", int64(42)
	id, err := client.CreateModel(ctx, ModelDefinition{
		Space: &DecisionSpaceDef{
			Variables:   map[string]VarSpec{"workers": VarSpecInt{Min: 1, Max: 8}},
			Context:     map[string]VarSpec{"load": VarSpecInt{Min: 1, Max: 8}},
			Constraints: capacity(),
		},
		Outcome:   &outcome,
		Objective: &ModelObjective{Minimize: &outcome},
		Learning: &LinearLearning{
			Regression: StatSpecBayesianRegression{FeatureSize: 2},
			Posterior:  RegressionPosteriorMultivariateGaussian{},
		},
		Seed: &seed,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer client.DeleteModel(ctx, id)
	given := map[string]any{"load": 3}
	proposals, err := client.Propose(ctx, id, Query{Given: given, Count: 2})
	if err != nil {
		t.Fatal(err)
	}
	if len(proposals.Proposals) != 2 {
		t.Fatalf("%d proposals", len(proposals.Proposals))
	}
	for _, proposal := range proposals.Proposals {
		if proposal.ID != nil {
			t.Fatal("a linear proposal has an identifier")
		}
		if _, err := client.ObserveProposal(ctx, id, proposal, map[string]any{"latency": 40}, nil); err != nil {
			t.Fatal(err)
		}
	}
	model, err := client.GetModel(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	ticket, err := client.ProposeTicket(ctx, id, Query{Given: given})
	if err != nil {
		t.Fatal(err)
	}
	decision, err := DecodeTicket(ticket, model.Ticket)
	if err != nil {
		t.Fatal(err)
	}
	if decision.Given["load"] != int64(3) || decision.Values["workers"].(int64) < 3 {
		t.Fatalf("decoded %v", decision)
	}
	if _, err := client.ObserveTicket(ctx, id, ticket, map[string]any{"latency": 35}, &ObservationOptions{Weight: 2}); err != nil {
		t.Fatal(err)
	}
	model, err = client.GetModel(ctx, id)
	if err != nil || model.State["observations"] != float64(3) {
		t.Fatalf("observations %v, %v", model.State["observations"], err)
	}
	recommended, err := client.Recommend(ctx, id, Query{Given: given})
	if err != nil || recommended.Status != "estimated" {
		t.Fatalf("recommended %v, %v", recommended, err)
	}
	_, err = client.ObserveTicket(ctx, id, ticket[:len(ticket)-1], map[string]any{"latency": 1}, nil)
	var failure *Error
	if !errors.As(err, &failure) || failure.Code != "invalid_ticket" {
		t.Fatalf("damaged ticket: %v", err)
	}
}

func TestKnownObjectiveRecommendsAndEvaluates(t *testing.T) {
	client, ctx := liveClient(t), context.Background()
	workers := "workers"
	id, err := client.CreateModel(ctx, ModelDefinition{
		Space: &DecisionSpaceDef{
			Variables:   map[string]VarSpec{"workers": VarSpecInt{Min: 1, Max: 8}, "cache": VarSpecBool{}},
			Context:     map[string]VarSpec{"load": VarSpecInt{Min: 1, Max: 8}},
			Constraints: capacity(),
		},
		Objective: &ModelObjective{Minimize: &workers},
	})
	if err != nil {
		t.Fatal(err)
	}
	query := Query{Given: map[string]any{"load": 5}}
	decision, err := client.Recommend(ctx, id, query)
	if err != nil || decision.Status != "optimal" || decision.Values["workers"] != float64(5) {
		t.Fatalf("recommended %v, %v", decision, err)
	}
	model, err := client.GetModel(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	ticket, err := client.RecommendTicket(ctx, id, query)
	if err != nil {
		t.Fatal(err)
	}
	packed, err := DecodeTicket(ticket, model.Ticket)
	if err != nil || packed.Values["workers"] != int64(5) || packed.Values["cache"] != decision.Values["cache"] {
		t.Fatalf("decoded %v, %v", packed, err)
	}
	evaluated, err := client.Evaluate(ctx, id, Query{Values: map[string]any{"workers": 2, "cache": true}, Given: map[string]any{"load": 5}})
	if err != nil || evaluated.Status != "infeasible" {
		t.Fatalf("evaluated %v, %v", evaluated, err)
	}
	if err := client.DeleteModel(ctx, id); err != nil {
		t.Fatal(err)
	}
	_, err = client.GetModel(ctx, id)
	var failure *Error
	if !errors.As(err, &failure) || failure.Status != 404 {
		t.Fatalf("deleted model: %v", err)
	}
}
