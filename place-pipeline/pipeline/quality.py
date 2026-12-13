"""Bounded, read-only place quality review for the existing collection metrics command."""
from __future__ import annotations

from collections import Counter, defaultdict
import json
from pathlib import Path

SIGHT = {"SIGHT", "ACTIVITY", "MARKET"}
FOOD = {"MEAL", "CAFE", "BAR"}
TRUSTED = {"OFFICIAL", "TOURISM", "OPEN_DATA"}
REGULAR_HOURS = {"official", "site", "tourism"}
SNACK_CATEGORIES = ("Bakery", "Dessert Shop", "Snack Place", "Ice Cream Shop")
FIELDS = ("listing_status", "closure_period", "access_requirements", "opening_hours", "closed_days", "last_entry", "dated_hours", "seasonal_hours",
          "facility_hours", "visit_duration", "admission_fee", "accessibility", "menu", "meal_service",
          "lodging_type", "check_in", "reservation", "administrative_area", "venue_membership", "venue_identity")
_SCOPE = """
    WITH review AS (
        SELECT p.*, EXISTS(SELECT 1 FROM itinerary_steps s WHERE s.place_id=p.id) AS used
        FROM places p WHERE p.country=%(country)s AND (p.active OR %(explicit)s)
          AND (NOT %(explicit)s OR p.id=ANY(%(ids)s))
        ORDER BY (p.id=ANY(%(ids)s)) DESC, used DESC, p.last_candidate_at DESC NULLS LAST,
                 p.wikidata_sitelinks DESC NULLS LAST, p.id
        LIMIT %(limit)s
    )
    SELECT p.id,p.name,p.region,p.category,p.place_role,p.active,p.merged_into_id,p.merge_relation,
           p.opening_hours_source,p.opening_hours,p.admission_fee_source,
           coalesce(p.admission_fee_local,p.admission_fee) AS applied_fee,p.wikidata_id,p.used,
           p.wikidata_matched_at IS NOT NULL AS wikidata_checked,p.embedding IS NOT NULL AS embedded,
           p.enriched_at IS NOT NULL AS enriched, p.fsq_place_id, p.tourapi_content_id, sources.refs, facts.claims,
           pairs.ids AS pair_reviews
    FROM review p
    CROSS JOIN LATERAL (
        SELECT coalesce(array_agg(source||':'||source_record_id ORDER BY source,source_record_id),ARRAY[]::text[]) AS refs
        FROM place_source_refs s WHERE s.place_id=p.id
    ) sources
    CROSS JOIN LATERAL (
        SELECT coalesce(jsonb_agg(jsonb_build_object('field',c.field,'value',c.value,
                 'source_kind',c.source_kind,'source_ref',c.source_ref,'rejected',EXISTS (
                     SELECT 1 FROM place_web_sources ws JOIN web_pages w ON w.id=ws.page_id
                     WHERE ws.place_id=p.id AND ws.status='REJECTED' AND w.url=c.source_ref
                 )) ORDER BY c.field,c.source_ref,c.id),'[]'::jsonb) AS claims
        FROM place_fact_claims c WHERE c.place_id=p.id AND c.superseded_at IS NULL AND c.field=ANY(%(fields)s)
    ) facts
    CROSS JOIN LATERAL (
        SELECT coalesce(jsonb_agg(jsonb_build_array(other,relation,basis)),'[]'::jsonb) AS ids
        FROM (
            SELECT h.other,h.relation,h.basis FROM (
                SELECT high_id AS other,relation,basis,judged_at FROM place_pair_verdicts WHERE low_id=p.id
                UNION ALL
                SELECT low_id AS other,relation,basis,judged_at FROM place_pair_verdicts WHERE high_id=p.id
            ) h JOIN places q ON q.id=h.other AND q.active AND q.merged_into_id IS NULL
            WHERE h.relation<>'DIFFERENT' ORDER BY h.judged_at DESC,h.other LIMIT 6
        ) a
    ) pairs
"""


def replay_ids(paths):
    ids = set()
    for path in paths:
        with Path(path).open(encoding="utf-8") as source:
            for line in source:
                if not line.strip():
                    continue
                replay = json.loads(line)
                ids.update(step["placeId"] for step in replay.get("steps", [])
                           if isinstance(step.get("placeId"), int) and step["placeId"] > 0)
    return sorted(ids)


def _confirmed(claim):
    val = claim["value"]
    return (isinstance(val, dict) and claim["source_kind"] in TRUSTED and not claim.get("rejected")
            and val.get("stale") is not True and val.get("partial") is not True)


