import csv
import datetime
import io
import json
import os
import tempfile
import unittest
import zipfile

import curated_gtfs

SPEC = {
    "id": "jp-test-ferry", "country": "JP", "timezone": "Asia/Tokyo",
    "agency": {"name": "テスト汽船", "url": "https://example.test/"},
    "source": {"url": "https://example.test/timetable", "checked": "2026-11-28", "level": "OPERATOR_WEB"},
    "valid": {"from": "2026-10-01", "to": "2027-03-31"},
    "stops": [{"id": "uno", "name": "宇野港", "lat": 34.4892, "lon": 133.9525},
              {"id": "miyanoura", "name": "宮浦港", "lat": 34.4627, "lon": 133.9866},
              {"id": "honmura", "name": "本村港", "lat": 34.4607, "lon": 134.0007}],
    "routes": [{"id": "uno-miyanoura", "name": "宇野－宮浦", "mode": "FERRY",
                "fare": {"adult": 300, "child": 150, "currency": "JPY"},
                "trips": [{"days": "daily", "stops": ["uno", "miyanoura"], "times": ["06:10-06:30", "23:50-24:10"]},
                          {"days": "weekends", "stops": ["miyanoura", "uno"], "times": ["07:00-07:20"]},
                          {"days": "dates:2026-12-31,2027-01-01", "stops": ["uno", "miyanoura", "honmura"],
                           "times": ["10:00,10:20,10:40"]}]}],
}


def rows(z, name):
    return list(csv.DictReader(io.TextIOWrapper(z.open(name), "utf-8")))


class CuratedGtfsTest(unittest.TestCase):

    def build(self, spec, today="2026-11-28"):
        d = tempfile.mkdtemp()
        with open(os.path.join(d, "a.json"), "w", encoding="utf-8") as f:
            json.dump(spec, f, ensure_ascii=False)
        out = os.path.join(d, "out.zip")
        report = curated_gtfs.build(d, out, "JP", datetime.date.fromisoformat(today))
        return out, report

    def test_writes_trips_calendars_and_fares(self):
        out, report = self.build(SPEC)
        self.assertTrue(report[0].startswith("ok jp-test-ferry: 1 routes, 4 trips"))
        with zipfile.ZipFile(out) as z:
            trips = rows(z, "trips.txt")
            times = rows(z, "stop_times.txt")
            cal = {c["service_id"]: c for c in rows(z, "calendar.txt")}
            dates = rows(z, "calendar_dates.txt")
            fares = rows(z, "fare_attributes.txt")
        self.assertEqual(len(trips), 4)
        self.assertIn("24:10:00", [t["arrival_time"] for t in times])
        daily = cal["jp-test-ferry:uno-miyanoura:daily"]
        self.assertEqual((daily["start_date"], daily["end_date"]), ("20261128", "20270331"))
        self.assertEqual(cal["jp-test-ferry:uno-miyanoura:weekends"]["monday"], "0")
        added = sorted(d["date"] for d in dates if d["exception_type"] == "1")
        removed = {(d["service_id"], d["date"]) for d in dates if d["exception_type"] == "2"}
        self.assertEqual(added, ["20261231", "20270101"])
        self.assertIn(("jp-test-ferry:uno-miyanoura:daily", "20261231"), removed, "특정 날짜는 정기 운행을 대신한다")
        self.assertIn(("jp-test-ferry:uno-miyanoura:weekends", "20270101"), removed)
        self.assertEqual(fares[0]["price"], "300.00")

    def test_groups_adjacent_piers_into_one_station(self):
        spec = json.loads(json.dumps(SPEC))
        spec["stops"].append({"id": "uno2", "name": "宇野港 旅客船乗り場", "lat": 34.4900, "lon": 133.9530})
        out, _ = self.build(spec)
        with zipfile.ZipFile(out) as z:
            stops = {s["stop_id"]: s for s in rows(z, "stops.txt")}
        station = stops["jp-test-ferry:uno"]["parent_station"]
        self.assertTrue(station)
        self.assertEqual(stops["jp-test-ferry:uno2"]["parent_station"], station)
        self.assertEqual(stops[station]["location_type"], "1")
        self.assertEqual(stops["jp-test-ferry:miyanoura"]["parent_station"], "", "4km 떨어진 항구는 묶지 않는다")

    def test_same_input_same_bytes(self):
        a, _ = self.build(SPEC)
        b, _ = self.build(SPEC)
        with open(a, "rb") as x, open(b, "rb") as y:
            self.assertEqual(x.read(), y.read())

    def test_skips_ended_timetable_and_missing_source(self):
        ended = dict(SPEC, id="jp-old", valid={"from": "2025-04-01", "to": "2026-03-31"})
        nosource = dict(SPEC, id="jp-nosrc", source={"url": "", "checked": "2026-11-28", "level": "OPERATOR_WEB"})
        d = tempfile.mkdtemp()
        for i, s in enumerate([ended, nosource, SPEC]):
            with open(os.path.join(d, f"{i}.json"), "w", encoding="utf-8") as f:
                json.dump(s, f, ensure_ascii=False)
        report = curated_gtfs.build(d, os.path.join(d, "o.zip"), "JP", datetime.date(2026, 11, 28))
        self.assertIn("skip jp-old: timetable ended 2026-03-31", report)
        self.assertIn("skip jp-nosrc: source url/checked/level missing", report)

    def test_open_ended_timetable_runs_half_a_year_from_check(self):
        spec = dict(SPEC, valid={"from": "2026-10-01"})
        out, _ = self.build(spec)
        with zipfile.ZipFile(out) as z:
            cal = {c["service_id"]: c for c in rows(z, "calendar.txt")}
        self.assertEqual(cal["jp-test-ferry:uno-miyanoura:daily"]["end_date"], "20270530")

    def test_warns_and_reports_timetables_ending_soon(self):
        spec = dict(SPEC, valid={"from": "2026-10-01", "to": "2026-12-05"})
        out, report = self.build(spec)
        self.assertIn("warn jp-test-ferry: timetable ends 2026-12-05, recheck https://example.test/timetable", report)
        d = os.path.dirname(out)
        rows = curated_gtfs.status(d, datetime.date(2026, 11, 28))
        self.assertEqual((rows[0]["state"], rows[0]["daysLeft"]), ("expiring", 7))

    def test_rejects_times_that_do_not_match_stops(self):
        bad = json.loads(json.dumps(SPEC))
        bad["routes"][0]["trips"][0]["times"] = ["06:10,06:30,06:50"]
        with self.assertRaises(ValueError):
            self.build(bad)


if __name__ == "__main__":
    unittest.main()
