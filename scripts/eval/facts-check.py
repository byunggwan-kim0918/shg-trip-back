#!/usr/bin/env python3
"""장소 사실(place_fact_claims) 기준으로 재생 일정(draft-itineraries.jsonl)을 채점한다.

같은 DB 스냅샷의 사실로 두 실행을 판정해 개선 전후를 견준다. 생성기 판정 규칙과 같은 출처 수준을 쓴다
(PlaceFactsReader·VisitFactsParser): OFFICIAL > TOURISM > OPEN_DATA > REFERENCE > LISTING, 앞의 셋이고 낡지 않으면 확인값.

사용: facts-check.py --db trip_p5_kr build/eval-p5/base-kr build/eval-p5/new-kr
"""
import argparse
import datetime as dt
import json
import subprocess
import sys
from collections import Counter

RANK = {"OFFICIAL": 6, "TOURISM": 5, "OPEN_DATA": 4, "REFERENCE": 3, "LISTING": 2, "ENRICHED": 1}
PLACES_SOURCE = {"site": "OFFICIAL", "official": "OFFICIAL", "tourism": "TOURISM", "reference": "REFERENCE",
                 "listing": "LISTING"}
CONFIRMED_RANK = 4
DAYS = {"mon": 0, "tue": 1, "wed": 2, "thu": 3, "fri": 4, "sat": 5, "sun": 6}
# DayTiming.OPEN_SPACES와 같은 목록. 입장료가 없는 야외 장소다.
OPEN_SPACES = ["beach", "park", "plaza", "street", "bridge", "scenic lookout", "mountain", "trail", "lake", "river",
               "island", "neighborhood", "harbor", "canal"]


# PlaceCategoryConstants의 street·market 세부 유형 키워드(이름에서 찾는 것만). 입장료가 없는 곳이다.
STREET_OR_MARKET = ["골목", "먹자", "거리", "리단길", "street", "alley", "通り", "横丁", "老街", "步行街",
                    "시장", "장터", "market", "bazaar", "市場", "商店街", "市场", "夜市"]


def psql(db, sql):
    out = subprocess.run(["docker", "exec", "-i", "shg-trip-postgres", "psql", "-U", "weShg", "-d", db, "-At", "-c", sql],
                         capture_output=True, text=True, check=True).stdout
    return [line for line in out.splitlines() if line]


