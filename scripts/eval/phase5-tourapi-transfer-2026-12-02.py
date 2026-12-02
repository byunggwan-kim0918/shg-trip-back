"""Move the approved TourAPI cohort from its trial into the fixed Phase 5 Korean clone."""
import json
import os
import sys
from pathlib import Path

import psycopg
from psycopg.types.json import Jsonb

TRIAL = "trip_p5_tourapi_kr_20261202"
DESTINATION = "trip_p5_tourapi_kr_fixed_20261202"


def connect(db, read_only):
    conn = psycopg.connect(host="127.0.0.1", dbname=db, user="weShg", password=os.environ["DB_PASSWORD"],
                           options="-c default_transaction_read_only=" + ("on" if read_only else "off"))
    if conn.execute("SELECT current_database(),current_setting('transaction_read_only')").fetchone() != (
        db, "on" if read_only else "off"
    ):
        conn.close()
        raise ValueError("Unexpected database or transaction mode")
    return conn


def source_rows(conn, references):
    pairs = [f"{provider}:{record_id}" for provider, record_id in references]
    return conn.execute("""
        SELECT p.id,p.name,p.address,p.latitude,p.longitude,p.active,p.merged_into_id,
               p.tourapi_content_type,p.attributes->'official',p.opening_hours,p.opening_hours_source,
               p.admission_fee,p.admission_fee_source,p.tourapi_detail_at,r.source,r.source_record_id
        FROM place_source_refs r JOIN places p ON p.id=r.place_id
        WHERE p.country='KR' AND r.source || ':' || r.source_record_id=ANY(%s)
        ORDER BY r.source,r.source_record_id
        """, (pairs,)).fetchall()


def stats(conn, ids):
    row = conn.execute("""
        SELECT count(tourapi_content_id), count(attributes->'official'), count(opening_hours), count(admission_fee),
               md5(string_agg(p.id::text || coalesce(p.embedding::text,'') ||
                              coalesce(p.enriched_at::text,''), ',' ORDER BY p.id)),
               (SELECT count(*) FROM itinerary_steps),
               (SELECT md5(string_agg(id::text||':'||coalesce(place_id::text,''), ',' ORDER BY id)) FROM itinerary_steps),
               (SELECT count(*) FROM place_source_refs WHERE place_id=ANY(%s) AND source IN ('tourapi','tourapi-with'))
        FROM places p WHERE id=ANY(%s)
        """, (ids, ids)).fetchone()
    return dict(zip(("korean_content_ids","official_detail","hours","admission_fee","embeddings_fingerprint",
                     "itinerary_steps","itinerary_refs_fingerprint","source_refs"),row))


