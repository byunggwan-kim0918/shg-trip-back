#!/usr/bin/env python3
"""재생 일정(draft-itineraries.jsonl)을 여행자 기준으로 센다. 생성기의 ItineraryRules와 따로 둔 고정 채점이라
생성기 판정 규칙을 바꿔도 개선 전후를 같은 기준으로 견줄 수 있다.

사용: replay-traveler.py --db trip_p5_kr --drafts ../eval-records/b43/r10 build/eval-p5/base-kr build/eval-p5/new-kr
      [--diff 지표]  두 실행에서 그 지표 값이 다른 일정 id를 보인다.

지표(일정 전체 합)
  night_no_lodging    마지막 날이 아닌 날이 숙소로 끝나지 않는다.
  late_lodging        숙소 도착이 22:00 이후다.
  lunch_missing       12:00 전 시작한 스텝과 14:00 넘어 끝나는 스텝이 있는 날에 11:00~14:30 시작 식사가 없다.
  dinner_missing      18:00 전 시작한 스텝과 19:30 넘어 끝나는 스텝이 있는 날에 17:00~21:00 시작 식사가 없다.
  idle_over_120       같은 날 앞 스텝 끝에서 다음 스텝 이동 출발까지 120분 넘게 빈다(숙소 직전 제외).
  leg_over_90         한 번 이동이 90분을 넘는다.
  move_day_over_180   하루 이동 합이 180분을 넘는다.
  early_finish        첫날·마지막 날이 아닌 날의 마지막 볼일(숙소 제외)이 17:00 전에 끝난다.
  empty_day           첫날·마지막 날이 아닌 날에 볼거리(관광·체험·시장·쇼핑)가 없다.
  closed_visit        영업시간 글이 그 요일을 휴무로 적은 곳에 간다.
  outside_hours       영업시간 글의 그날 영업 구간 밖에 머문다(15분 허용).
  duplicate_place     같은 장소를 여행 중 두 번 넣는다(숙소·이동 제외).
  draft_name_hits     초안과 방문 이름의 유사도 진단. 사용자 요구 충족으로 집계하지 않는다.
  expected_id_hits    사전 기대 장소 ID와 명시된 일차·시각이 한 방문에서 일치한다. 메뉴·활동 증빙은 별도다.
  unknown_place_cost  장소 비용을 모르는 스텝.
  transport_won       이동 비용 합(원).
"""
import argparse
import datetime as dt
import json
import os
import re
import subprocess
import sys
import unicodedata
from collections import Counter

KO_DAY = ["월", "화", "수", "목", "금", "토", "일"]
VISIT_ROLES = {"SIGHT", "ACTIVITY", "MARKET", "SHOPPING"}
NOT_VISIT = {"LODGING", "TRANSIT"}


def psql(db, sql):
    out = subprocess.run(["docker", "exec", "-i", "shg-trip-postgres", "psql", "-U", "weShg", "-d", db, "-At", "-c", sql],
                         capture_output=True, text=True, check=True).stdout
    return [line for line in out.splitlines() if line]


def minutes(hhmm):
    h, m = hhmm.split(":")
    return int(h) * 60 + int(m)


def norm(s):
    s = unicodedata.normalize("NFKC", s or "").lower()
    return re.sub(r"[\s·・()\[\]（）'\"-]", "", s)


def ranges_on(hours, weekday):
    """'월요일: 09:00 ~ 18:00, 화요일: 휴무' 형식에서 그 요일 구간. 휴무면 'closed', 모르면 None."""
    if not hours:
        return None
    m = re.search(KO_DAY[weekday] + r"요일:\s*([^,]*(?:,\s*\d{1,2}:\d{2}\s*~\s*\d{1,2}:\d{2})*)", hours)
    if not m:
        return None
    text = m.group(1)
    if "휴무" in text:
        return "closed"
    out = []
    for a, b in re.findall(r"(\d{1,2}:\d{2})\s*~\s*(\d{1,2}:\d{2})", text):
        s, e = minutes(a), minutes(b)
        out.append((s, e if e > s else e + 1440))
    return out or None