def load_runs(path):
    with open(f"{path}/draft-itineraries.jsonl", encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def facts_for(db, ids):
    if not ids:
        return {}
    id_list = ",".join(str(i) for i in ids)
    rows = psql(db, f"""
        select json_build_object('id', place_id, 'field', field, 'value', value, 'kind', source_kind)::text
        from place_fact_claims
        where place_id in ({id_list}) and superseded_at is null and source_kind <> 'MODEL'
          and source_ref not like '%hotpepper.jp%'
          and field in ('admission_fee','last_entry','closed_days','menu','price_range','opening_hours')
        union all
        select json_build_object('id', id, 'field', 'places', 'value',
               json_build_object('fee', coalesce(admission_fee, admission_fee_local), 'source', admission_fee_source,
                                 'officialText', coalesce(attributes -> 'official' ->> 'usefee',
                                                          attributes -> 'official' ->> 'usefeeleports')),
               'kind', category)::text
        from places where id in ({id_list})""")
    by_place = {}
    for r in rows:
        d = json.loads(r)
        by_place.setdefault(d["id"], []).append(d)
    return by_place


def fact_of(claim):
    """VisitFactsParser.factOf와 같게 표기가 아니라 쓰는 값으로 견준다."""
    v = claim["value"]
    if claim["field"] == "admission_fee":
        return 0 if v.get("free") else (v.get("amount"), v.get("currency", "KRW"))
    if claim["field"] == "last_entry":
        return v.get("minute")
    if claim["field"] == "closed_days":
        return (tuple(sorted(v.get("days") or [])), bool(v.get("none")), bool(v.get("irregular")))
    return json.dumps(v, sort_keys=True)


def same_fact(a, b):
    return fact_of(a) == fact_of(b)


def status_of(claim, claims=()):
    """VisitFactsParser와 같은 판정: 공식급 출처의 낡지 않은 값이고 같은 수준 출처끼리 엇갈리지 않아야 확인값이다."""
    v = claim["value"]
    doubtful = v.get("stale") or v.get("partial") or v.get("seasonal")
    conflicting = any(c is not claim and c["field"] == claim["field"] and RANK.get(c["kind"], 0) == RANK.get(claim["kind"], 0)
                      and not same_fact(c, claim) for c in claims)
    return "CONFIRMED" if RANK.get(claim["kind"], 0) >= CONFIRMED_RANK and not doubtful and not conflicting else "ESTIMATED"


def earliest_opening(claims):
    opens = [r[0] for c in claims if c["field"] == "opening_hours" and not c["value"].get("stale")
             for ranges in (c["value"].get("days") or {}).values() for r in ranges if r]
    return min(opens) if opens else None


def confirmed_last_entry(claims):
    opens = earliest_opening(claims)
    ok = [c for c in claims if c["field"] == "last_entry" and isinstance(c["value"].get("minute"), int)
          and (c["value"]["minute"] > opens + 60 if opens is not None else c["value"]["minute"] >= 720)]
    chosen = max(ok, key=lambda c: RANK.get(c["kind"], 0), default=None)
    return chosen["value"]["minute"] if chosen and status_of(chosen, claims) == "CONFIRMED" else None


def best(claims, field):
    cs = [c for c in claims if c["field"] == field and RANK.get(c["kind"], 0) > 0]
    return max(cs, key=lambda c: RANK[c["kind"]]) if cs else None


def official_text_matches(text, fee):
    """OfficialHoursParser.admissionFee의 근사: 무료만 적힌 원문은 0원, 금액이 적힌 원문은 그 금액."""
    if not text:
        return False
    if fee == 0:
        import re
        return "무료" in text and not re.search(r"\d[\d,]*\s*원", text)
    return f"{fee:,}" in text or str(fee) in text


def places_claim(claims):
    """PlaceFactsReader가 places 입장료를 출처 수준을 붙인 가상 사실로 경쟁시키는 것과 같게 만든다."""
    places = next((c for c in claims if c["field"] == "places"), None)
    if not places or places["value"]["fee"] is None:
        return None
    v = places["value"]
    kind = PLACES_SOURCE.get(v["source"] or "")
    if kind is None:
        kind = "TOURISM" if official_text_matches(v.get("officialText"), v["fee"]) else "ENRICHED"
    return {"id": places["id"], "field": "admission_fee", "kind": kind,
            "value": {"free": v["fee"] == 0, "amount": v["fee"]}}


def fee_status(claims, name, category):
    pseudo = places_claim(claims)
    fees = [c for c in claims + ([pseudo] if pseudo else []) if c["field"] == "admission_fee"
            and (c["value"].get("free") or (c["value"].get("amount") or 0) > 0)
            and not (c["kind"] == "ENRICHED" and c["value"].get("free"))]
    claim = best(fees, "admission_fee")
    if claim:
        return status_of(claim, fees)
    lower = (category or "").lower()
    if any(s in lower for s in OPEN_SPACES) or "beach" in lower or (name or "").endswith(("해수욕장", "해변")):
        return "OPEN_SPACE"
    if any(k in (name or "").lower() for k in STREET_OR_MARKET):
        return "OPEN_SPACE"
    return "UNKNOWN"


KO_DAY = ["월", "화", "수", "목", "금", "토", "일"]


def opens_after(hours, day, last_entry):
    """'월요일: 17:30 ~ 21:00' 형식에서 그날 모든 영업 시작이 마지막 입장 이후인지."""
    if not hours:
        return False
    import re
    m = re.search(KO_DAY[day.weekday()] + r"요일:\s*([^,]*)", hours)
    if not m:
        return False
    starts = [int(h) * 60 + int(mm) for h, mm in re.findall(r"(\d{1,2}):(\d{2})\s*~", m.group(1))]
    return bool(starts) and all(st >= last_entry for st in starts)


def minutes(hhmm):
    h, m = hhmm.split(":")
    return int(h) * 60 + int(m)


def score(runs, facts):
    c = Counter()
    for run in runs:
        req = run.get("request") or {}
        start = dt.date.fromisoformat(req["startDate"]) if req.get("startDate") else None
        violations = run.get("violations") or []
        hard = [v for v in violations if v.get("severity") == "HARD"]
        c["itineraries"] += 1
        c["hard_itineraries"] += 1 if hard else 0
        c["hard"] += len(hard)
        c["soft"] += len(violations) - len(hard)
        intent = run.get("intent") or {}
        c["wants"] += intent.get("wants", 0)
        c["wants_met"] += intent.get("wantsMet", 0)
        for s in run.get("steps") or []:
            pid, role = s.get("placeId"), s.get("role")
            claims = facts.get(pid, [])
            cost = s.get("placeCost")
            c["steps"] += 1
            if cost is None:
                c["place_cost_unknown_steps"] += 1
            else:
                c["place_cost_won"] += cost
            if s.get("placeCostBasis"):
                c[f"basis_{s['placeCostBasis']}"] += 1
            if role == "SIGHT":
                c["sights"] += 1
                st = fee_status(claims, s.get("name"), s.get("category"))
                c[f"sight_fee_{st}"] += 1
                if st == "UNKNOWN" and cost == 0:
                    c["sight_unknown_fee_counted_free"] += 1
            if role == "MEAL":
                c["meals"] += 1
                if best(claims, "menu") or best(claims, "price_range"):
                    c["meals_with_price_facts"] += 1
            le = confirmed_last_entry(claims)
            if le is not None and start and opens_after(s.get("openingHours"), start + dt.timedelta(days=s["day"] - 1), le):
                le = None  # DayTiming.lastEntryOn: 그날 영업이 마지막 입장보다 늦게 시작하면 두 사실이 모순이라 쓰지 않는다
            if le is not None and role not in ("LODGING", "TRANSIT") and s.get("start"):
                c["steps_with_last_entry"] += 1
                if minutes(s["start"]) > le:
                    c["last_entry_violations"] += 1
            cd = best(claims, "closed_days")
            if cd and start and role not in ("LODGING", "TRANSIT") and status_of(cd, claims) == "CONFIRMED":
                day = start + dt.timedelta(days=s["day"] - 1)
                closed = {DAYS[d] for d in cd["value"].get("days", []) if d in DAYS}
                if day.weekday() in closed:
                    c["confirmed_closed_day_visits"] += 1
    return c


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("runs", nargs="+")
    args = ap.parse_args()
    loaded = {r: load_runs(r) for r in args.runs}
    ids = {s["placeId"] for runs in loaded.values() for run in runs for s in run.get("steps") or [] if s.get("placeId")}
    facts = facts_for(args.db, sorted(ids))
    scored = {r: score(runs, facts) for r, runs in loaded.items()}
    keys = sorted({k for c in scored.values() for k in c})
    width = max(len(k) for k in keys)
    print(f"{'metric':<{width}}  " + "  ".join(f"{r.split('/')[-1]:>12}" for r in args.runs))
    for k in keys:
        print(f"{k:<{width}}  " + "  ".join(f"{scored[r][k]:>12}" for r in args.runs))


if __name__ == "__main__":
    sys.exit(main())