def transfer(src, dest, reviewed, candidates):
    writes = 0
    for row in candidates:
        pid, name, address, lat, lon, active, merged, ctype, data, hours, hours_source, fee, fee_source, at, provider, ref = row
        dest.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,0))", ("place-promote:ref:"+provider+":"+ref,))
        args = provider, ref
        existing = dest.execute("""
            SELECT name,address,latitude,longitude,active,merged_into_id,tourapi_content_id
            FROM places WHERE country='KR' AND id=%s FOR UPDATE
            """, (pid,)).fetchone()
        if reviewed[args] != pid or existing is None or existing[:6] != (name,address,lat,lon,active,merged):
            raise ValueError(f"Unverified destination identity for {pid}")
        owner = dest.execute("SELECT place_id FROM place_source_refs WHERE source=%s AND source_record_id=%s", args).fetchone()
        if owner and owner != (pid,):
            raise ValueError(f"Destination source already linked to another place for {pid}")
        writes += dest.execute("""INSERT INTO place_source_refs(source,source_record_id,place_id)
                                  VALUES (%s,%s,%s) ON CONFLICT DO NOTHING""", (*args,pid)).rowcount
        if provider == "tourapi":
            if existing[-1] not in (None, ref):
                raise ValueError(f"Conflicting existing TourAPI ID for {pid}")
            official = None if data is None else Jsonb(data)
            verified_hours = hours if hours_source == "official" else None
            writes += dest.execute("""
                UPDATE places SET tourapi_content_id=%s, tourapi_content_type=coalesce(tourapi_content_type,%s),
                    attributes=CASE WHEN %s::jsonb IS NULL THEN attributes
                                    ELSE coalesce(attributes,'{}'::jsonb)||jsonb_build_object('official',%s::jsonb) END,
                    opening_hours=CASE WHEN opening_hours_source='site' OR CAST(%s AS varchar) IS NULL THEN opening_hours ELSE %s END,
                    opening_hours_source=CASE WHEN opening_hours_source='site' OR CAST(%s AS varchar) IS NULL THEN opening_hours_source
                                              ELSE 'official' END,
                    admission_fee=CASE WHEN admission_fee_source IS NULL THEN coalesce(%s,admission_fee) ELSE admission_fee END,
                    tourapi_detail_at=%s
                WHERE id=%s AND (tourapi_content_id IS DISTINCT FROM %s OR tourapi_content_type IS NULL
                    OR tourapi_detail_at IS DISTINCT FROM %s OR attributes->'official' IS DISTINCT FROM %s::jsonb)
                """, (ref,ctype,official,official,verified_hours,verified_hours,verified_hours,
                      fee if fee_source is None else None,at,pid,ref,at,official)).rowcount
        claims = src.execute("""
            SELECT field,value,source_kind,source_ref,method,evidence,observed_at FROM place_fact_claims
            WHERE place_id=%s AND source_ref=%s AND source_kind='TOURISM' AND superseded_at IS NULL
            """, (pid, f"{provider}:{ref}")).fetchall()
        for field,value,kind,source_ref,method,evidence,observed_at in claims:
            writes += dest.execute("""
                INSERT INTO place_fact_claims(place_id,field,value,source_kind,source_ref,method,evidence,observed_at)
                VALUES (%s,%s,%s,%s,%s,%s,%s,%s)
                ON CONFLICT(place_id,field,source_ref,method) DO UPDATE SET value=excluded.value,
                   evidence=excluded.evidence,observed_at=excluded.observed_at,superseded_at=NULL
                WHERE place_fact_claims.value IS DISTINCT FROM excluded.value
                   OR place_fact_claims.evidence IS DISTINCT FROM excluded.evidence OR place_fact_claims.superseded_at IS NOT NULL
                """, (pid,field,Jsonb(value),kind,source_ref,method,evidence,observed_at)).rowcount
    return writes


def main():
    report = json.loads(Path(sys.argv[1]).read_text())
    reviewed = {("tourapi", item["contentId"]): item["placeId"]
                for item in report["korean"] if item["status"] == "LINKED"}
    reviewed.update({("tourapi-with", "130461"): 1658033, ("tourapi-with", "130877"): 308713})
    ids = sorted(set(reviewed.values()))
    if len(reviewed) != 24 or len(ids) != 24:
        raise ValueError("Unexpected Phase 5 approval cohort")
    with connect(TRIAL, True) as src, connect(DESTINATION, False) as dest:
        cohort = source_rows(src, reviewed)
        if len(cohort) != 24:
            raise ValueError("Trial references do not match approved cohort")
        before = stats(dest, ids)
        writes = transfer(src, dest, reviewed, cohort)
        after = stats(dest, ids)
        invariant = ("embeddings_fingerprint", "itinerary_steps", "itinerary_refs_fingerprint")
        if any(before[key] != after[key] for key in invariant):
            raise ValueError("Existing vectors or itinerary references changed")
        rerun = transfer(src, dest, reviewed, cohort)
        if rerun or after != stats(dest, ids):
            raise ValueError("Transfer is not idempotent")
        print(json.dumps({"before":before,"after":after,"writes":writes,"rerun_writes":rerun,"place_ids":ids},indent=2))


if __name__ == "__main__":
    main()
