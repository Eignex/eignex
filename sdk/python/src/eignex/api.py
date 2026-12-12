"""Request and response shapes of the Eignex API."""

from __future__ import annotations

from typing import NotRequired, TypedDict

from eignex.generated.model import JsonObject, JsonValue, ModelDefinition


class Query(TypedDict, total=False):
    """Context and values for recommend, evaluate and propose requests."""

    given: JsonObject
    """Context values held fixed for this request."""
    values: JsonObject
    """A complete decision to evaluate."""
    count: int
    """Proposals to return, from 1 to 64."""
    timeoutMillis: int
    """Deadline including admission waiting; absent uses the server's default."""


class TicketColumn(TypedDict):
    """One packed value: its name under `values`, `given` or `inputs`, its type and its role."""

    name: str
    type: str
    """`bool`, `int`, `nominal`, `float`, `integer` or `real`."""
    role: str
    """`value`, `given`, `input`, or `chosen` when the ticket says whether the caller gave it."""
    min: NotRequired[int]
    max: NotRequired[int]
    labels: NotRequired[list[str]]


class TicketLayout(TypedDict):
    """How a model packs a decision into a ticket."""

    version: int
    check: int
    columns: list[TicketColumn]


class ModelDescription(TypedDict):
    """A model's definition, supported operations, state and ticket layout."""

    definition: ModelDefinition
    capabilities: list[str]
    state: dict[str, JsonValue]
    ticket: NotRequired[TicketLayout]
    """Absent when the model makes no decisions."""


class Objective(TypedDict):
    """A known objective's `value`, or a learned one's `estimate`."""

    name: str
    value: NotRequired[JsonValue]
    estimate: NotRequired[float | None]


class Decision(TypedDict):
    """The result of recommending or evaluating a decision."""

    status: str
    """Such as `optimal`, `feasible`, `estimated`, `infeasible` or `unknown`."""
    values: NotRequired[dict[str, JsonValue]]
    given: NotRequired[dict[str, JsonValue]]
    inputs: NotRequired[dict[str, JsonValue]]
    objective: NotRequired[Objective]
    reason: NotRequired[str]


class Proposal(TypedDict):
    """
    One decision to try. Only the default learner keeps its proposals, so only its proposals have
    an `id`; linear learning and bandit arms reserve nothing, and feedback echoes the proposal.
    """

    id: NotRequired[int]
    status: NotRequired[str]
    """`pending`, `observed` or `cancelled`."""
    values: dict[str, JsonValue]
    given: NotRequired[dict[str, JsonValue]]
    inputs: NotRequired[dict[str, JsonValue]]
    """Statistical inputs as bound when proposed, keyed `name.value`."""
    observed: NotRequired[dict[str, JsonValue]]


class Proposals(TypedDict):
    """Proposals and whether all that were requested could be made."""

    status: str
    """`ready`, `partial` or `unavailable`."""
    proposals: list[Proposal]


class EignexError(Exception):
    """A failed request: the HTTP `status` and the server's error `code`."""

    def __init__(self, status: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.code = code
