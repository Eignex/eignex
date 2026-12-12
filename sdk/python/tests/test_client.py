import os
import unittest

from eignex import EignexClient, EignexError, decode_ticket

# Runs against a live server when EIGNEX_URL names one, such as http://localhost:8080.
URL = os.environ.get("EIGNEX_URL")


@unittest.skipUnless(URL, "EIGNEX_URL is not set")
class ClientTest(unittest.TestCase):
    def setUp(self) -> None:
        self.client = EignexClient(URL or "")

    def test_linear_model_takes_echoed_and_ticket_feedback(self) -> None:
        model = self.client.create_model({
            "space": {
                "variables": {"workers": {"int": [1, 8]}},
                "context": {"load": {"int": [1, 8]}},
                "constraints": {"capacity": {"ge": [{"ref": "workers"}, {"ref": "load"}]}},
            },
            "outcome": "latency",
            "objective": {"minimize": "latency"},
            "learning": {"regression": {"bayesianRegression": {"featureSize": 2}}, "posterior": "multivariateGaussian"},
            "seed": 42,
        })
        try:
            given = {"load": 3}
            proposals = self.client.propose(model, {"given": given, "count": 2})["proposals"]
            self.assertEqual(2, len(proposals))
            for proposal in proposals:
                self.assertNotIn("id", proposal)
                self.client.observe_proposal(model, proposal, {"latency": 40})
            description = self.client.get_model(model)
            ticket = self.client.propose_ticket(model, {"given": given})
            decision = decode_ticket(ticket, description)
            self.assertEqual(given, decision.get("given"))
            workers = decision["values"]["workers"]
            assert isinstance(workers, int)
            self.assertGreaterEqual(workers, 3)
            self.client.observe_ticket(model, ticket, {"latency": 35}, weight=2)
            self.assertEqual(3, self.client.get_model(model)["state"]["observations"])
            self.assertEqual("estimated", self.client.recommend(model, {"given": given})["status"])
            with self.assertRaises(EignexError) as error:
                self.client.observe_ticket(model, ticket[:-1], {"latency": 1})
            self.assertEqual("invalid_ticket", error.exception.code)
        finally:
            self.client.delete_model(model)

    def test_known_objective_recommends_and_evaluates(self) -> None:
        model = self.client.create_model({
            "space": {
                "variables": {"workers": {"int": [1, 8]}, "cache": "bool"},
                "context": {"load": {"int": [1, 8]}},
                "constraints": {"capacity": {"ge": [{"ref": "workers"}, {"ref": "load"}]}},
            },
            "objective": {"minimize": "workers"},
        })
        decision = self.client.recommend(model, {"given": {"load": 5}})
        self.assertEqual("optimal", decision["status"])
        self.assertEqual(5, decision.get("values", {}).get("workers"))
        ticket = decode_ticket(self.client.recommend_ticket(model, {"given": {"load": 5}}), self.client.get_model(model))
        self.assertEqual(decision.get("values"), ticket["values"])
        evaluated = self.client.evaluate(model, {"values": {"workers": 2, "cache": True}, "given": {"load": 5}})
        self.assertEqual("infeasible", evaluated["status"])
        self.client.delete_model(model)
        with self.assertRaises(EignexError) as error:
            self.client.get_model(model)
        self.assertEqual(404, error.exception.status)


if __name__ == "__main__":
    unittest.main()
