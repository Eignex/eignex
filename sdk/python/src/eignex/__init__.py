"""Client for the Eignex server, with its model definition types and ticket decoding."""

from eignex.api import (
    Decision,
    EignexError,
    ModelDescription,
    Objective,
    Proposal,
    Proposals,
    Query,
    TicketColumn,
    TicketLayout,
)
from eignex.client import EignexClient
from eignex.generated.model import JsonObject, JsonValue, ModelDefinition
from eignex.tickets import decode_base62, decode_ticket

__all__ = [
    "Decision",
    "EignexClient",
    "EignexError",
    "JsonObject",
    "JsonValue",
    "ModelDefinition",
    "ModelDescription",
    "Objective",
    "Proposal",
    "Proposals",
    "Query",
    "TicketColumn",
    "TicketLayout",
    "decode_base62",
    "decode_ticket",
]
