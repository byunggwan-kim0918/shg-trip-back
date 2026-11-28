"""공개 GTFS가 없는 노선(운영기관 웹·PDF 시간표에서 옮긴 배·버스)을 GTFS로 만든다.

사용: python3 -I curated_gtfs.py SRC_DIR OUT.zip [--country JP] [--today YYYYMMDD]

SRC_DIR의 *.json 하나가 운영기관 하나다(형식은 curated/README.md). 날짜를 적은 묶음(dates:)은 그날 같은 노선의
정기 묶음을 대신한다. 시간표 기간(valid)이 끝난 파일은 싣지 않고 report에
남긴다. 기간 끝이 없으면 확인한 날(source.checked)부터 MAX_OPEN_DAYS까지만 운행하는 것으로 둔다. 확인하지 않은 미래 시간표를
확정처럼 늘리지 않기 위해서다.
"""
import argparse
import csv
import datetime
import hashlib
import io
import json
import math
import os
import sys
import zipfile

ROUTE_TYPES = {"FERRY": 4, "BUS": 3, "RAIL": 2, "AIR": 1100, "CABLE": 6}
WEEKDAYS = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"]
DAY_SETS = {
    "daily": WEEKDAYS,
    "weekdays": WEEKDAYS[:5],
    "weekends": WEEKDAYS[5:],
    # 공휴일 달력은 나라마다 다르고 여기서 모른다. 주말만 싣고 공휴일 운행은 사유에 남긴다.
    "weekends_holidays": WEEKDAYS[5:],
}
# 같은 운영기관 정류장이 이 거리(m, 걸어서 5분) 안이면 한 역으로 묶는다. 붙어 있는 페리·여객선 선착장을 길 없이도 함께 쓰게 한다.
STATION_METERS = 400
# 끝 날짜가 없는 시간표를 확인한 날부터 이 날수까지만 싣는다. 계절 개정 주기(반년)다.
MAX_OPEN_DAYS = 183
LEVELS = {"OPERATOR_WEB", "OPERATOR_PDF", "GOVERNMENT", "SECONDARY"}
# 시간표 끝이 이 날수 안이면 다시 확인하라고 알린다. 판 보관소의 만료 예정 기준과 같다.
EXPIRY_WARN_DAYS = 14


def day(s):
    return datetime.date.fromisoformat(str(s))


def gtfs_time(hhmm):
    h, m = hhmm.strip().split(":")
    return f"{int(h):02d}:{int(m):02d}:00"


def minutes(hhmm):
    h, m = hhmm.strip().split(":")
    return int(h) * 60 + int(m)


def parse_times(entry, n_stops):
    """'06:10-06:30'(두 정류장) 또는 '06:10,06:40,07:05'(정류장마다)를 정류장 수만큼의 시각 목록으로."""
    parts = entry.split("-") if "-" in entry and "," not in entry else entry.split(",")
    parts = [p.strip() for p in parts]
    if len(parts) != n_stops:
        raise ValueError(f"times {entry!r} has {len(parts)} values for {n_stops} stops")
    prev = None
    for p in parts:
        if prev is not None and minutes(p) < prev:
            raise ValueError(f"times {entry!r} go backwards")
        prev = minutes(p)
    return parts


def service_of(days, start, end):
    """days 표기를 (service_id 꼬리, 요일 목록, 특정 날짜 목록)으로."""
    days = str(days).strip()
    if days.startswith("dates:"):
        dates = sorted(day(d).strftime("%Y%m%d") for d in days[6:].split(",") if d.strip())
        return "d" + hashlib.sha1(",".join(dates).encode()).hexdigest()[:8], [], dates
    if days in DAY_SETS:
        return days, DAY_SETS[days], []
    picked = [d.strip().lower()[:3] for d in days.split(",")]
    bad = [d for d in picked if d not in WEEKDAYS]
    if bad:
        raise ValueError(f"unknown days {days!r}")
    return "w" + "".join(str(WEEKDAYS.index(d)) for d in picked), picked, []


def meters(a, b):
    dlat = math.radians(b["lat"] - a["lat"])
    dlon = math.radians(b["lon"] - a["lon"])
    h = math.sin(dlat / 2) ** 2 + math.cos(math.radians(a["lat"])) * math.cos(math.radians(b["lat"])) * math.sin(dlon / 2) ** 2
    return 6371000 * 2 * math.asin(math.sqrt(h))