def _missing(out, facts, fields):
    out.extend((3, "needs_evidence", field, ()) for field in fields if not facts[field])


def review_place(place, island_regions=()):
    if not place["active"] or place["merged_into_id"] is not None:
        return []
    evidence = defaultdict(list)
    out = []
    for claim in place["claims"]:
        if claim.get("rejected"):
            out.append((0, "facts_from_rejected_page", claim["field"], (claim["source_ref"],)))
        if _confirmed(claim):
            evidence[claim["field"]].append(claim)
    for field in evidence:
        evidence[field].sort(key=lambda claim: claim["source_ref"])
    evidence["menu"] = [c for c in evidence["menu"] if any(
        isinstance(item, dict) and str(item.get("name") or "").strip() for item in c["value"].get("items") or ())]
    evidence["accessibility"] = [c for c in evidence["accessibility"] if any(
        isinstance(feature, dict) and feature.get("feature") and feature.get("scope")
        and feature.get("state") in {"AVAILABLE", "UNAVAILABLE", "CONDITIONAL", "CONFLICTING"}
        for feature in c["value"].get("features") or ())]
    distinct_status = defaultdict(list)
    for claim in evidence["listing_status"]:
        value = claim["value"]
        state = value.get("status")
        if (isinstance(state, str) and value.get("scope") in (None, "", "place", "regular_visit")
                and not value.get("condition") and not value.get("seasonal")
                and value.get("from") is None and value.get("through") is None):
            distinct_status[state.casefold()].append(claim["source_ref"])
    if distinct_status["closed"] or distinct_status["permanently_closed"]:
        opening = distinct_status["open"] + distinct_status["reopened"]
        refs = distinct_status["closed"] + distinct_status["permanently_closed"] + opening
        out.append((0, "operating_status_conflict" if opening else "active_with_closure_evidence",
                    "listing_status", tuple(refs)))
    region_key = (place["region"] or "").strip().casefold()
    for claim in evidence["administrative_area"]:
        value = claim["value"]
        expected = value.get("expected_region")
        different_region = isinstance(expected, str) and expected.strip() and expected.strip().casefold() != region_key
        if different_region or (value.get("mainland") is True and region_key in island_regions):
            out.append((0, "confirmed_region_mismatch", "administrative_area", (claim["source_ref"],)))
    for field in ("closed_days", "last_entry", "check_in", "admission_fee"):
        for refs in _conflicts(field, evidence[field]):
            out.append((1, "conflicting_evidence", field, refs))
    for other, relation, basis in place.get("pair_reviews", ()):
        out.append((1, "relationship_review", "identity", (f"pair:{other}:{relation}:{basis}",)))
    if not place["refs"]:
        reason = "normalized_source_link_missing" if place.get("fsq_place_id") or place.get("tourapi_content_id") else "source_ref_missing"
        out.append((3, reason, "identity", ()))
    role = place["place_role"]
    if not role:
        out.append((2, "canonical_role_missing", "identity", ()))
    if role in SIGHT | FOOD | {"LODGING"}:
        survey = ["accessibility"]
        if role in SIGHT | FOOD:
            applied_hours = place["opening_hours_source"] in REGULAR_HOURS and bool(place["opening_hours"])
            if not evidence["opening_hours"] and not applied_hours:
                scoped = evidence["dated_hours"] + evidence["seasonal_hours"] + evidence["facility_hours"]
                if scoped:
                    out.append((2, "scoped_hours_only", "opening_hours", tuple(claim["source_ref"] for claim in scoped)))
                else:
                    survey.append("opening_hours")
            survey.append("closed_days")
        if role in SIGHT:
            survey.extend(("visit_duration", "last_entry"))
            if place["admission_fee_source"] not in REGULAR_HOURS or place.get("applied_fee") is None:
                survey.append("admission_fee")
        if role in FOOD:
            survey.append("menu")
        if role == "LODGING":
            non_lodging = tuple(c["source_ref"] for c in evidence["lodging_type"]
                                if c["value"].get("scope") == "place" and not c["value"].get("condition")
                                and c["value"].get("overnight_stay") is False)
            if non_lodging:
                out.append((0, "lodging_role_review", "lodging_type", non_lodging))
            survey.extend(("listing_status", "check_in", "lodging_type", "reservation"))
        _missing(out, evidence, survey)
    if role in {"MEAL", "CAFE"}:
        decisions = [c for c in evidence["meal_service"] + evidence["menu"] if "regular_meal" in c["value"]]
        if any(c["value"]["regular_meal"] is (role == "CAFE") for c in decisions):
            out.append((1, "meal_role_review", "meal_service", tuple(c["source_ref"] for c in decisions)))
        elif role == "MEAL" and not decisions and (place["category"] or "").rsplit(" > ", 1)[-1] in SNACK_CATEGORIES:
            out.append((1, "meal_role_review", "meal_service", ()))
    return out


