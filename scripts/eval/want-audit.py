#!/usr/bin/env python3
"""재생 일정의 요구(장소·음식)를 하나씩 판정하고, 빠진 요구는 원인별로 나눈다.

초안 이름과 후보를 진단한다. 위반이 없거나 이름이 비슷해도 음식 제공·장소 동일성의 근거가 되지 않는다.
과거 기록에 actualViolations가 없으면 독립 기대 조건 평가를 생성기 판정으로 대체하지 않는다.

빠진 요구의 원인
  data_gap        같은 나라 DB에 그 이름(또는 음식이 이름·메뉴·태그)에 든 장소가 없다
  region_gap      DB에는 있지만 여행 지역 밖이다
  time_infeasible 생성기가 넣을 시간이 없다고 판정했다(REQUIRED_NO_SLOT·WANT_NO_SLOT·출발 허브 시간 부족)
  generator_miss  여행 지역 DB에 있는데 일정에 없다

사용: want-audit.py --db trip_p5_jp --drafts ../eval-records/jp15/rec build/eval-p5/new10-jp [--list]
"""
import argparse
import json
import os
import re
import subprocess
import sys
import unicodedata
from collections import Counter


def psql(db, sql, *params):
    out = subprocess.run(["docker", "exec", "-i", "shg-trip-postgres", "psql", "-U", "weShg", "-d", db, "-At",
                          "-v", "ON_ERROR_STOP=1"] + sum([["-v", f"p{i}={p}"] for i, p in enumerate(params)], [])
                         + ["-c", sql], capture_output=True, text=True, check=True).stdout
    return [line for line in out.splitlines() if line]


def key(s):
    s = unicodedata.normalize("NFKC", s or "").lower()
    return re.sub(r"[\s·・()\[\]（）'\"\-_.,/]", "", s)


def sql_literal(s):
    return "'" + s.replace("'", "''") + "'"


def find_rows(db, country, names, food=False):
    """이름 키가 든 활성 장소의 지역 목록. 음식이면 메뉴·태그·업종도 본다."""
    keys = [k for k in {key(n) for n in names if n} if len(k) >= 2]
    if not keys:
        return []
    likes = " OR ".join(f"place_name_key(name) LIKE {sql_literal('%' + k + '%')} "
                        f"OR place_name_key(coalesce(name_ko,'')) LIKE {sql_literal('%' + k + '%')}" for k in keys)
    if food:
        likes += " OR " + " OR ".join(f"lower(coalesce(cuisine,'')) LIKE {sql_literal('%' + k + '%')} "
                                      f"OR lower(coalesce(array_to_string(tags, ' '),'')) LIKE {sql_literal('%' + k + '%')}"
                                      for k in keys)
    rows = psql(db, f"select distinct region from places where active and merged_into_id is null "
                    f"and country = {sql_literal(country)} and ({likes}) limit 50")
    return rows


def load(path):
    with open(os.path.join(path, "draft-itineraries.jsonl"), encoding="utf-8") as f:
        return {r["id"]: r for r in (json.loads(line) for line in f if line.strip())}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--drafts", required=True)
    ap.add_argument("--list", action="store_true")
    ap.add_argument("run")
    args = ap.parse_args()
    runs = load(args.run)
    ids = {s["placeId"] for r in runs.values() for s in r.get("steps") or [] if s.get("placeId")}
    names = {}
    if any(type(i) is not int or i <= 0 for i in ids):
        raise ValueError("재생 장소 ID 형식 오류")
    if ids:
        for line in psql(args.db, "select json_build_object('id', id, 'n', name, 'k', name_ko, 'r', region, 'c', country)::text "
                                  "from places where id in (" + ",".join(map(str, ids)) + ")"):
            d = json.loads(line)
            names[d["id"]] = d
    tally = Counter()
    rows = []
    for rid, run in sorted(runs.items()):
        draft_path = os.path.join(args.drafts, rid + ".json")
        if not os.path.exists(draft_path):
            continue
        with open(draft_path, encoding="utf-8") as f:
            plan = json.load(f).get("plan") or {}
        violations = run.get("actualViolations") or []
        missing = {}
        for v in violations:
            if v.get("rule", "").startswith(("WANT_", "REQUIRED_")):
                for e in v.get("evidence") or []:
                    missing[key(e)] = v["rule"]
        departure_drops = {key(o.get("name")) for o in run.get("omissions") or [] if o.get("cause") == "DEPARTURE"}
        step_keys = [key(x) for s in run.get("steps") or [] if s.get("placeId") in names
                     for x in (names[s["placeId"]]["n"], names[s["placeId"]]["k"]) if x]
        regions = {names[s["placeId"]]["r"] for s in run.get("steps") or [] if s.get("placeId") in names}
        country = next((names[s["placeId"]]["c"] for s in run.get("steps") or [] if s.get("placeId") in names), None)
        for w in plan.get("wants") or []:
            if w.get("kind") not in ("place", "food", "activity"):
                continue
            text = w.get("text") or ""
            food = w.get("kind") == "food"
            rule = missing.get(key(text))
            wanted_names = (w.get("satisfy") or []) + [w.get("place"), w.get("food")] + (w.get("food_aliases") or [])
            by_name = not food and any(len(k) >= 2 and (k in s or s in k) for k in map(key, filter(None, wanted_names))
                                       for s in step_keys)
            if rule is None:
                status = "name_only" if by_name else "unverified"
            elif rule in ("REQUIRED_NO_SLOT", "WANT_NO_SLOT", "WANT_TIME") or key(w.get("place")) in departure_drops:
                status = "time_infeasible"
            elif not country or not any(wanted_names):
                status = "unverified"
            else:
                found = find_rows(args.db, country, wanted_names, food)
                status = "data_gap" if not found else ("generator_miss" if set(found) & regions else "region_gap")
            tally[(w["kind"], status)] += 1
            rows.append((rid, w["kind"], text, status, rule or ""))
    print(f"{'kind':<9}{'status':<17}count")
    for (kind, status), n in sorted(tally.items()):
        print(f"{kind:<9}{status:<17}{n}")
    if args.list:
        for r in rows:
            print("  ", *r)


if __name__ == "__main__":
    sys.exit(main())
