import json
import unittest
from pathlib import Path
from typing import Any

from eignex import TicketLayout, decode_ticket

VECTORS: list[dict[str, Any]] = json.loads((Path(__file__).parents[2] / "schema" / "ticket-vectors.json").read_text())


class TicketTest(unittest.TestCase):
    def test_golden_tickets_decode_to_their_decisions(self) -> None:
        for vector in VECTORS:
            decoded = decode_ticket(vector["ticket"], vector["layout"])
            expected = vector["decoded"]
            self.assertEqual(expected.get("proposal"), decoded.get("id"))
            self.assertEqual(expected["values"], decoded["values"])
            self.assertEqual(expected["given"], decoded.get("given"))
            self.assertEqual(expected["inputs"], decoded.get("inputs", {}))

    def test_damaged_or_foreign_tickets_are_rejected(self) -> None:
        layout: TicketLayout = VECTORS[0]["layout"]
        ticket: str = VECTORS[0]["ticket"]
        for bad in [ticket[:-1], ticket + "0", "0", "not-base62!"]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                decode_ticket(bad, layout)
        with self.assertRaises(ValueError):
            decode_ticket(ticket, {**layout, "check": layout["check"] ^ 1})


if __name__ == "__main__":
    unittest.main()
