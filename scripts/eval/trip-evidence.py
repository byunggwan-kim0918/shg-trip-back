#!/usr/bin/env python3
"""Summarize the evidence in saved trip replays without changing the frozen score."""

import argparse
import json
import math
from collections import Counter
from pathlib import Path


def percentile(values, p):
    ordered = sorted(values)
    return ordered[math.ceil(len(ordered) * p) - 1] if ordered else None


def leg_evidence(step):
    route = step.get("route") or {}
    status = route.get("status")
    if status != "FOUND":
        return status or "DISTANCE_ESTIMATE"
    confidence = route.get("confidence")
    basis = route.get("basis")
    if confidence in (None, "ESTIMATED", "UNAVAILABLE"):
        return "UNCONFIRMED_" + (basis or "FOUND")
    return basis or "FOUND"


def meal_evidence(violation):
    evidence = violation.get("evidence") or []
    tags = {"lateMeal": "LATE_MEAL", "park": "PARK_MEAL_UNPLANNED", "transfer": "TRANSFER_MEAL_UNPLANNED"}
    return tags.get(evidence[0], "NO_QUALIFYING_MEAL") if evidence else "NO_QUALIFYING_MEAL"


def summarize(rows):
    violations = Counter()
    meals = Counter()
    routes = Counter()
    unknown = Counter()
    review = []
    for row in rows:
        for violation in row.get("violations", []):
            severity = violation["severity"]
            rule = violation["rule"]
            violations[severity] += 1
            if rule in ("LUNCH_MISSING", "DINNER_MISSING"):
                meals[f"{rule}:{meal_evidence(violation)}"] += 1
            if severity == "HARD" or rule in ("LUNCH_MISSING", "DINNER_MISSING", "WANT_NO_SLOT", "WANT_NOT_FOUND"):
                review.append(dict(id=row["id"], **violation))
        for step in row.get("steps", []):
            if step.get("placeCostBasis") == "UNKNOWN":
                unknown["PLACE_COST"] += 1
            if step.get("mode"):
                routes[leg_evidence(step)] += 1
                if step.get("cost") is None:
                    unknown["TRANSPORT_COST"] += 1
        for omission in row.get("omissions", []):
            review.append(dict(id=row["id"], omission=omission))
    timings = [row["ms"] for row in rows if "ms" in row]
    return {"trips": len(rows), "build_ms": {"p50": percentile(timings, .5), "p95": percentile(timings, .95)},
            "violations_by_severity": violations, "meal_evidence": meals, "route_evidence": routes,
            "unknown_costs": unknown, "needs_traveler_review": review}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("replays", type=Path, nargs="+", help="Replay directories or their JSONL files")
    result = {}
    for path in parser.parse_args().replays:
        source = path / "draft-itineraries.jsonl" if path.is_dir() else path
        with source.open(encoding="utf-8") as records:
            result[str(path)] = summarize([json.loads(line) for line in records if line.strip()])
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
