"""Detach reviewed TourAPI hints without merging place IDs or transferring claims."""

import re

from psycopg import sql
from psycopg.types.json import Jsonb

from report_worker import require

PLACE_FIELDS = (
    "tourapi_content_id", "tourapi_content_type", "image_url", "image_credit", "image_license",
    "image_source_url", "opening_hours", "opening_hours_source", "admission_fee", "admission_fee_source",
)
FIELDS = {
    "places": PLACE_FIELDS,
    "place_images": ("usage", "status", "display_rank"),
    "place_fact_claims": ("superseded_at",),
}
DISPOSITIONS = {"retained_reference", "separate_facility", "unresolved_binding"}
PLACE_ROLLBACK_GROUPS = (
    ("tourapi_content_id", "tourapi_content_type"),
    ("image_url", "image_credit", "image_license", "image_source_url"),
    ("opening_hours", "opening_hours_source"),
    ("admission_fee", "admission_fee_source"),
)


def capture(conn, spec):
    entries = spec.get("tourapi_quarantine", [])
    if not entries:
        return []
    require(spec["country"] == "KR" and isinstance(entries, list))
    require(all(
        type(row["representative"]) is int and row["representative"] > 0
        and re.fullmatch(r"[0-9]{1,20}", row["content_id"])
        and re.fullmatch(r"[a-f0-9]{24}", row["fsq"])
        and row["disposition"] in DISPOSITIONS for row in entries
    ))
    require(len({row["content_id"] for row in entries}) == len(entries))
    pairs = conn.execute("""
        SELECT decision.*, a.id AS primary_id, b.id AS other_id, to_jsonb(a) AS primary_state,
               to_jsonb(b) AS other_state
        FROM jsonb_to_recordset(%s) AS decision(content_id text, representative bigint, fsq text,
               disposition text, representative_wikidata text, other_wikidata text)
        JOIN physical_seed s ON s.archive_id=decision.representative AND s.source_ref='tourapi:'||decision.content_id
        JOIN physical_candidates c USING(archive_id)
        JOIN public.places a ON a.id=c.id AND a.country='KR'
        JOIN public.places b ON b.fsq_place_id=decision.fsq AND b.country=a.country AND b.id<>a.id
        WHERE a.tourapi_content_id=decision.content_id AND b.tourapi_content_id=decision.content_id
          AND a.wikidata_id IS NOT DISTINCT FROM decision.representative_wikidata
          AND b.wikidata_id IS NOT DISTINCT FROM decision.other_wikidata
          AND b.merged_into_id IS NULL
          AND NOT EXISTS (SELECT FROM public.place_source_refs r
              WHERE r.source IN ('tourapi','tourapi-with') AND r.source_record_id=decision.content_id
                AND (r.place_id<>a.id OR decision.disposition='unresolved_binding'))
        ORDER BY decision.content_id
    """, (Jsonb(entries),)).fetchall()
    require(len(pairs) == len(entries))
    result = []
    for content_id, _, _, disposition, primary_wd, other_wd, primary, other, primary_state, other_state in pairs:
        other_core, other_referenced = conn.execute("""
            SELECT EXISTS(SELECT FROM physical_candidates WHERE id=%s),
                   EXISTS(SELECT FROM physical_user_refs WHERE id=%s)
        """, (other, other)).fetchone()
        if disposition == "retained_reference":
            require(not other_core and other_referenced and primary_wd and primary_wd == other_wd)
        elif disposition == "separate_facility":
            require(other_core and primary_wd and other_wd and primary_wd != other_wd)
        else:
            require(other_core)
            result.extend(place_changes(conn, content_id, primary, primary_state, suppress_details=True))
        result.extend(place_changes(conn, content_id, other, other_state,
                                    suppress_details=disposition != "retained_reference"))
    require(len({(item["table"], item["id"]) for item in result}) == len(result))
    return result


def place_changes(conn, content_id, place, state, *, suppress_details):
    after = dict(tourapi_content_id=None, tourapi_content_type=None)
    result = []
    if suppress_details:
        galleries = conn.execute("""
            SELECT id,to_jsonb(i) FROM public.place_images i WHERE place_id=%s AND source='tourapi' ORDER BY id
        """, (place,)).fetchall()
        claims = conn.execute("""
            SELECT id,to_jsonb(c) FROM public.place_fact_claims c
            WHERE place_id=%s AND source_ref IN ('tourapi:'||%s,'tourapi-with:'||%s)
              AND superseded_at IS NULL ORDER BY id
        """, (place, content_id, content_id)).fetchall()
        for row_id, before in galleries:
            result.append(change("place_images", row_id, before, dict(usage="CANDIDATE", status="UNCHECKED", display_rank=None)))
        for row_id, before in claims:
            result.append(change("place_fact_claims", row_id, before, dict(superseded_at="@release_time")))
        cover = state["image_url"] or ""
        if re.match(r"^https://[a-z0-9.-]+[.]visitkorea[.]or[.]kr/", cover, re.IGNORECASE) or (
            cover and any(old["url"] == cover for _, old in galleries)
        ):
            after.update(image_url=None, image_credit=None, image_license=None, image_source_url=None)
        if state["opening_hours_source"] == "official":
            after.update(opening_hours=None, opening_hours_source=None)
        if state["admission_fee_source"] == "official":
            after.update(admission_fee=None, admission_fee_source=None)
    return [change("places", place, state, after), *result]


def change(table, row_id, state, after):
    return dict(table=table, id=row_id, before={key: state[key] for key in after}, after=after)


def patch(conn, changes, release_time, *, rollback=False):
    for entry in changes:
        table = entry["table"]
        after = {key: release_time if value == "@release_time" else value for key, value in entry["after"].items()}
        current, replacement = (after, entry["before"]) if rollback else (entry["before"], after)
        require(current.keys() == replacement.keys() and set(current) <= set(FIELDS[table]))
        groups = PLACE_ROLLBACK_GROUPS if rollback and table == "places" else (tuple(sorted(current)),)
        for group in groups:
            columns = tuple(field for field in group if field in current)
            if not columns:
                continue
            written = replace_fields(conn, table, entry["id"], columns, current, replacement)
            if not rollback or "tourapi_content_id" in columns:
                require(written == 1)


def replace_fields(conn, table, row_id, columns, current, replacement):
    store = sql.Identifier("public", table)
    assignments = sql.SQL(", ").join(sql.SQL("{}=n.{}").format(sql.Identifier(c), sql.Identifier(c))
                                    for c in columns)
    checks = sql.SQL(" AND ").join(sql.SQL("p.{} IS NOT DISTINCT FROM b.{}").format(
        sql.Identifier(c), sql.Identifier(c)) for c in columns)
    return conn.execute(sql.SQL("""
        UPDATE {store} p SET {assignments}
        FROM jsonb_populate_record(NULL::{store},%s) n, jsonb_populate_record(NULL::{store},%s) b
        WHERE p.id=%s AND {checks}
    """).format(store=store, assignments=assignments, checks=checks),
        (Jsonb(replacement), Jsonb(current), row_id)).rowcount
