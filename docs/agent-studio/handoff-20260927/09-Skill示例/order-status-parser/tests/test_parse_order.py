"""Local unit tests. Run: python -m unittest discover -s tests"""
import importlib.util
import unittest
from pathlib import Path

source = Path(__file__).resolve().parents[1] / "scripts" / "parse_order.py"
spec = importlib.util.spec_from_file_location("parse_order", source)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class TestOrderParser(unittest.TestCase):
    def test_valid_record(self):
        result = module.parse_order({"order_id": "MOCK-1001", "status": "运输中", "source": "Mock"})
        self.assertEqual(result["order_id"], "MOCK-1001")

    def test_missing_source(self):
        with self.assertRaises(ValueError):
            module.parse_order({"order_id": "MOCK-1001", "status": "运输中"})

    def test_reject_list(self):
        with self.assertRaises(ValueError):
            module.parse_order([])


if __name__ == "__main__":
    unittest.main()
