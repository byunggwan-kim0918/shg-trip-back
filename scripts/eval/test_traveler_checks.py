"""python3 -I scripts/eval/test_traveler_checks.py"""
import json
import runpy
import tempfile
import unittest
from pathlib import Path

checks = runpy.run_path(str(Path(__file__).with_name("traveler-checks.py")))


class TravelerChecksTest(unittest.TestCase):
    def test_missing_required_is_not_a_pass_and_unavailable_is_not_verified(self):
        score = runpy.run_path(str(Path(__file__).with_name("replay-traveler.py")))["score_one"]
        leg = runpy.run_path(str(Path(__file__).with_name("trip-evidence.py")))["leg_evidence"]
        step = dict(day=1, start="13:00", end="13:20", role="SIGHT", name="gallery")
        arrival = dict(step, start="14:00", end="14:30", route=dict(status="UNAVAILABLE"), minutes=10)
        row = dict(request=dict(startDate="2027-07-08", endDate="2027-07-08"), steps=[step, arrival],
                   actualViolations=[], violations=[])
        for expected in ({}, dict(required=None), dict(required=[])):
            result = score(dict(row, expect=expected), [], {})
            explicit = expected.get("required") == []
            self.assertEqual(result["fixed_expectations"], int(explicit))
            self.assertEqual(result["requirements_unverified"], int(not explicit))
            self.assertEqual(result["explicit_no_requirements"], int(explicit))
            self.assertEqual((result["route_UNAVAILABLE"], result["route_FOUND"]), (1, 0))
        self.assertEqual(leg(arrival), "UNAVAILABLE")
        self.assertEqual(leg(dict(route=dict(status="FOUND", confidence="UNAVAILABLE"))), "UNCONFIRMED_FOUND")
        for bad in ({}, dict(placeIds=9), [dict(placeIds=9)], False):
            with self.assertRaises(ValueError):
                score(dict(row, expect=dict(required=bad)), [], {})

    def test_authored_ids_and_absent_evidence(self):
        replay = runpy.run_path(str(Path(__file__).with_name("replay-traveler.py")))
        hits = replay["expected_identity_hits"]
        for ids in (7, [7]):
            want = dict(placeIds=ids, day=2, time="15:00")
            rows = [dict(placeId=7, day=1, start="15:00"), dict(placeId=7, day=2, start="15:01")]
            self.assertEqual(hits(dict(required=want), rows)["expected_id_hits"], 0)
        for ids in (False, None, "7", [-1], [2**63]):
            with self.assertRaises(ValueError):
                hits(dict(required=dict(placeIds=ids)), [])


    def test_draft_name_is_not_authored_identity_or_an_engine_verdict(self):
        replay = runpy.run_path(str(Path(__file__).with_name("replay-traveler.py")))
        step = dict(day=1, placeId=22, name="Annex", start="18:20", end="19:00", role="SIGHT")
        expect = dict(required=dict(text="visit", day=1, time="18:20", placeIds=[21]))
        row = dict(request=dict(startDate="2027-04-07", endDate="2027-04-07"), steps=[step],
                   actualViolations=[], violations=[dict(severity="HARD")], expect=expect)
        result = replay["score_one"](row, [dict(satisfy=["Annex"])], {})
        self.assertEqual((result["draft_name_hits"], result["expected_id_hits"]), (1, 0))
        self.assertEqual((result["gen_hard_itineraries"], result["eval_hard_itineraries"]), (0, 1))
        for time, hits in [("18:19", 0), ("18:20", 1)]:
            actual = replay["expected_identity_hits"](expect, [dict(step, placeId=21, start=time)])
            self.assertEqual(actual["expected_id_hits"], hits)

    def test_relabeling_a_miss_is_not_an_improvement(self):
        row = dict(id="trip", request={}, finished=True, routes={}, conditions=dict(wants=[dict(text="x")]),
                   actualViolations=[dict(rule="WANT_NOT_FOUND", evidence=["x"], severity="SOFT")],
                   steps=[dict(day=1, placeId=1, start="13:00", end="14:00", role="MEAL")])
        with tempfile.TemporaryDirectory() as folder:
            old, new = [Path(folder) / name for name in ("old", "new")]
            old.write_text(json.dumps(row))
            row["conditions"]["wants"][0]["preference"] = True
            new.write_text(json.dumps(row))
            result = checks["compare_replays"]([old, new], {})
            self.assertEqual(result["changedDenominators"]["trip"]["experience"], [1, 0])
            self.assertEqual(result["withoutFixedExpectations"], ["trip"])
            for side in ("before", "after"):
                self.assertEqual(result["pairs"]["trip"][side]["observed"]["nonRequiredUnmet"], 1)
            old.write_text(json.dumps(dict(row, expect=dict(day=1))))
            new.write_text(json.dumps(dict(row, expect=dict(day=2))))
            with self.assertRaises(ValueError):
                checks["compare_replays"]([old, new], {})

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
