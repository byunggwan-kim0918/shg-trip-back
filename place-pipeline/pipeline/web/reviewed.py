"""Apply verified public observations through the existing web-fact store."""
import json
from pathlib import Path

from psycopg import sql
from psycopg.types.json import Jsonb

from ..archived_facts import restore_claims


def run(store, country, apply=False):
    observations = json.loads(Path(__file__).with_name("reviewed_facts.json").read_text(encoding="utf-8"))
    counts = {"matched": 0, "unresolved": 0, "observations": 0, "written": 0, "apply": apply}
    conn = store.conn
    with conn.transaction():
        if apply and not conn.execute("SELECT pg_try_advisory_xact_lock(hashtext(%s))",
                                      (f"place-cycle:{country}",)).fetchone()[0]:
            raise RuntimeError(f"Another place operation holds the {country} execution lock")
        for item in observations:
            if item["country"] != country:
                continue
            ids = matching_places(conn, item)
            if len(ids) != 1:
                counts["unresolved"] += 1
                continue
            counts["matched"] += 1
            claims = [dict(claim, source_kind="OFFICIAL", method="reviewed") for claim in item["claims"]]
            counts["observations"] += len(claims)
            if apply:
                counts["written"] += restore_claims(conn, sql.SQL("SELECT %s AS place_id,%s::jsonb AS claims"),
                                                   (ids[0][0], Jsonb(claims)), newer_reviewed=True)
    return counts


def matching_places(conn, item):
    # The legacy snapshot has no source mapping for some venues. An exact name, address and
    # coordinate all have to agree for that fallback, and any conflicting source ID blocks it.
    return conn.execute("""
        WITH refs AS (
            SELECT place_id AS id FROM place_source_refs
            WHERE source=%(source)s AND source_record_id=%(source_record_id)s
            UNION
            SELECT id FROM places WHERE %(source)s='fsq' AND fsq_place_id=%(source_record_id)s
        ), linked AS (
            SELECT DISTINCT coalesce(p.merged_into_id,p.id) AS id FROM refs r JOIN places p ON p.id=r.id
        )
        SELECT p.id FROM places p
        WHERE p.country=%(country)s AND p.active AND p.merged_into_id IS NULL AND (
            p.id IN (SELECT id FROM linked) OR (
                NOT EXISTS (SELECT 1 FROM linked) AND p.name=%(name)s AND p.address=%(address)s
                AND abs(p.latitude-%(latitude)s)<0.000001 AND abs(p.longitude-%(longitude)s)<0.000001
                AND (%(source)s<>'fsq' OR p.fsq_place_id IS NULL)
                AND NOT EXISTS (SELECT FROM place_source_refs r WHERE r.place_id=p.id AND r.source=%(source)s)
            )
        ) LIMIT 2
    """, item).fetchall()