def load_runs(path):
    with open(os.path.join(path, "draft-itineraries.jsonl"), encoding="utf-8") as f:
        return {r["id"]: r for r in (json.loads(line) for line in f if line.strip())}


def load_wants(drafts):
    wants = {}
    for name in os.listdir(drafts):
        if not name.endswith(".json"):
            continue
        with open(os.path.join(drafts, name), encoding="utf-8") as f:
            d = json.load(f)
        plan = d.get("plan") or {}
        wants[d["id"]] = [w for w in plan.get("wants") or [] if w.get("kind") == "place"]
    return wants


def names_for(db, ids):
    if not ids:
        return {}
    rows = psql(db, "select json_build_object('id', id, 'name', name, 'ko', name_ko)::text from places where id in ("
                + ",".join(str(i) for i in ids) + ")")
    return {d["id"]: [d["name"], d["ko"]] for d in (json.loads(r) for r in rows)}


def draft_name_hit(want, step_names):
    keys = [norm(s) for s in (want.get("satisfy") or []) + [want.get("place")] if s]
    keys = [k for k in keys if len(k) >= 2]
    return any(k in n or (len(n) >= 2 and n in k) for k in keys for n in step_names)


def expected_identity_hits(expect, steps):
    required = (expect or {}).get("required") or []
    if isinstance(required, dict):
        required = [required]
    result = Counter()
    for want in required:
        ids = want.get("placeIds", [])
        if type(ids) is int:
            ids = [ids]
        if ids == []:
            continue
        if not isinstance(ids, list) or any(type(i) is not int or not 0 < i < 2**63 for i in ids):
            raise ValueError("기대 장소 ID 형식 오류")
        result["expected_ids"] += 1
        result["expected_id_hits"] += any(
            s.get("placeId") in ids and s.get("role") not in NOT_VISIT
            and ("day" not in want or s.get("day") == want["day"])
            and ("time" not in want or s.get("start") == want["time"])
            for s in steps)
    return result


