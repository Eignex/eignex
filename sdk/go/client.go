package eignex

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
)

// Client talks to an Eignex server. Definitions use the generated ModelDefinition types.
// Observations and bandit proposal requests depend on the kind of model, so they are JSON values
// shaped as the API reference describes. Every failed request returns an *Error.
type Client struct {
	base string
	// HTTP sends the requests; http.DefaultClient when nil.
	HTTP *http.Client
}

// NewClient returns a client for the server at baseURL, such as http://localhost:8080.
func NewClient(baseURL string) *Client {
	return &Client{base: strings.TrimRight(baseURL, "/")}
}

// CreateModel creates a model and returns its identifier.
func (c *Client) CreateModel(ctx context.Context, definition ModelDefinition) (string, error) {
	var created struct {
		ID string `json:"id"`
	}
	err := c.json(ctx, http.MethodPost, "/v1/models", definition, &created)
	return created.ID, err
}

// ListModels returns the identifiers of every model on the server.
func (c *Client) ListModels(ctx context.Context) ([]string, error) {
	var models []struct {
		ID string `json:"id"`
	}
	if err := c.json(ctx, http.MethodGet, "/v1/models", nil, &models); err != nil {
		return nil, err
	}
	ids := make([]string, len(models))
	for i, model := range models {
		ids[i] = model.ID
	}
	return ids, nil
}

// GetModel returns a model's definition, capabilities, state and ticket layout.
func (c *Client) GetModel(ctx context.Context, id string) (*ModelDescription, error) {
	var description ModelDescription
	if err := c.json(ctx, http.MethodGet, "/v1/models/"+id, nil, &description); err != nil {
		return nil, err
	}
	return &description, nil
}

// Recommend returns the best known decision for the query's context.
func (c *Client) Recommend(ctx context.Context, id string, query Query) (*Decision, error) {
	var decision Decision
	if err := c.json(ctx, http.MethodPost, "/v1/models/"+id+"/recommend", query, &decision); err != nil {
		return nil, err
	}
	return &decision, nil
}

// RecommendTicket returns the best known decision packed into a ticket that DecodeTicket reads.
func (c *Client) RecommendTicket(ctx context.Context, id string, query Query) (string, error) {
	return c.text(ctx, http.MethodPost, "/v1/models/"+id+"/recommend/ticket", query)
}

// Evaluate checks the query's supplied values and evaluates their objective.
func (c *Client) Evaluate(ctx context.Context, id string, query Query) (*Decision, error) {
	var decision Decision
	if err := c.json(ctx, http.MethodPost, "/v1/models/"+id+"/evaluate", query, &decision); err != nil {
		return nil, err
	}
	return &decision, nil
}

// Propose returns decisions to try next. A bandit takes a request shaped for it, such as its
// context {"x": [...]}, as a map; other models take a Query.
func (c *Client) Propose(ctx context.Context, id string, request any) (*Proposals, error) {
	var proposals Proposals
	if err := c.json(ctx, http.MethodPost, "/v1/models/"+id+"/propose", request, &proposals); err != nil {
		return nil, err
	}
	return &proposals, nil
}

// ProposeTicket returns one decision to try next, packed into a ticket that DecodeTicket reads
// and ObserveTicket reports on.
func (c *Client) ProposeTicket(ctx context.Context, id string, query Query) (string, error) {
	return c.text(ctx, http.MethodPost, "/v1/models/"+id+"/propose/ticket", query)
}

// Observe adds an observation shaped for the model, such as {"value": 42}, and returns the
// model's response.
func (c *Client) Observe(ctx context.Context, id string, observation any) (map[string]any, error) {
	var response map[string]any
	err := c.json(ctx, http.MethodPost, "/v1/models/"+id+"/observe", observation, &response)
	return response, err
}

// ObserveProposal reports the measured values of a proposal, keyed by outcome name: by its
// identifier when the model keeps it, otherwise by echoing its values, given and inputs.
func (c *Client) ObserveProposal(ctx context.Context, id string, proposal Proposal, values map[string]any, options *ObservationOptions) (map[string]any, error) {
	body := observation(values, options)
	if proposal.ID != nil {
		body["proposal"] = *proposal.ID
	} else {
		echo := map[string]any{"values": proposal.Values}
		if proposal.Given != nil {
			echo["given"] = proposal.Given
		}
		if proposal.Inputs != nil {
			echo["inputs"] = proposal.Inputs
		}
		body["proposal"] = echo
	}
	return c.Observe(ctx, id, body)
}

// ObserveTicket reports the measured values of the decision in ticket, keyed by outcome name.
func (c *Client) ObserveTicket(ctx context.Context, id string, ticket string, values map[string]any, options *ObservationOptions) (map[string]any, error) {
	var response map[string]any
	path := "/v1/models/" + id + "/observe/" + url.PathEscape(ticket)
	err := c.json(ctx, http.MethodPost, path, observation(values, options), &response)
	return response, err
}

// Reset restores a standalone statistic or bandit to its baseline.
func (c *Client) Reset(ctx context.Context, id string) (map[string]any, error) {
	var response map[string]any
	err := c.json(ctx, http.MethodPost, "/v1/models/"+id+"/reset", nil, &response)
	return response, err
}

// Cancel releases a pending proposal of the default learner without adding evidence.
func (c *Client) Cancel(ctx context.Context, id string, proposal int64) (map[string]any, error) {
	var response map[string]any
	err := c.json(ctx, http.MethodDelete, fmt.Sprintf("/v1/models/%s/proposals/%d", id, proposal), nil, &response)
	return response, err
}

// DeleteModel releases a model.
func (c *Client) DeleteModel(ctx context.Context, id string) error {
	_, err := c.text(ctx, http.MethodDelete, "/v1/models/"+id, nil)
	return err
}

func observation(values map[string]any, options *ObservationOptions) map[string]any {
	body := map[string]any{"values": values}
	if options != nil && options.Weight != 0 {
		body["weight"] = options.Weight
	}
	if options != nil && options.NoiseVariance != nil {
		body["noiseVariance"] = *options.NoiseVariance
	}
	return body
}

func (c *Client) json(ctx context.Context, method, path string, body, result any) error {
	text, err := c.text(ctx, method, path, body)
	if err != nil {
		return err
	}
	return json.Unmarshal([]byte(text), result)
}

func (c *Client) text(ctx context.Context, method, path string, body any) (string, error) {
	var reader io.Reader
	if body != nil {
		encoded, err := json.Marshal(body)
		if err != nil {
			return "", err
		}
		reader = bytes.NewReader(encoded)
	}
	request, err := http.NewRequestWithContext(ctx, method, c.base+path, reader)
	if err != nil {
		return "", err
	}
	if body != nil {
		request.Header.Set("Content-Type", "application/json")
	}
	client := c.HTTP
	if client == nil {
		client = http.DefaultClient
	}
	response, err := client.Do(request)
	if err != nil {
		return "", err
	}
	defer response.Body.Close()
	text, err := io.ReadAll(response.Body)
	if err != nil {
		return "", err
	}
	if response.StatusCode < 200 || response.StatusCode > 299 {
		var failure struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		}
		if json.Unmarshal(text, &failure) != nil || failure.Code == "" {
			failure.Code, failure.Message = "http_error", string(text)
		}
		return "", &Error{Status: response.StatusCode, Code: failure.Code, Message: failure.Message}
	}
	return string(text), nil
}
