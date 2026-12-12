"""The Eignex HTTP client."""

from __future__ import annotations

import json
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, cast

from eignex.api import Decision, EignexError, ModelDescription, Proposal, Proposals, Query
from eignex.generated.model import JsonObject, JsonValue, ModelDefinition


class EignexClient:
    """
    Client for an Eignex server at `base_url`, such as `http://localhost:8080`. Definitions are the
    plain dicts the generated `ModelDefinition` type describes. Observations and bandit proposal
    requests depend on the kind of model, so they are dicts shaped as the API reference describes.
    Every failed request raises `EignexError`.
    """

    def __init__(self, base_url: str, timeout: float = 330.0) -> None:
        self._base = base_url.rstrip("/")
        self._timeout = timeout

    def create_model(self, definition: ModelDefinition) -> str:
        """Create a model and return its identifier."""
        return cast(str, self._json("POST", "/v1/models", definition)["id"])

    def list_models(self) -> list[str]:
        """Identifiers of every model on the server."""
        return [model["id"] for model in self._json("GET", "/v1/models")]

    def get_model(self, model: str, timestamp_nanos: int | None = None) -> ModelDescription:
        """A model's definition, capabilities, state and ticket layout, with statistics read at `timestamp_nanos`."""
        query = "" if timestamp_nanos is None else f"?timestampNanos={timestamp_nanos}"
        return cast(ModelDescription, self._json("GET", f"/v1/models/{model}{query}"))

    def recommend(self, model: str, query: Query | None = None) -> Decision:
        """The best known decision for the query's context."""
        return cast(Decision, self._json("POST", f"/v1/models/{model}/recommend", query or {}))

    def recommend_ticket(self, model: str, query: Query | None = None) -> str:
        """The best known decision, packed into a ticket that `decode_ticket` reads."""
        return self._text("POST", f"/v1/models/{model}/recommend/ticket", query or {})

    def evaluate(self, model: str, query: Query) -> Decision:
        """Check the query's supplied values and evaluate their objective."""
        return cast(Decision, self._json("POST", f"/v1/models/{model}/evaluate", query))

    def propose(self, model: str, query: Query | JsonObject | None = None) -> Proposals:
        """Decisions to try next; a bandit takes a request shaped for it, such as its context `{"x": [...]}`."""
        return cast(Proposals, self._json("POST", f"/v1/models/{model}/propose", query or {}))

    def propose_ticket(self, model: str, query: Query | None = None) -> str:
        """One decision to try next, packed into a ticket that `decode_ticket` reads and `observe_ticket` reports on."""
        return self._text("POST", f"/v1/models/{model}/propose/ticket", query or {})

    def observe(self, model: str, observation: JsonObject) -> dict[str, JsonValue]:
        """Add an observation shaped for the model, such as `{"value": 42}`, and return the model's response."""
        return cast(dict[str, JsonValue], self._json("POST", f"/v1/models/{model}/observe", observation))

    def observe_proposal(
        self,
        model: str,
        proposal: Proposal,
        values: JsonObject,
        weight: float | None = None,
        noise_variance: float | None = None,
    ) -> dict[str, JsonValue]:
        """
        Report the measured `values` of a proposal, keyed by outcome name: by its identifier when
        the model keeps it, otherwise by echoing the proposal's values, given and inputs.
        """
        reference: JsonValue
        if "id" in proposal:
            reference = proposal["id"]
        else:
            reference = {key: proposal[key] for key in ("values", "given", "inputs") if key in proposal}
        return self.observe(model, _observation({"proposal": reference, "values": values}, weight, noise_variance))

    def observe_ticket(
        self,
        model: str,
        ticket: str,
        values: JsonObject,
        weight: float | None = None,
        noise_variance: float | None = None,
    ) -> dict[str, JsonValue]:
        """Report the measured `values` of the decision in `ticket`, keyed by outcome name."""
        body = _observation({"values": values}, weight, noise_variance)
        path = f"/v1/models/{model}/observe/{urllib.parse.quote(ticket, safe='')}"
        return cast(dict[str, JsonValue], self._json("POST", path, body))

    def reset(self, model: str) -> dict[str, JsonValue]:
        """Restore a standalone statistic or bandit to its baseline."""
        return cast(dict[str, JsonValue], self._json("POST", f"/v1/models/{model}/reset"))

    def cancel(self, model: str, proposal: int) -> dict[str, JsonValue]:
        """Release a pending proposal of the default learner without adding evidence."""
        return cast(dict[str, JsonValue], self._json("DELETE", f"/v1/models/{model}/proposals/{proposal}"))

    def delete_model(self, model: str) -> None:
        """Release a model."""
        self._text("DELETE", f"/v1/models/{model}")

    def _json(self, method: str, path: str, body: object = None) -> Any:
        return json.loads(self._text(method, path, body))

    def _text(self, method: str, path: str, body: object = None) -> str:
        data = None if body is None else json.dumps(body).encode()
        headers = {} if body is None else {"Content-Type": "application/json"}
        request = urllib.request.Request(self._base + path, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=self._timeout) as response:
                return cast(bytes, response.read()).decode()
        except urllib.error.HTTPError as error:
            text = error.read().decode()
            try:
                parsed = json.loads(text)
            except ValueError:
                parsed = {}
            raise EignexError(error.code, parsed.get("code", "http_error"), parsed.get("message", text)) from None


def _observation(body: dict[str, JsonValue], weight: float | None, noise_variance: float | None) -> dict[str, JsonValue]:
    if weight is not None:
        body["weight"] = weight
    if noise_variance is not None:
        body["noiseVariance"] = noise_variance
    return body


__all__ = ["EignexClient"]