def _conflicts(field, claims):
    groups = defaultdict(lambda: defaultdict(list))
    for claim in claims:
        value = claim["value"]
        if value.get("seasonal") or value.get("irregular"):
            continue
        if field == "admission_fee":
            currency = value.get("currency")
            fact = value.get("amount")
            if not isinstance(currency, str) or not isinstance(fact, (float, int)):
                continue
            scope = [value.get("scope"), value.get("label"), currency]
        elif field == "closed_days":
            days = value.get("days") or []
            if not days and value.get("none") is not True:
                continue
            fact, scope = sorted(days), [value.get("scope")]
        else:
            fact = {k: value[k] for k in ("minute", "before_close", "opens", "latest_arrival", "all_day") if k in value}
            if not fact:
                continue
            # An exact last-entry time and a relative time need an opening window to be compared.
            scope = [value.get("scope"), tuple(fact) if field == "last_entry" else None]
        groups[json.dumps(scope)][json.dumps(fact, sort_keys=True)].append(claim["source_ref"])
    return [tuple(sorted({ref for refs in values.values() for ref in refs}))
            for values in groups.values() if len(values) > 1]


def report(conn, country, ids=(), limit=200, reviewed_evidence=(), island_regions=()):
    """Select a bounded cohort and report revision candidates without writing place or queue state."""
    if not 1 <= limit <= 1000:
        raise ValueError("quality limit must be between 1 and 1000")
    ids = sorted(set(ids))
    if len(ids) > limit:
        raise ValueError("explicit cohort exceeds quality limit")
    cursor = conn.execute(_SCOPE, {"country": country, "ids": ids, "explicit": bool(ids),
                                   "fields": list(FIELDS), "limit": limit})
    keys = [column.name for column in cursor.description]
    places = [dict(zip(keys, row)) for row in cursor.fetchall()]
    seen = {p["id"] for p in places}
    by_wiki = defaultdict(list)
    external = defaultdict(list)
    for claim in reviewed_evidence:
        if claim.get("country") == country:
            external[claim["source_record_ref"]].append(claim)
    verified = []
    islands = {region.strip().casefold() for region in island_regions}
    for place in places:
        for ref in place["refs"]:
            for claim in external.get(ref, ()):
                place["claims"].append(claim)
                if _confirmed(claim):
                    verified.append({"place_id": place["id"], "source_record_ref": ref,
                                     "field": claim["field"], "value": claim["value"], "source_ref": claim["source_ref"]})
        if place["wikidata_id"] and place["active"] and place["merged_into_id"] is None:
            by_wiki[place["wikidata_id"]].append(place["id"])
    rows = []
    for place in places:
        issues = review_place(place, islands)
        similar = by_wiki[place["wikidata_id"]]
        if len(similar) > 1 and place["id"] in similar:
            issues.append((1, "shared_entity_review", "identity", (place["wikidata_id"],)))
        for severity, reason, field, refs in dict.fromkeys(issues):
            rows.append({"place_id": place["id"], "region": place["region"], "role": place["place_role"],
                         "itinerary": place["used"] or place["id"] in ids,
                         "severity": severity, "reason": reason, "field": field, "evidence": list(refs)})
    rows.sort(key=lambda item: (item["severity"], not item["itinerary"], item["place_id"], item["field"]))
    fields = Counter(item["field"] for item in rows)
    stages = [{"place_id": p["id"], "wikidata_checked": p["wikidata_checked"], "enriched": p["enriched"],
               "embedded": p["embedded"]} for p in places if p["active"] and p["merged_into_id"] is None]
    return {"mode": "report", "country": country, "places": len(places), "scope": "explicit" if ids else "priority_sample",
            "roles": dict(Counter(place["place_role"] or "unclassified" for place in places)),
            "missing_ids": sorted(set(ids) - seen), "findings_by_field": dict(fields), "findings": rows,
            "reviewed_facts": sorted(verified, key=lambda fact: (fact["place_id"], fact["field"])),
            "processing_state": stages}