def stations(fid, raw):
    """STATION_METERS 안 정류장 묶음마다 상위 역 행을 만들고 정류장 id -> 역 id를 돌려준다. 혼자인 정류장은 묶지 않는다."""
    pts = [{"id": s["id"], "name": s["name"], "lat": float(s["lat"]), "lon": float(s["lon"])} for s in raw]
    parent, rows = {}, []
    for i, a in enumerate(pts):
        if a["id"] in parent:
            continue
        group = [b for b in pts[i:] if b["id"] not in parent and meters(a, b) <= STATION_METERS]
        if len(group) < 2:
            continue
        sid = f"{fid}:station:{a['id']}"
        for b in group:
            parent[b["id"]] = sid
        rows.append({"stop_id": sid, "stop_name": a["name"],
                     "stop_lat": f"{sum(b['lat'] for b in group) / len(group):.6f}",
                     "stop_lon": f"{sum(b['lon'] for b in group) / len(group):.6f}", "location_type": 1,
                     "parent_station": ""})
    return parent, rows


def status(src_dir, today=None):
    """수집 시간표마다 기간 끝·남은 날·다시 확인할 주소. 끝이 없으면 확인한 날부터 MAX_OPEN_DAYS를 끝으로 본다."""
    today = today or datetime.date.today()
    out = []
    for name in sorted(os.listdir(src_dir)):
        if not name.endswith(".json"):
            continue
        with open(os.path.join(src_dir, name), encoding="utf-8") as f:
            spec = json.load(f)
        src, valid = spec.get("source") or {}, spec.get("valid") or {}
        if not src.get("checked"):
            out.append({"id": spec.get("id"), "state": "invalid"})
            continue
        end = day(valid["to"]) if valid.get("to") else day(src["checked"]) + datetime.timedelta(days=MAX_OPEN_DAYS)
        left = (end - today).days
        state = "expired" if left < 0 else "expiring" if left <= EXPIRY_WARN_DAYS else "ok"
        out.append({"id": spec["id"], "end": end.isoformat(), "daysLeft": left, "state": state,
                    "openEnded": not valid.get("to"), "checked": src["checked"], "source": src.get("url")})
    return out


def build(src_dir, out, country=None, today=None):
    today = today or datetime.date.today()
    report, agencies, stops, routes, trips, stop_times, calendars, dates_rows = [], [], [], [], [], [], {}, []
    fare_attrs, fare_rules, start_all, end_all = [], [], None, None
    for name in sorted(os.listdir(src_dir)):
        if not name.endswith(".json"):
            continue
        with open(os.path.join(src_dir, name), encoding="utf-8") as f:
            spec = json.load(f)
        fid = spec["id"]
        if country and spec.get("country") != country:
            continue
        src = spec.get("source") or {}
        if src.get("level") not in LEVELS or not src.get("url") or not src.get("checked"):
            report.append(f"skip {fid}: source url/checked/level missing")
            continue
        valid = spec.get("valid") or {}
        start = day(valid["from"]) if valid.get("from") else day(src["checked"])
        end = day(valid["to"]) if valid.get("to") else day(src["checked"]) + datetime.timedelta(days=MAX_OPEN_DAYS)
        if end < today:
            report.append(f"skip {fid}: timetable ended {end}")
            continue
        start = max(start, today)
        if (end - today).days <= EXPIRY_WARN_DAYS:
            report.append(f"warn {fid}: timetable ends {end}, recheck {src['url']}")
        agencies.append({"agency_id": fid, "agency_name": spec["agency"]["name"],
                         "agency_url": spec["agency"].get("url") or src["url"],
                         "agency_timezone": spec["timezone"]})
        stop_ids = {}
        parents, station_rows = stations(fid, spec["stops"])
        stops.extend(station_rows)
        for s in spec["stops"]:
            sid = f"{fid}:{s['id']}"
            stop_ids[s["id"]] = sid
            stops.append({"stop_id": sid, "stop_name": s["name"], "stop_lat": f"{float(s['lat']):.6f}",
                          "stop_lon": f"{float(s['lon']):.6f}", "location_type": 0,
                          "parent_station": parents.get(s["id"], "")})
        n_trips = 0
        for r in spec["routes"]:
            rid = f"{fid}:{r['id']}"
            mode = r.get("mode", "FERRY")
            routes.append({"route_id": rid, "agency_id": fid, "route_short_name": "",
                           "route_long_name": r["name"], "route_type": ROUTE_TYPES[mode],
                           "route_url": src["url"]})
            fare = r.get("fare") or {}
            if fare.get("adult") is not None and fare.get("currency"):
                fare_id = f"{rid}:adult"
                fare_attrs.append({"fare_id": fare_id, "price": f"{float(fare['adult']):.2f}",
                                   "currency_type": fare["currency"], "payment_method": 0, "transfers": 0,
                                   "agency_id": fid})
                fare_rules.append({"fare_id": fare_id, "route_id": rid})
            groups = r.get("trips", [])
            # 날짜를 적은 묶음은 그날 정기 묶음을 대신한다(연말연시·임시 시간표). 그날 정기 운행은 뺀다.
            special = sorted({d for gr in groups for d in service_of(gr.get("days", "daily"), start, end)[2]})
            for g, group in enumerate(groups):
                tail, weekdays, only = service_of(group.get("days", "daily"), start, end)
                service = f"{rid}:{tail}"
                if not only and service not in calendars:
                    for d in special:
                        if start.strftime("%Y%m%d") <= d <= end.strftime("%Y%m%d"):
                            dates_rows.append({"service_id": service, "date": d, "exception_type": 2})
                if only:
                    for d in only:
                        if start.strftime("%Y%m%d") <= d <= end.strftime("%Y%m%d"):
                            dates_rows.append({"service_id": service, "date": d, "exception_type": 1})
                    calendars.setdefault(service, {"service_id": service, "_dates_only": True})
                else:
                    calendars[service] = {"service_id": service, "_days": weekdays,
                                          "start_date": start.strftime("%Y%m%d"), "end_date": end.strftime("%Y%m%d")}
                seq = [stop_ids[x] for x in group["stops"]]
                for k, entry in enumerate(group.get("times", [])):
                    times = parse_times(entry, len(seq))
                    tid = f"{rid}:{g}:{k}"
                    trips.append({"route_id": rid, "service_id": service, "trip_id": tid,
                                  "trip_headsign": next(s["name"] for s in spec["stops"]
                                                        if s["id"] == group["stops"][-1])})
                    for i, (stop, t) in enumerate(zip(seq, times)):
                        stop_times.append({"trip_id": tid, "arrival_time": gtfs_time(t),
                                           "departure_time": gtfs_time(t), "stop_id": stop, "stop_sequence": i + 1})
                    n_trips += 1
        start_all = start if start_all is None else min(start_all, start)
        end_all = end if end_all is None else max(end_all, end)
        report.append(f"ok {fid}: {len(spec['routes'])} routes, {n_trips} trips, {start}..{end}, {src['level']}")
    if not trips:
        raise SystemExit("no trips to write: " + "; ".join(report))
    write_zip(out, agencies, stops, routes, trips, stop_times, calendars, dates_rows, fare_attrs, fare_rules,
              start_all, end_all)
    return report


