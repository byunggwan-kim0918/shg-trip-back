"""
기록 재생 결과(draft-itineraries.jsonl) 둘을 견준다: 스텝 영업시간 확보율(역할별), 영업시간 미확인·영업시간 위반·HARD 수,
입장료가 있는 관광 스텝. --ids-out을 주면 재생 일정이 쓴 장소 id를 적는다(웹 수집 대상).

실행: python3 bench/web_eval.py build/eval/kr-base build/eval/kr-after [--ids-out build/web/kr-itinerary-ids.txt]
"""
import argparse
import json
import os
from collections import Counter

HOURS_RULES = ("OUTSIDE_HOURS", "CLOSED_DAY", "HOURS", "CLOSED")
VISIT_ROLES = ("SIGHT", "ACTIVITY", "MARKET", "SHOPPING")


def load(folder):
    with open(os.path.join(folder, "draft-itineraries.jsonl"), encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def summarize(rows):
    c = Counter()
    for r in rows:
        c["itineraries"] += 1
        for s in r.get("steps", []):
            role = s.get("role") or "?"
            if not s.get("placeId"):
                continue
            c["steps"] += 1
            c[f"steps.{role}"] += 1
            if s.get("openingHours"):
                c["steps.hours"] += 1
                c[f"steps.{role}.hours"] += 1
            if role in VISIT_ROLES and s.get("placeCost"):
                c["visit_steps.cost"] += 1
        for v in r.get("violations", []):
            c[f"violation.{v['severity']}"] += 1
            if v["rule"] == "HOURS_UNKNOWN":
                c["hours_unknown"] += 1
            if any(k in v["rule"] for k in HOURS_RULES):
                c[f"hours_violation.{v['severity']}"] += 1
            if v["severity"] == "HARD":
                c[f"hard.{v['rule']}"] += 1
        if any(v["severity"] == "HARD" for v in r.get("violations", [])):
            c["itineraries_with_hard"] += 1
    return c


def ids(rows):
    return sorted({s["placeId"] for r in rows for s in r.get("steps", []) if s.get("placeId")})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("folders", nargs="+")
    parser.add_argument("--ids-out")
    args = parser.parse_args()
    summaries = [summarize(load(f)) for f in args.folders]
    keys = sorted(set().union(*summaries))
    print("\t".join(["metric"] + [os.path.basename(f.rstrip("/")) for f in args.folders]))
    for k in keys:
        print("\t".join([k] + [str(s.get(k, 0)) for s in summaries]))
    if args.ids_out:
        with open(args.ids_out, "w", encoding="utf-8") as f:
            f.write("\n".join(map(str, ids(load(args.folders[0])))) + "\n")


if __name__ == "__main__":
    main()
