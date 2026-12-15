"""python3 -I scripts/eval/test_traveler_checks.py"""
import json
import runpy
import tempfile
import unittest
from pathlib import Path

checks = runpy.run_path(str(Path(__file__).with_name("traveler-checks.py")))


class TravelerChecksTest(unittest.TestCase):
    def test_gap_boundaries(self):
        self.assertEqual(checks["gap"](600, 760, 10), (160, 150))
        self.assertEqual(checks["gap"](600, 760, None), (160, None))
        self.assertEqual(checks["gap"](600, 10, 15), (-590, None))

    def test_one_shorter_gap_is_not_reported_as_completely_gone(self):
        def intervals(n):
            return [dict(key="trip/1/7/9", idle=n)]

        change, = checks["gap_changes"](intervals(294), intervals(124))
        self.assertEqual(change["delta"], -170)
        change, = checks["gap_changes"](intervals(149), intervals(150))
        self.assertTrue(change["newLong"])
        change, = checks["gap_changes"](intervals(None), intervals(150))
        self.assertFalse(change["newLong"])
        change, = checks["gap_changes"](intervals(294) * 2, intervals(124))
        self.assertEqual(change["status"], "ambiguous")
        self.assertEqual(checks["gap"](600, 615, 20), (15, 0))

    def test_intermediate_visits_compare_the_same_outer_endpoints(self):
        first = dict(day=1, placeId=1, end="12:32")
        last = dict(day=1, placeId=2, start="17:30", minutes=4)
        before = dict(steps=[first, last])
        after = dict(steps=[first, dict(day=1, placeId=3, start="12:38", end="13:55", minutes=6),
                            dict(day=1, placeId=4, start="14:03", end="15:20", minutes=8), dict(last, minutes=6)])
        change, = checks["split_gaps"](before, after)
        self.assertEqual((change["before"], change["after"], change["delta"]), (294, 124, -170))
        self.assertEqual((change["travelBefore"], change["travelAfter"]), (4, 20))
        after["steps"][1]["minutes"] = None
        self.assertEqual(checks["split_gaps"](before, after), [])

    def test_baseline_and_regression_are_distinct_from_free_time(self):
        row = dict(id="trip", request={}, finished=True, routes={}, conditions=dict(wants=[]),
                   actualViolations=[], steps=[
                       dict(day=1, placeId=2, start="12:00", end="14:50", role="MEAL"),
                       dict(day=1, placeId=3, start="17:30", end="18:30", role="MEAL", minutes=10),
                       dict(day=2, placeId=4, start="10:00", end="11:00", role="SIGHT")])
        with tempfile.TemporaryDirectory() as folder:
            old, new = [Path(folder) / name for name in ("old", "new")]
            old.write_text(json.dumps(row))
            row["actualViolations"] = [dict(rule="WANT_TIME", severity="HARD")]
            new.write_text(json.dumps(row))
            result = checks["compare_replays"]([old, new], {"trip/1/2/3": "intentional"})
            obs = result["pairs"]["trip"]["before"]["observed"]
            self.assertEqual((obs["pairs"], obs["netLong"], obs["meal1730"]), (1, 1, 1))
            self.assertEqual((obs["intentional"], obs["unintended"], obs["mealLegMinutes"]), (1, 0, 10))
            agg = result["gapSummary"]["after"]
            self.assertEqual((agg["dailyMedian"], agg["dailyP95"]), (75, 150))
            self.assertEqual(agg["thresholds"], {60: 1, 90: 1, 120: 1, 150: 1})
            self.assertEqual(result["newHard"], ["trip"])
            new.write_text(json.dumps(dict(row, request=dict(travelers=3))))
            with self.assertRaises(ValueError):
                checks["compare_replays"]([old, new], {})


if __name__ == "__main__":
    unittest.main()
