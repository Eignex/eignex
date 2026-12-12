import unittest

from tests.generated.examples import examples


class ExamplesTest(unittest.TestCase):
    # mypy checks every example against ModelDefinition; this only confirms they were found.
    def test_definition_examples_are_present(self) -> None:
        self.assertGreaterEqual(len(examples), 30)


if __name__ == "__main__":
    unittest.main()
