import tempfile
import unittest
from pathlib import Path

from remote_published_rail_canary import ENDPOINT, log_cursor, rail_calls_since, same_line_rows


class PublishedRailCanaryEvidenceTest(unittest.TestCase):
    def test_matches_complete_rows_instead_of_independent_times(self):
        items = [
            {"trainNumber": "73", "departureTime": "12:10", "arrivalTime": "15:20"},
            {"trainNumber": "81", "departureTime": "13:00", "arrivalTime": "16:12"},
            {"trainNumber": "12", "departureTime": "14:10", "arrivalTime": "17:12"},
        ]
        self.assertEqual(same_line_rows(
            "| KTX 73 | 12:10 | 15:20 |\n| KTX 81 | 13:00 | 16:12 |", items
        ), [("73", "12:10", "15:20"), ("81", "13:00", "16:12")])
        self.assertEqual(same_line_rows(
            "73 12:10 → 16:12\n81 13:00 → 15:20\n열차 14:10 → 17:12", items
        ), [])

    def test_a_later_worker_observation_cannot_use_prior_requests_or_errors(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "worker.log"
            path.write_text(f"old {ENDPOINT} 200 None\n", encoding="utf-8")
            cursor = log_cursor(path)
            with path.open("a", encoding="utf-8") as stream:
                stream.write(f"new {ENDPOINT} 502 None\nnew {ENDPOINT} 200 None\n")
            self.assertEqual(rail_calls_since(path, cursor), 1)
            path.write_text("", encoding="utf-8")
            with self.assertRaisesRegex(RuntimeError, "rotated"):
                rail_calls_since(path, cursor)