def write_zip(out, agencies, stops, routes, trips, stop_times, calendars, dates_rows, fare_attrs, fare_rules,
              start, end):
    cal_rows = []
    for c in calendars.values():
        if c.get("_dates_only"):
            continue
        row = {"service_id": c["service_id"], "start_date": c["start_date"], "end_date": c["end_date"]}
        for w, col in zip(WEEKDAYS, ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]):
            row[col] = 1 if w in c["_days"] else 0
        cal_rows.append(row)
    files = {
        "agency.txt": agencies,
        "stops.txt": stops,
        "routes.txt": routes,
        "trips.txt": trips,
        "stop_times.txt": stop_times,
        "calendar.txt": cal_rows,
        "calendar_dates.txt": dates_rows,
        "fare_attributes.txt": fare_attrs,
        "fare_rules.txt": fare_rules,
        "feed_info.txt": [{"feed_publisher_name": "shg-trip curated timetables",
                           "feed_publisher_url": "https://github.com/", "feed_lang": "mul",
                           "feed_start_date": start.strftime("%Y%m%d"), "feed_end_date": end.strftime("%Y%m%d"),
                           "feed_version": hashlib.sha1(json.dumps(trips, sort_keys=True).encode()).hexdigest()[:12]}],
    }
    tmp = out + ".tmp"
    with zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as z:
        for name, rows in files.items():
            if not rows:
                continue
            buf = io.StringIO()
            w = csv.DictWriter(buf, fieldnames=list(rows[0].keys()), lineterminator="\n")
            w.writeheader()
            w.writerows(rows)
            # 고정 시각으로 써서 같은 입력이면 같은 파일(같은 해시)이 나오게 한다.
            info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, buf.getvalue())
    os.replace(tmp, out)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("src")
    p.add_argument("out")
    p.add_argument("--country")
    p.add_argument("--today")
    a = p.parse_args()
    today = datetime.datetime.strptime(a.today, "%Y%m%d").date() if a.today else None
    for line in build(a.src, a.out, a.country, today):
        print(line)


if __name__ == "__main__":
    sys.exit(main())