def score_one(run, wants, names):
    c = Counter()
    req = run.get("request") or {}
    start = dt.date.fromisoformat(req["startDate"])
    n_days = (dt.date.fromisoformat(req["endDate"]) - start).days + 1
    steps = run.get("steps") or []
    by_day = {d: [s for s in steps if s["day"] == d] for d in range(1, n_days + 1)}
    for d, day in by_day.items():
        if not day:
            if 1 < d < n_days:
                c["empty_day"] += 1
            if d < n_days:
                c["night_no_lodging"] += 1
            continue
        if d < n_days and day[-1].get("role") != "LODGING":
            c["night_no_lodging"] += 1
        for s in day:
            if s.get("role") == "LODGING" and minutes(s["start"]) >= 22 * 60:
                c["late_lodging"] += 1
        starts = [minutes(s["start"]) for s in day]
        ends = [minutes(s["end"]) for s in day]
        meals = [minutes(s["start"]) for s in day if s.get("role") == "MEAL"]
        if min(starts) <= 12 * 60 and max(ends) >= 14 * 60 and not any(660 <= m <= 870 for m in meals):
            c["lunch_missing"] += 1
        if min(starts) <= 18 * 60 and max(ends) >= 19 * 60 + 30 and not any(1020 <= m <= 1260 for m in meals):
            c["dinner_missing"] += 1
        move = 0
        for prev, cur in zip(day, day[1:]):
            leg = cur.get("minutes") or 0
            idle = minutes(cur["start"]) - minutes(prev["end"]) - leg
            if idle > 120 and cur.get("role") != "LODGING":
                c["idle_over_120"] += 1
        for s in day:
            leg = s.get("minutes") or 0
            move += leg
            if leg > 90:
                c["leg_over_90"] += 1
            c["transport_won"] += s.get("cost") or 0
        if move > 180:
            c["move_day_over_180"] += 1
        if 1 < d < n_days:
            visits = [s for s in day if s.get("role") not in NOT_VISIT]
            if visits and minutes(visits[-1]["end"]) < 17 * 60:
                c["early_finish"] += 1
            if not any(s.get("role") in VISIT_ROLES for s in day):
                c["empty_day"] += 1
        weekday = (start + dt.timedelta(days=d - 1)).weekday()
        for s in day:
            if s.get("role") in NOT_VISIT:
                continue
            r = ranges_on(s.get("openingHours"), weekday)
            if r == "closed":
                c["closed_visit"] += 1
            elif r:
                a, b = minutes(s["start"]), minutes(s["end"])
                if not any(lo - 15 <= a and b <= hi + 15 for lo, hi in r):
                    c["outside_hours"] += 1
    seen = Counter(s["placeId"] for s in steps if s.get("placeId") and s.get("role") not in NOT_VISIT)
    c["duplicate_place"] += sum(n - 1 for n in seen.values() if n > 1)
    c["unknown_place_cost"] += sum(1 for s in steps if s.get("placeCost") is None and s.get("role") != "TRANSIT")
    step_names = [norm(n) for s in steps if s.get("placeId") for n in names.get(s["placeId"], [s.get("name")]) if n]
    step_names += [norm(s.get("name")) for s in steps if s.get("name")]
    for w in wants:
        c["draft_places"] += 1
        c["draft_name_hits"] += draft_name_hit(w, step_names)
    expect = run.get("expect") or {}
    required = expect.get("required")
    if required is not None:
        items = required if isinstance(required, list) else [required]
        if any(not isinstance(w, dict) or not isinstance(w.get("text"), str) or not w["text"].strip()
               for w in items):
            raise ValueError("기대 조건의 원문 누락")
    c.update(expected_identity_hits(expect, steps))
    if required is None:
        c["requirements_unverified"] += 1
    elif required == []:
        c["explicit_no_requirements"] += 1
    for step in steps[1:]:
        status = (step.get("route") or {}).get("status")
        c["route_" + (status or "MISSING")] += 1
    intent = run.get("intent") or {}
    c["gen_wants"] += intent.get("wants", 0)
    c["gen_wants_met"] += intent.get("wantsMet", 0)
    if "actualViolations" in run:
        actual = run["actualViolations"]
        c["gen_hard_itineraries"] += any(v.get("severity") == "HARD" for v in actual)
        c["gen_soft"] += sum(v.get("severity") == "SOFT" for v in actual)
    else:
        c["gen_verdict_missing"] += 1
    # 명시한 다른 축의 평가는 유지하되 null만 있는 기대를 검증 건수로 세지 않는다.
    if any(value is not None for value in expect.values()) and "violations" in run:
        c["fixed_expectations"] += 1
        c["eval_hard_itineraries"] += any(v.get("severity") == "HARD" for v in run["violations"])
    c["ms"] += run.get("ms") or 0
    c["itineraries"] += 1
    return c


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--drafts", required=True)
    ap.add_argument("--diff")
    ap.add_argument("runs", nargs="+")
    args = ap.parse_args()
    wants = load_wants(args.drafts)
    loaded = {r: load_runs(r) for r in args.runs}
    ids = {s["placeId"] for runs in loaded.values() for run in runs.values() for s in run.get("steps") or []
           if s.get("placeId")}
    if any(type(i) is not int or i <= 0 for i in ids):
        raise ValueError("재생 장소 ID 형식 오류")
    names = names_for(args.db, sorted(ids))
    per = {r: {i: score_one(run, wants.get(i, []), names) for i, run in runs.items()} for r, runs in loaded.items()}
    totals = {r: sum(per[r].values(), Counter()) for r in args.runs}
    keys = sorted({k for c in totals.values() for k in c})
    width = max(len(k) for k in keys)
    print(f"{'metric':<{width}}  " + "  ".join(f"{os.path.basename(r.rstrip('/')):>12}" for r in args.runs))
    for k in keys:
        print(f"{k:<{width}}  " + "  ".join(f"{totals[r][k]:>12}" for r in args.runs))
    if args.diff and len(args.runs) >= 2:
        a, b = args.runs[0], args.runs[-1]
        for i in sorted(set(per[a]) & set(per[b])):
            va, vb = per[a][i][args.diff], per[b][i][args.diff]
            if va != vb:
                print(f"{i}: {va} -> {vb}")


if __name__ == "__main__":
    sys.exit(main())
