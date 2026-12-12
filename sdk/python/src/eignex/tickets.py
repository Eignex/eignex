"""Reading tickets without contacting the server; the model's layout says how."""

from __future__ import annotations

import json
import struct

from eignex.api import ModelDescription, Proposal, TicketColumn, TicketLayout
from eignex.generated.model import JsonValue

_VERSION = 1
_BASE62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
_DIGITS = {c: i for i, c in enumerate(_BASE62)}
_BLOCK = 32


def _lengths() -> list[int]:
    # Digits per block of 1..32 bytes: the fewest whose range covers the bytes, strictly increasing.
    lengths: list[int] = []
    for size in range(1, _BLOCK + 1):
        digits, span = 0, 1
        while span < 1 << (8 * size):
            span *= 62
            digits += 1
        lengths.append(max(digits, lengths[-1] + 1 if lengths else 0))
    return lengths


_LENGTHS = _lengths()


def decode_base62(text: str) -> bytes:
    """Base62 text to bytes, as kencode's `Base62` encodes them."""
    full = _LENGTHS[-1]
    blocks, last = divmod(len(text), full)
    if last and last not in _LENGTHS:
        raise ValueError(f"invalid encoded length: {len(text)}")
    out = bytearray()
    pieces = [(text[i * full:(i + 1) * full], _BLOCK) for i in range(blocks)]
    if last:
        pieces.append((text[blocks * full:], _LENGTHS.index(last) + 1))
    for piece, size in pieces:
        value = 0
        for char in piece:
            if char not in _DIGITS:
                raise ValueError(f"invalid Base62 character {char!r}")
            value = value * 62 + _DIGITS[char]
        out += (value & ((1 << (8 * size)) - 1)).to_bytes(size, "big")
    return bytes(out)


class _Bits:
    def __init__(self, data: bytes) -> None:
        self.data = data
        self.position = 0

    def read(self, width: int) -> int:
        if self.position + width > len(self.data) * 8:
            raise ValueError("truncated ticket")
        value = 0
        for _ in range(width):
            bit = (self.data[self.position >> 3] >> (7 - (self.position & 7))) & 1
            value = (value << 1) | bit
            self.position += 1
        return value

    def varint(self) -> int:
        value, shift = 0, 0
        while True:
            if shift >= 1 << 16:
                raise ValueError("oversized ticket integer")
            byte = self.read(8)
            value |= (byte & 0x7F) << shift
            if not byte & 0x80:
                return value
            shift += 7

    def double(self) -> float:
        value: float = struct.unpack(">d", self.read(64).to_bytes(8, "big"))[0]
        return value

    def text(self) -> str:
        length = self.varint()
        if length > len(self.data):
            raise ValueError("truncated ticket")
        return bytes(self.read(8) for _ in range(length)).decode("utf-8")

    def finish(self) -> None:
        rest = len(self.data) * 8 - self.position
        if rest >= 8 or (rest and self.read(rest)):
            raise ValueError("trailing ticket data")


def _value(bits: _Bits, column: TicketColumn) -> JsonValue:
    kind = column["type"]
    if kind == "bool":
        return bits.read(1) == 1
    if kind == "int":
        low, high = column["min"], column["max"]
        value = low + bits.read((high - low).bit_length())
        if value > high:
            raise ValueError(f"{column['name']!r} outside its bounds")
        return value
    if kind == "nominal":
        labels = column["labels"]
        index = bits.read((len(labels) - 1).bit_length())
        if index >= len(labels):
            raise ValueError(f"{column['name']!r} has no such label")
        return labels[index]
    if kind == "float":
        return bits.double()
    if kind == "integer":
        zigzag = bits.varint()
        value = -((zigzag + 1) >> 1) if zigzag & 1 else zigzag >> 1
        # As the server writes it: a decimal string beyond 64 bits.
        return value if -(1 << 63) <= value < 1 << 63 else str(value)
    if kind == "real":
        tag = bits.read(2)
        if tag == 0:
            return bits.double()
        if tag == 1:
            return bits.text()
        if tag == 2:
            approximation = bits.double()
            exact: JsonValue = json.loads(bits.text())
            return {"exact": exact, "approximation": None if approximation != approximation else approximation}
        raise ValueError(f"unknown real tag for {column['name']!r}")
    raise ValueError(f"unknown column type {kind!r}")


def decode_ticket(ticket: str, model: ModelDescription | TicketLayout) -> Proposal:
    """
    The decision in `ticket`, as the proposal or recommendation the model made, read with the
    model's description or its layout. Raises `ValueError` for a malformed ticket or one from
    another model.
    """
    if "columns" in model:
        layout: TicketLayout = model  # type: ignore[assignment]
    else:
        description: ModelDescription = model
        if "ticket" not in description:
            raise ValueError("this model makes no tickets")
        layout = description["ticket"]
    if layout["version"] != _VERSION:
        raise ValueError(f"unsupported ticket layout version {layout['version']}")
    bits = _Bits(decode_base62(ticket))
    if bits.read(8) != layout["version"]:
        raise ValueError("unsupported ticket version")
    if bits.read(16) != layout["check"]:
        raise ValueError("the ticket belongs to another model")
    proposal_id = bits.varint() if bits.read(1) else None
    gave = {c["name"]: bits.read(1) == 1 for c in layout["columns"] if c["role"] == "chosen"}
    values: dict[str, JsonValue] = {}
    given: dict[str, JsonValue] = {}
    inputs: dict[str, JsonValue] = {}
    targets = {"value": values, "given": given, "input": inputs}
    for column in layout["columns"]:
        role = column["role"]
        if role == "chosen":
            target = given if gave[column["name"]] else values
        elif role in targets:
            target = targets[role]
        else:
            raise ValueError(f"unknown column role {role!r}")
        target[column["name"]] = _value(bits, column)
    bits.finish()
    proposal: Proposal = {"values": values, "given": given}
    if proposal_id is not None:
        proposal["id"] = proposal_id
    if inputs:
        proposal["inputs"] = inputs
    return proposal
