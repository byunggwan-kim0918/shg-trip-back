"""승인된 카탈로그와 선정 목록으로 국가별 장소를 교체한다."""

import gzip
import hashlib
import json
from pathlib import Path
import re

from psycopg import sql
from psycopg.types.json import Jsonb

from apply_release import country_baseline, digest_records, lock_writers, membership, require_idle_queue
from physical_handoff import catalog_counts, validate_fields
import physical_tourapi
from report_worker import SHA, encode, report_bundle, require

# 공급자 원문과 대기열은 보관 기한과 상태를 유지한다. 참조 대상은 삭제 후보에서 제외한다.
ARCHIVED = {
    "place_facts": ("place_id",),
    "place_fact_claims": ("place_id",),
    "place_images": ("place_id",),
    "place_pair_verdicts": ("low_id", "high_id"),
    "place_quality_holds": ("place_id",),
    "place_search_aliases": ("place_id",),
    "place_search_regions": ("place_id",),
    "place_source_refs": ("place_id",),
    "place_web_sources": ("place_id",),
    "place_web_status": ("place_id",),
    "place_events": ("place_id",),
}
USER_LINKS = {
    "itinerary_steps": ("place_id",),
    "alternative_options": ("place_id",),
    "itineraries": ("cover_place_id",),
    "user_place_wishlists": ("place_id",),
    "place_enrich_requests": ("place_id",),
    "provider_records": ("place_id",),
}
JSON_REFERENCES = {
    "itinerary_steps": {"transportation_route": (
        '$.keyvalue() ? (@.key == "fromPlaceId" || @.key == "toPlaceId").value',
    )},
    "itinerary_edit_events": {"payload": (
        '$.keyvalue() ? (@.key == "placeId" || @.key == "fromPlaceId" || @.key == "toPlaceId" || @.key == "before" || @.key == "after").value[*]',
    )},
    "generation_traces": {"generated_steps": (
        '$[*].keyvalue() ? (@.key == "placeId" || @.key == "alternatives").value[*]',
    )},
    "itineraries": {"plan_context": (
        '$.rules.requiredExperiences.keyvalue().key',
        '$.rules.reservations[*].placeId',
        '$.rules.conditions.chosenPlaceIds[*]',
        '$.rules.conditions.wants[*].placeIds[*]',
        '$.consultation.matches.*.placeId',
        '$.consultation.previous.visits[*].placeId',
        '$.consultation.previous.excluded.keyvalue().key',
    )},
    "trip_chat_sessions": {"state": (
        '$.matches.*.placeId',
        '$.savedTrip.visits[*].placeId',
        '$.savedTrip.excluded.keyvalue().key',
    )},
}
SEED = """
    archive_id bigint PRIMARY KEY CHECK(archive_id > 0),
    source_ref text NOT NULL UNIQUE, name text NOT NULL, name_ko text, address text NOT NULL,
    latitude numeric(10,8) NOT NULL CHECK(latitude BETWEEN -90 AND 90),
    longitude numeric(11,8) NOT NULL CHECK(longitude BETWEEN -180 AND 180),
    category text NOT NULL, region text, source text NOT NULL, fsq text, wd text,
    sitelinks int, role text, cuisine text, tags jsonb NOT NULL
"""


def validate_spec(spec):
    from pipeline import core_rebuild as core

    require(spec.get("mode") == "physical")
    validate_fields(spec)
    require(spec["physical_logic_sha256"] == core.file_hash(Path(__file__)))
    for name in ("archive", "archive_content", "physical_logic_sha256", "physical_references"):
        require(re.fullmatch(SHA, spec[name]))
    for name in ("archive_version", "selection_version"):
        require(type(spec[name]) is str and spec[name] not in ("", "null"))
    counts = spec["physical_counts"]
    require(set(counts) == {"inserted", "retained_core", "retained_user_references", "retained_dependency_references", "deleted", "changed"})
    require(all(type(n) is int and n >= 0 for n in counts.values()))
    resolutions = mapping_resolutions(spec)
    held = sum(row["keep_id"] is None for row in resolutions)
    require(counts["inserted"] + counts["retained_core"] + held == spec["selected"])


def load_selection(conn, spec, catalog, selection):
    import duckdb

    code = spec["country"]
    require(report_bundle.checksum(catalog) == spec["catalog"])
    require(report_bundle.checksum(selection) == spec["selection"])
    require(membership(selection, code, parquet=False) == spec["membership"])
    require(membership(catalog, code, parquet=True) == spec["membership"])
    conn.execute("CREATE TEMP TABLE physical_seed (" + SEED + ") ON COMMIT DROP")
    with duckdb.connect(config={"threads": 1, "memory_limit": "384MB"}) as db:
        require(catalog_counts(db, catalog) == (spec["catalog_rows"], spec["selected"]))
        cursor = db.execute("""
          SELECT archive_place_id,source_ref,name,name_ko,coalesce(address,''),latitude,longitude,
            category,region,CASE WHEN source='fsq' THEN 'foursquare' ELSE source END,
            fsq_place_id,wikidata_id,wikidata_sitelinks,place_role,cuisine,to_json(coalesce(tags,[]))
          FROM read_parquet(?) WHERE in_postgres_core AND country=? ORDER BY archive_place_id
        """, [str(catalog), code])
        count = 0
        with conn.cursor().copy("COPY physical_seed FROM STDIN") as copy:
            while batch := cursor.fetchmany(4096):
                for row in batch:
                    copy.write_row(row)
                count += len(batch)
    require(count == spec["selected"])
    conn.execute("ANALYZE physical_seed")


def schema_tables(conn):
    cols = conn.execute("""
        SELECT c.relname,a.attname FROM pg_attribute a JOIN pg_class c ON c.oid=a.attrelid
        JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p') AND c.relname=ANY(%s)
          AND a.attnum>0 AND NOT a.attisdropped
    """, (list(ARCHIVED.keys() | USER_LINKS.keys() | JSON_REFERENCES.keys()),)).fetchall()
    tables = {}
    for table, column in cols:
        tables.setdefault(table, set()).add(column)
    return tables


def foreign_links(conn):
    return conn.execute("""
        SELECT n.nspname,c.relname,a.attname,cardinality(f.conkey)
        FROM pg_constraint f JOIN pg_class c ON c.oid=f.conrelid
        JOIN pg_namespace n ON n.oid=c.relnamespace
        LEFT JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum=f.conkey[1]
        WHERE f.contype='f' AND f.confrelid='public.places'::regclass
    """).fetchall()


def protection_scope(conn, tables):
    # 모르는 참조는 자동으로 제거하거나 CASCADE에 넘기지 않는다.
    for schema, table, column, width in foreign_links(conn):
        known = ARCHIVED.get(table, USER_LINKS.get(table, ()))
        require(schema == "public" and width == 1 and (
            (table in tables and column in known) or (table, column) == ("places", "merged_into_id")
        ))
    logical = conn.execute("""
        SELECT c.relname,a.attname FROM pg_attribute a JOIN pg_class c ON c.oid=a.attrelid
        JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p') AND a.attnum>0 AND NOT a.attisdropped
          AND a.atttypid IN ('bigint'::regtype,'integer'::regtype,'smallint'::regtype)
          AND a.attname ~* '(^|_)place_?id$'
    """).fetchall()
    for table, column in logical:
        require(column in ARCHIVED.get(table, USER_LINKS.get(table, ())))
    archived = {}
    for table, columns in ARCHIVED.items():
        if table in tables:
            require(set(columns) <= tables[table])
            archived[table] = columns
    return archived


def protect_merged_targets(conn):
    conn.execute("""
        WITH RECURSIVE links(id) AS (
          SELECT id FROM physical_refs UNION
          SELECT p.merged_into_id FROM public.places p JOIN links l USING(id)
          WHERE p.merged_into_id IS NOT NULL
        )
        INSERT INTO physical_refs SELECT id FROM links ON CONFLICT DO NOTHING
    """)


def add_references(conn, table, columns, tables):
    for column in columns:
        if column in tables.get(table, ()):
            conn.execute(sql.SQL("""
                INSERT INTO physical_refs SELECT {c} FROM public.{t} WHERE {c}>0
                ON CONFLICT DO NOTHING
            """).format(t=sql.Identifier(table), c=sql.Identifier(column)))


def protect(conn, tables, country):
    conn.execute("CREATE TEMP TABLE physical_refs(id bigint PRIMARY KEY) ON COMMIT DROP")
    dependencies = ("place_enrich_requests", "provider_records")
    for table, columns in USER_LINKS.items():
        if table not in dependencies:
            add_references(conn, table, columns, tables)
    for table, fields in JSON_REFERENCES.items():
        for field, paths in fields.items():
            if field in tables.get(table, ()):
                conn.execute(sql.SQL("""
                    INSERT INTO physical_refs
                    SELECT CASE WHEN v#>>'{{}}' ~ '^[1-9][0-9]{{0,17}}$' THEN (v#>>'{{}}')::bigint END
                    FROM public.{t} a CROSS JOIN unnest(%s::text[]) j(path)
                    CROSS JOIN LATERAL jsonb_path_query(a.{f},j.path::jsonpath) v
                    WHERE v#>>'{{}}' ~ '^[1-9][0-9]{{0,17}}$'
                    ON CONFLICT DO NOTHING
                """).format(t=sql.Identifier(table), f=sql.Identifier(field)), (list(paths),))
    protect_merged_targets(conn)
    conn.execute("CREATE TEMP TABLE physical_user_refs ON COMMIT DROP AS SELECT id FROM physical_refs")
    conn.execute("ALTER TABLE physical_user_refs ADD PRIMARY KEY(id)")
    for table in dependencies:
        add_references(conn, table, USER_LINKS[table], tables)
    conn.execute("""
        INSERT INTO physical_refs SELECT merged_into_id FROM public.places
        WHERE country IS DISTINCT FROM %s AND merged_into_id IS NOT NULL ON CONFLICT DO NOTHING
    """, (country,))
    if "place_pair_verdicts" in tables:
        conn.execute("""
            INSERT INTO physical_refs SELECT CASE WHEN l.country=%s THEN l.id ELSE h.id END
            FROM public.place_pair_verdicts v JOIN public.places l ON l.id=v.low_id
            JOIN public.places h ON h.id=v.high_id
            WHERE l.country IS DISTINCT FROM h.country AND (l.country=%s OR h.country=%s)
            ON CONFLICT DO NOTHING
        """, (country, country, country))
    protect_merged_targets(conn)
    return conn.execute("""
        SELECT count(*),md5(string_agg(r.id::text||':'||coalesce(p.country,'?'),',' ORDER BY r.id))
        FROM physical_refs r LEFT JOIN public.places p USING(id)
    """).fetchone()


class PhysicalIdentityMismatch(ValueError):
    """A pinned place cannot be linked to exactly one compatible production row."""

    def __init__(self, reason, *, conflicts=None):
        super().__init__(reason)
        self.conflicts = conflicts


def build_delete_set(conn, country):
    conn.execute("""
        CREATE TEMP TABLE physical_delete ON COMMIT DROP AS
        SELECT p.id FROM public.places p
        WHERE p.country=%s AND NOT EXISTS(SELECT FROM physical_candidates m WHERE m.id=p.id)
          AND NOT EXISTS(SELECT FROM physical_refs r WHERE r.id=p.id)
    """, (country,))
    conn.execute("ALTER TABLE physical_delete ADD PRIMARY KEY(id)")


def build_candidates(conn, code, tables):
    # 이름·좌표·출처가 일치하고 공급자 ID가 같으면 주소 갱신만으로 기존 ID 연결을 끊지 않는다.
    linked_identity = sql.SQL("")
    if "place_source_refs" in tables:
        linked_identity = sql.SQL("""
            OR EXISTS (SELECT FROM public.place_source_refs r
                       WHERE r.place_id=p.id AND r.source=split_part(s.source_ref,':',1)
                         AND r.source_record_id=substring(s.source_ref FROM position(':' IN s.source_ref)+1))
        """)
    conn.execute(sql.SQL("""
        CREATE TEMP TABLE physical_candidates ON COMMIT DROP AS
        SELECT s.archive_id,p.id
        FROM physical_seed s JOIN public.places p
          ON p.name=s.name AND p.latitude=s.latitude AND p.longitude=s.longitude
         AND coalesce(p.source,'legacy')=s.source
         AND (p.address=s.address
              OR (s.fsq IS NOT NULL AND p.fsq_place_id=s.fsq)
              OR s.source_ref='tourapi:'||p.tourapi_content_id
              {})
        WHERE p.country=%s AND p.merged_into_id IS NULL
          AND (s.fsq IS NULL OR p.fsq_place_id IS NULL OR s.fsq=p.fsq_place_id)
    """).format(linked_identity), (code,))


def mapping_conflicts(conn, *, limit=200):
    """Report both directions of the conflict before any place writes."""
    return conn.execute("""
        WITH seed_conflict AS (
            SELECT archive_id FROM physical_candidates GROUP BY archive_id HAVING count(*) > 1
        ), existing_conflict AS (
            SELECT id FROM physical_candidates GROUP BY id HAVING count(*) > 1
        ), edges AS (
            SELECT m.archive_id, m.id AS existing_id, seed.source_ref,
                   place.source AS existing_source, place.tourapi_content_id,
                   u.id IS NOT NULL AS user_reference, r.id IS NOT NULL AS protected_reference,
                   s.archive_id IS NOT NULL AS selection_has_multiple_matches,
                   e.id IS NOT NULL AS existing_has_multiple_matches
            FROM physical_candidates m
            LEFT JOIN physical_seed seed USING (archive_id)
            LEFT JOIN public.places place USING (id)
            LEFT JOIN seed_conflict s USING (archive_id)
            LEFT JOIN existing_conflict e USING (id)
            LEFT JOIN physical_user_refs u USING (id)
            LEFT JOIN physical_refs r USING (id)
            WHERE s.archive_id IS NOT NULL OR e.id IS NOT NULL
        )
        SELECT jsonb_build_object(
            'selection_with_multiple_matches', (SELECT count(*) FROM seed_conflict),
            'existing_with_multiple_matches', (SELECT count(*) FROM existing_conflict),
            'affected_selection_rows', count(DISTINCT archive_id),
            'affected_existing_rows', count(DISTINCT existing_id),
            'user_referenced_existing_rows', count(DISTINCT existing_id) FILTER (WHERE user_reference),
            'protected_existing_rows', count(DISTINCT existing_id) FILTER (WHERE protected_reference),
            'conflicting_edges', count(*),
            'edges', (SELECT coalesce(jsonb_agg(to_jsonb(a) ORDER BY a.archive_id,a.existing_id),'[]'::jsonb)
                      FROM (SELECT * FROM edges ORDER BY archive_id,existing_id LIMIT %s) a)
        ) FROM edges
    """, (limit,)).fetchone()[0]


def mapping_resolutions(spec):
    resolutions = spec.get("mapping_resolutions", [])
    require(isinstance(resolutions, list))
    require(all(
        set(row) == {"archive_id", "source_ref", "candidate_ids", "keep_id"}
        and type(row["archive_id"]) is int and row["archive_id"] > 0
        and isinstance(row["source_ref"], str) and 1 < len(row["source_ref"]) <= 200
        and isinstance(row["candidate_ids"], list) and len(row["candidate_ids"]) >= 2
        and all(type(i) is int and i > 0 for i in row["candidate_ids"])
        and sorted(set(row["candidate_ids"])) == row["candidate_ids"]
        and (row["keep_id"] is None or
             (type(row["keep_id"]) is int and row["keep_id"] in row["candidate_ids"]))
        for row in resolutions
    ))
    require(len({row["archive_id"] for row in resolutions}) == len(resolutions))
    return resolutions


def apply_mapping_resolutions(conn, spec):
    decisions = mapping_resolutions(spec)
    conn.execute("CREATE TEMP TABLE physical_mapping_held(id bigint PRIMARY KEY) ON COMMIT DROP")
    for row in decisions:
        matches = conn.execute("""
            SELECT c.id, s.source_ref, p.tourapi_content_id, p.source,
                   EXISTS(SELECT FROM physical_user_refs u WHERE u.id=c.id),
                   EXISTS(SELECT FROM physical_refs r WHERE r.id=c.id)
            FROM physical_candidates c JOIN physical_seed s USING(archive_id)
            JOIN public.places p ON p.id=c.id
            WHERE c.archive_id=%s ORDER BY c.id
        """, (row["archive_id"],)).fetchall()
        evidence = dict(archive_id=row["archive_id"], source_ref=row["source_ref"],
                        expected_ids=row["candidate_ids"], observed_count=len(matches),
                        observed=[dict(zip(("id","source_ref","tourapi_content_id","existing_source",
                                            "user_reference","protected_reference"), m)) for m in matches[:200]])
        if ([m[0] for m in matches] != row["candidate_ids"]
                or any(m[1] != row["source_ref"] for m in matches)):
            raise PhysicalIdentityMismatch("mapping_review_drift", conflicts=evidence)
        target = row["keep_id"]
        if target is not None:
            strong = [i for i, ref, content, *_ in matches
                      if content is not None and ref == "tourapi:" + content]
            if strong != [target]:
                raise PhysicalIdentityMismatch("mapping_review_tourapi_mismatch", conflicts=evidence)
        held = [m[0] for m in matches if m[0] != target]
        conn.execute("INSERT INTO physical_mapping_held SELECT unnest(%s::bigint[]) ON CONFLICT DO NOTHING", (held,))
        conn.execute("DELETE FROM physical_candidates WHERE archive_id=%s AND id IS DISTINCT FROM %s",
                     (row["archive_id"], target))
        if target is None:
            conn.execute("DELETE FROM physical_seed WHERE archive_id=%s", (row["archive_id"],))
    if conn.execute("""
        SELECT EXISTS(SELECT FROM physical_candidates JOIN physical_mapping_held USING(id))
    """).fetchone()[0]:
        raise PhysicalIdentityMismatch("mapping_hold_also_selected")
    conn.execute("INSERT INTO physical_refs SELECT id FROM physical_mapping_held ON CONFLICT DO NOTHING")
    if decisions:
        protect_merged_targets(conn)
    return decisions


def plan(conn, spec, tables):
    code = spec["country"]
    build_candidates(conn, code, tables)
    decisions = apply_mapping_resolutions(conn, spec)
    if conn.execute("""
        SELECT EXISTS(SELECT 1 FROM physical_candidates GROUP BY archive_id HAVING count(*)>1
          UNION ALL SELECT 1 FROM physical_candidates GROUP BY id HAVING count(*)>1)
    """).fetchone()[0]:
        raise PhysicalIdentityMismatch("ambiguous_place_match", conflicts=mapping_conflicts(conn))
    conn.execute("ALTER TABLE physical_candidates ADD PRIMARY KEY(archive_id)")
    conn.execute("CREATE UNIQUE INDEX ON physical_candidates(id)")
    if conn.execute("""
        SELECT EXISTS(SELECT 1 FROM physical_seed s JOIN public.places p ON p.fsq_place_id=s.fsq
          LEFT JOIN physical_candidates m ON m.archive_id=s.archive_id AND m.id=p.id
          WHERE m.id IS NULL)
    """).fetchone()[0]:
        raise PhysicalIdentityMismatch("foursquare_place_mismatch")
    build_delete_set(conn, code)
    quarantine = physical_tourapi.capture(conn, spec)
    held = [row[0] for row in conn.execute("SELECT id FROM physical_mapping_held ORDER BY id")]
    if set(held).intersection(change["id"] for change in quarantine if change["table"] == "places"):
        raise PhysicalIdentityMismatch("mapping_hold_conflicts_with_source_review")
    conn.execute("CREATE TEMP TABLE physical_tourapi_hold(id bigint PRIMARY KEY, content_id text) ON COMMIT DROP")
    conn.cursor().executemany("INSERT INTO physical_tourapi_hold VALUES(%s,%s)", [
        (change["id"], change["before"]["tourapi_content_id"])
        for change in quarantine if change["table"] == "places"
    ])
    # 삭제 후보는 아카이브로만 옮긴다. 남는 두 대표나 등록 원천의 소유권은 바꾸지 않는다.
    if conn.execute("""
        SELECT EXISTS(SELECT 1 FROM physical_seed s JOIN public.places p
           ON s.source_ref='tourapi:'||p.tourapi_content_id
           LEFT JOIN physical_candidates m ON m.archive_id=s.archive_id AND (
             m.id=p.id OR (p.country=%s AND p.merge_relation='SAME' AND m.id=p.merged_into_id)
           )
           WHERE m.id IS NULL AND NOT EXISTS (
             SELECT FROM physical_tourapi_hold h WHERE h.id=p.id AND h.content_id=p.tourapi_content_id
           ) AND NOT EXISTS (
             SELECT FROM physical_delete d JOIN physical_candidates keep ON keep.archive_id=s.archive_id
             JOIN public.places representative ON representative.id=keep.id
             WHERE d.id=p.id AND representative.tourapi_content_id=p.tourapi_content_id
           ))
    """, (code,)).fetchone()[0]:
        raise PhysicalIdentityMismatch("tourapi_place_mismatch")
    if "place_source_refs" in tables:
        if conn.execute("""
            SELECT EXISTS(SELECT 1 FROM physical_seed s JOIN public.place_source_refs r
              ON r.source=split_part(s.source_ref,':',1) AND r.source_record_id=substring(s.source_ref FROM position(':' IN s.source_ref)+1)
              LEFT JOIN physical_candidates m ON m.archive_id=s.archive_id AND m.id=r.place_id
              WHERE m.id IS NULL)
        """).fetchone()[0]:
            raise PhysicalIdentityMismatch("linked_source_place_mismatch")
    conn.execute("""
        CREATE TEMP TABLE physical_flags ON COMMIT DROP AS
        SELECT p.id,p.active,p.deactivated_at,p.deactivated_reason,m.id IS NOT NULL AS selected,
               CASE WHEN m.id IS NULL AND h.id IS NOT NULL THEN 'policy'
                    WHEN m.id IS NULL THEN 'catalog' END AS release_reason
        FROM public.places p LEFT JOIN physical_candidates m USING(id)
        LEFT JOIN physical_tourapi_hold h USING(id)
        WHERE p.country=%s AND (m.id IS NOT NULL OR EXISTS(SELECT FROM physical_refs r WHERE r.id=p.id))
          AND NOT EXISTS(SELECT FROM physical_mapping_held h WHERE h.id=p.id)
          AND ((m.id IS NOT NULL AND NOT p.active) OR (m.id IS NULL AND p.active))
    """, (code,))
    values = conn.execute("""
        SELECT (SELECT count(*) FROM physical_seed)-(SELECT count(*) FROM physical_candidates),
          (SELECT count(*) FROM physical_candidates),
          count(*) FILTER(WHERE u.id IS NOT NULL),count(*) FILTER(WHERE u.id IS NULL),
          (SELECT count(*) FROM physical_delete), (SELECT count(*) FROM physical_flags)
        FROM public.places p JOIN physical_refs r USING(id) LEFT JOIN physical_user_refs u USING(id)
        WHERE p.country=%s AND NOT EXISTS(SELECT FROM physical_candidates c WHERE c.id=p.id)
    """, (code,)).fetchone()
    counts = dict(zip(("inserted", "retained_core", "retained_user_references",
                       "retained_dependency_references", "deleted", "changed"), values))
    return counts, quarantine, decisions, held


def child_match(columns):
    return sql.SQL(" OR ").join(
        sql.SQL("d.id=t.{}").format(sql.Identifier(column)) for column in columns
    )


def capture_archive(conn, code, archived, write):
    """영구 카탈로그 아카이브. 장소 ID와 원천 연결, 사진·권리 및 보강 행을 함께 보관한다."""
    write(encode({"format": 1, "country": code}) + b"\n")
    # Sort IDs before serializing wide rows, including embeddings, as JSON.
    with conn.cursor().copy("""
        COPY (
            SELECT jsonb_build_array('places',to_jsonb((SELECT p FROM public.places p WHERE p.id=ids.id)))::text COLLATE "C"
            FROM (SELECT id FROM physical_delete ORDER BY id OFFSET 0) ids
            ORDER BY ids.id
        ) TO STDOUT WITH CSV
    """) as data:
        for block in data:
            write(block)
    for table, columns in sorted(archived.items()):
        query = sql.SQL("""
            COPY (SELECT jsonb_build_array({name},to_jsonb(t))::text COLLATE "C" AS row
            FROM public.{t} t WHERE EXISTS(SELECT FROM physical_delete d WHERE {match})
            ORDER BY 1) TO STDOUT WITH CSV
        """).format(name=sql.Literal(table), t=sql.Identifier(table), match=child_match(columns))
        with conn.cursor().copy(query) as data:
            for block in data:
                write(block)


def build(conn, spec, catalog, selection, write_archive):
    tables = schema_tables(conn)
    archived = protection_scope(conn, tables)
    code = spec["country"]
    load_selection(conn, spec, catalog, selection)
    references = protect(conn, tables, code)
    counts, quarantine, decisions, held = plan(conn, spec, tables)
    conn.execute("SET LOCAL TIME ZONE 'UTC'")
    flags = conn.execute("""
        SELECT coalesce(jsonb_agg(to_jsonb(f) ORDER BY f.id),'[]'::jsonb) FROM physical_flags f
    """).fetchone()[0]
    current = conn.execute("""
        SELECT generation,sha256,object_version,physical_receipt FROM public.place_catalog_releases WHERE country=%s
    """, (code,)).fetchone()
    capture_archive(conn, code, archived, write_archive)
    receipt = dict(flags=flags, prior_receipt=current[3] if current else None,
                   prior_pin=list(current[:3]) if current else None)
    if quarantine:
        receipt["tourapi_quarantine"] = quarantine
    if decisions:
        receipt["mapping_resolutions"] = decisions
        receipt["mapping_held_ids"] = held
    return counts, digest_records(references), receipt, archived


def current_pin(conn, country):
    return conn.execute("""
        SELECT generation,sha256,object_version,physical_receipt,xmin::text
        FROM public.place_catalog_releases WHERE country=%s FOR UPDATE
    """, (country,)).fetchone()


def lock_physical(conn, code):
    lock_writers(conn, code, read_committed=True)
    tables = schema_tables(conn)
    if tables:
        conn.execute("SET LOCAL statement_timeout='5s'")
        conn.execute(sql.SQL("LOCK TABLE {} IN SHARE ROW EXCLUSIVE MODE").format(
            sql.SQL(", ").join(sql.Identifier("public", name) for name in sorted(tables))
        ))
        conn.execute("SET LOCAL statement_timeout='180s'")
    require_idle_queue(conn, code)
    return tables


def archive_content(path):
    with gzip.open(path, "rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def prepare(conn, spec, catalog, selection, output):
    """격리 대상에서 영구 아카이브와 별도 플래그 복구 파일을 작성한다."""
    output.mkdir(mode=0o700)
    with conn.transaction(force_rollback=True):
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        conn.execute("SET LOCAL statement_timeout='180s'")
        with (output / "archive.csv.gz").open("xb") as f:
            with gzip.GzipFile(filename="", fileobj=f, mode="wb", mtime=0, compresslevel=1) as archive:
                counts, refs, undo, _ = build(conn, spec, catalog, selection, archive.write)
        from pipeline.core_rebuild import user_ref_counts
        references = digest_records(user_ref_counts(conn))
        baseline = country_baseline(conn, spec["country"])
    (output / "undo.json").write_bytes(encode(undo))
    return dict(physical_counts=counts, physical_references=refs, references=references, baseline=baseline,
                backup=report_bundle.checksum(output / "undo.json"),
                archive=report_bundle.checksum(output / "archive.csv.gz"),
                archive_content=archive_content(output / "archive.csv.gz"))


def delete_archived(conn, archived):
    for table, columns in sorted(archived.items(), reverse=True):
        conn.execute(sql.SQL("""
            DELETE FROM public.{t} t WHERE EXISTS(SELECT FROM physical_delete d WHERE {match})
        """).format(t=sql.Identifier(table), match=child_match(columns)))
    conn.execute("DELETE FROM public.places p USING physical_delete d WHERE p.id=d.id")


def allocate_targets(conn):
    if conn.execute("""
        SELECT EXISTS(SELECT FROM physical_seed s LEFT JOIN physical_candidates m USING(archive_id) WHERE m.id IS NULL)
    """).fetchone()[0]:
        allocator = conn.execute("""
            SELECT n.nspname,c.relname,p.seqincrement,p.seqcache,p.seqcycle
            FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace JOIN pg_sequence p ON c.oid=p.seqrelid
            WHERE c.oid=pg_get_serial_sequence('public.places','id')::regclass
        """).fetchone()
        require(allocator is not None and allocator[2:] == (1, 1, False))
        seq = sql.Identifier(*allocator[:2])
        last, called = conn.execute(sql.SQL("SELECT last_value,is_called FROM {}").format(seq)).fetchone()
        maximum = conn.execute("SELECT coalesce(max(id),0) FROM public.places").fetchone()[0]
        if last + int(called) <= maximum:
            conn.execute(sql.SQL("ALTER SEQUENCE {} RESTART WITH {}").format(seq, sql.Literal(maximum + 1)))
    conn.execute("""
        CREATE TEMP TABLE physical_targets ON COMMIT DROP AS
        SELECT s.archive_id,coalesce(m.id,nextval(pg_get_serial_sequence('public.places','id'))) AS id,
               m.id IS NULL AS new
        FROM physical_seed s LEFT JOIN physical_candidates m USING(archive_id)
    """)
    conn.execute("ALTER TABLE physical_targets ADD PRIMARY KEY(archive_id)")
    conn.execute("CREATE UNIQUE INDEX ON physical_targets(id)")


def active_ids_digest(conn, country):
    return conn.execute("""
        SELECT count(*), md5(string_agg(id::text,',' ORDER BY id))
        FROM public.places WHERE country=%s AND active AND merged_into_id IS NULL
    """, (country,)).fetchone()


def load_new_places(conn, code, tables):
    # 신규 항목은 승격과 같은 출처 필드를 사용한다. 검증되지 않은 모델 결과는 복제하지 않는다.
    conn.execute("""
        INSERT INTO public.places(id,name,name_ko,address,latitude,longitude,category,region,country,
          source,fsq_place_id,wikidata_id,wikidata_sitelinks,place_role,cuisine,tags,active,tourapi_content_id)
        SELECT t.id,s.name,s.name_ko,s.address,s.latitude,s.longitude,s.category,s.region,%s,
          s.source,s.fsq,s.wd,s.sitelinks,s.role,s.cuisine,ARRAY(SELECT jsonb_array_elements_text(s.tags)),true,
          CASE WHEN s.source_ref ~ '^tourapi:[0-9]+$' THEN split_part(s.source_ref,':',2) END
        FROM physical_targets t JOIN physical_seed s USING(archive_id) WHERE t.new
    """, (code,))
    if "place_source_refs" in tables:
        conn.execute("""
            INSERT INTO public.place_source_refs(source,source_record_id,place_id)
            SELECT split_part(s.source_ref,':',1),substring(s.source_ref FROM position(':' IN s.source_ref)+1),t.id
            FROM physical_targets t JOIN physical_seed s USING(archive_id)
            WHERE t.new AND s.source_ref ~ '^(fsq|tourapi|overture|osm):.+$'
        """)


def set_pin(conn, code, pin, receipt):
    if pin is None:
        conn.execute("DELETE FROM public.place_catalog_releases WHERE country=%s", (code,))
    else:
        conn.execute("""
            INSERT INTO public.place_catalog_releases(country,generation,sha256,object_version,physical_receipt)
            VALUES(%s,%s,%s,%s,%s)
            ON CONFLICT (country) DO UPDATE SET generation=excluded.generation,sha256=excluded.sha256,
              object_version=excluded.object_version,physical_receipt=excluded.physical_receipt,changed_at=now()
        """, (code, *pin, Jsonb(receipt) if receipt is not None else None))


def install(conn, spec, catalog, selection, undo, release):
    from pipeline import core_rebuild as core

    validate_spec(spec)
    require(digest_records(undo) == spec["backup"])
    code = spec["country"]
    pin = (spec["generation"], spec["catalog"], spec["catalog_version"])
    with conn.transaction():
        tables = lock_physical(conn, code)
        current = current_pin(conn, code)
        if current and current[:3] == pin:
            require(current[3] and current[3]["release"] == release)
            require(tuple(current[3]["active_ids"]) == active_ids_digest(conn, code))
            return "UNCHANGED"
        require(not current or current[0] < pin[0])
        require(country_baseline(conn, code) == spec["baseline"])
        # 잠금 아래에서는 아카이브를 다시 압축하지 않고 원본 레코드 지문만 확인한다.
        archive_digest = hashlib.sha256()
        counts, refs, previous, archived = build(conn, spec, catalog, selection, archive_digest.update)
        require(archive_digest.hexdigest() == spec["archive_content"])
        require(previous == undo and previous["prior_pin"] == spec["previous_pin"])
        require(counts == spec["physical_counts"] and refs == spec["physical_references"])
        before = core.user_ref_counts(conn)
        require(digest_records(before) == spec["references"])
        allocate_targets(conn)
        delete_archived(conn, archived)
        conn.execute("""
            UPDATE public.places p SET active=f.selected,deactivated_at=CASE WHEN f.selected THEN NULL ELSE now() END,
              deactivated_reason=f.release_reason
            FROM physical_flags f WHERE p.id=f.id
        """)
        physical_tourapi.patch(conn, undo.get("tourapi_quarantine", []),
                               conn.execute("SELECT to_jsonb(now())").fetchone()[0])
        load_new_places(conn, code, tables)
        actual = active_ids_digest(conn, code)
        expected_count, expected_sha, differences = conn.execute("""
            WITH wanted AS (
                SELECT id FROM physical_targets
                UNION ALL SELECT p.id FROM physical_mapping_held h JOIN places p USING(id)
                          WHERE p.country=%s AND p.active AND p.merged_into_id IS NULL
            ), active AS (
                SELECT id FROM places WHERE country=%s AND active AND merged_into_id IS NULL
            )
            SELECT count(*),md5(string_agg(id::text,',' ORDER BY id)),
                EXISTS((SELECT id FROM wanted EXCEPT SELECT id FROM active)
                       UNION ALL (SELECT id FROM active EXCEPT SELECT id FROM wanted))
            FROM wanted
        """, (code, code)).fetchone()
        require(not differences and actual == (expected_count, expected_sha))
        require(core.user_ref_counts(conn) == before)
        inserted = [row[0] for row in conn.execute("SELECT id FROM physical_targets WHERE new ORDER BY id")]
        require(len(inserted) == counts["inserted"])
        reviews = mapping_resolutions(spec)
        withheld = sorted(row["source_ref"] for row in reviews if row["keep_id"] is None)
        resolved = {row["source_ref"]: row["keep_id"] for row in reviews if row["keep_id"] is not None}
        set_pin(conn, code, pin, dict(release=release, archive=spec["archive"],
                archive_version=spec["archive_version"], active_ids=list(actual), inserted=inserted,
                mapping_held_ids=undo.get("mapping_held_ids", []), mapping_held_source_refs=withheld,
                mapping_resolved_refs=resolved,
                held_tourapi_keys=sorted(row["content_id"] for row in spec.get("tourapi_quarantine", [])
                                         if row["disposition"] == "unresolved_binding")))
    return "APPLIED"


def read_archive(conn, path, code, archived):
    conn.execute("CREATE TEMP TABLE physical_archive(entry jsonb NOT NULL) ON COMMIT DROP")
    with gzip.open(path, "rb") as archive:
        require(json.loads(archive.readline(256)) == dict(format=1, country=code))
        # capture_archive writes a single COPY CSV field per record. COPY handles escaping and newlines.
        with conn.cursor().copy("COPY physical_archive FROM STDIN WITH CSV") as copy:
            while block := archive.read(1024 * 1024):
                copy.write(block)
    require(not conn.execute("""
        SELECT EXISTS(SELECT FROM physical_archive
        WHERE entry->>0 IS NULL OR NOT (entry->>0=ANY(%s))
        OR jsonb_typeof(entry->1) IS DISTINCT FROM 'object'
        OR (entry->>0='places' AND entry->1->>'country' IS DISTINCT FROM %s))
    """, (["places", *archived], code)).fetchone()[0])
    conn.execute("""
        CREATE TEMP TABLE physical_archived_ids ON COMMIT DROP AS
        SELECT (entry->1->>'id')::bigint AS id FROM physical_archive WHERE entry->>0='places'
    """)
    conn.execute("ALTER TABLE physical_archived_ids ADD PRIMARY KEY(id)")
    for table, columns in archived.items():
        conditions = sql.SQL(" OR ").join(sql.SQL("a.id=(entry->1->>{})::bigint").format(sql.Literal(c)) for c in columns)
        require(not conn.execute(sql.SQL("""
            SELECT EXISTS (SELECT FROM physical_archive WHERE entry->>0=%s AND NOT EXISTS(
              SELECT FROM physical_archived_ids a WHERE {}))
        """).format(conditions), (table,)).fetchone()[0])
    return conn.execute("SELECT count(*) FROM physical_archived_ids").fetchone()[0]


def restore_archived(conn, archived):
    for table in ("places", *sorted(archived)):
        conn.execute(sql.SQL("""
            INSERT INTO public.{t} OVERRIDING SYSTEM VALUE
            SELECT restored.*
            FROM physical_archive AS archive
            CROSS JOIN LATERAL jsonb_populate_record(NULL::public.{t},archive.entry->1) AS restored
            WHERE archive.entry->>0=%s
        """).format(t=sql.Identifier(table)), (table,))


def release_promoted_fsq_keys(conn, country):
    conn.execute("""
        CREATE TEMP TABLE physical_promoted_aliases ON COMMIT DROP AS
        SELECT p.id AS new_id,(a.entry->1->>'id')::bigint AS archive_id,p.fsq_place_id AS source_key,
               (p.country=%s AND p.active AND p.merged_into_id IS NULL
                 AND p.created_at>=r.changed_at AND p.xmin::text<>r.xmin::text
                 AND p.source IN ('fsq','foursquare') AND a.entry->1->>'source' IN ('fsq','foursquare')
                 AND a.entry->1->>'merged_into_id' IS NULL AND (a.entry->1->>'active')::boolean
                 AND p.name=a.entry->1->>'name' AND p.category=a.entry->1->>'category'
                 AND p.latitude=(a.entry->1->>'latitude')::numeric AND p.longitude=(a.entry->1->>'longitude')::numeric
                 AND EXISTS (SELECT FROM place_source_refs s WHERE s.place_id=p.id
                              AND s.source IN ('fsq','foursquare') AND s.source_record_id=p.fsq_place_id)
                 AND NOT EXISTS (SELECT FROM places child WHERE child.merged_into_id=p.id)) AS same_place
        FROM physical_archive a JOIN places p ON p.fsq_place_id=a.entry->1->>'fsq_place_id'
        JOIN place_catalog_releases r ON r.country=%s WHERE a.entry->>0='places'
    """,(country,country))
    if conn.execute("SELECT EXISTS (SELECT FROM physical_promoted_aliases WHERE same_place IS DISTINCT FROM true)").fetchone()[0]:
        raise PhysicalIdentityMismatch('unproven_fsq_identity_during_rollback')
    if conn.execute("""
        SELECT EXISTS (SELECT FROM physical_archive a JOIN place_source_refs s
          ON s.source=a.entry->1->>'source' AND s.source_record_id=a.entry->1->>'source_record_id'
          WHERE a.entry->>0='place_source_refs')
    """).fetchone()[0]:
        raise PhysicalIdentityMismatch('occupied_source_reference_during_rollback')
    conn.execute("""
        UPDATE places p SET fsq_place_id=NULL FROM physical_promoted_aliases a
        WHERE p.id=a.new_id AND p.fsq_place_id=a.source_key
    """)


def link_promoted_aliases(conn):
    return conn.execute("""
        UPDATE places p SET active=false,merged_into_id=a.archive_id,merge_relation='SAME',
          deactivated_at=now(),deactivated_reason='catalog'
        FROM physical_promoted_aliases a WHERE p.id=a.new_id
    """).rowcount


def preserve_new_references(conn, archived, txid):
    # Post-release source/image/fact writes belong to the new place and must outlive this rollback.
    for table, columns in archived.items():
        for column in columns:
            predicate = sql.SQL(" WHERE xmin::text IS DISTINCT FROM %s") if table == "place_source_refs" else sql.SQL("")
            conn.execute(sql.SQL("""
                DELETE FROM physical_new n USING
                  (SELECT {c} AS id FROM public.{t}{predicate}) r WHERE r.id=n.id
            """).format(t=sql.Identifier(table), c=sql.Identifier(column), predicate=predicate),
                (txid,) if table == "place_source_refs" else None)
    conn.execute("""
        WITH RECURSIVE keep(id) AS (
          SELECT p.merged_into_id FROM public.places p
          WHERE p.merged_into_id IS NOT NULL AND NOT EXISTS(SELECT FROM physical_new x WHERE x.id=p.id)
          UNION
          SELECT p.merged_into_id FROM public.places p JOIN keep k USING(id) WHERE p.merged_into_id IS NOT NULL
        )
        DELETE FROM physical_new n USING keep WHERE n.id=keep.id
    """)


def rollback(conn, spec, archive, undo, release, *, isolated_statement_timeout_ms=None):
    from pipeline import core_rebuild as core

    validate_spec(spec)
    require(digest_records(undo) == spec["backup"])
    require(report_bundle.checksum(archive) == spec["archive"])
    require(archive_content(archive) == spec["archive_content"])
    require(undo["prior_pin"] == spec["previous_pin"])
    country = spec["country"]
    # On the full fixture the set-based place insert took 266 seconds with HNSW maintained.
    # Keep the lock and other SQL limits; widen only archive inserts within the rollback allowance.
    archive_insert_timeout_ms = 480_000
    with conn.transaction():
        tables = lock_physical(conn, country)
        if isolated_statement_timeout_ms is not None:
            require(type(isolated_statement_timeout_ms) is int and 0 < isolated_statement_timeout_ms <= 600_000)
            require(conn.info.host.startswith('shg-p6-review-') and conn.info.dbname == 'trip')
            archive_insert_timeout_ms = min(archive_insert_timeout_ms, isolated_statement_timeout_ms)
        archived = protection_scope(conn, tables)
        current = current_pin(conn, country)
        require(current is not None and current[:3] == (spec["generation"], spec["catalog"], spec["catalog_version"]))
        installed, txid = current[3:]
        require(installed and installed["release"] == release)
        require(installed["archive"] == spec["archive"] and installed["archive_version"] == spec["archive_version"])
        before = core.user_ref_counts(conn)
        protect(conn, tables, country)
        count = read_archive(conn, archive, country, archived)
        require(count == spec["physical_counts"]["deleted"])
        conn.execute("""
            CREATE TEMP TABLE physical_new ON COMMIT DROP AS
            SELECT p.id FROM public.places p WHERE p.id=ANY(%s)
              AND p.country=%s AND p.xmin::text=%s
              AND NOT EXISTS(SELECT FROM physical_refs r WHERE r.id=p.id)
        """, (installed["inserted"], country, txid))
        conn.execute("ALTER TABLE physical_new ADD PRIMARY KEY(id)")
        preserve_new_references(conn, archived, txid)
        if "place_source_refs" in archived:
            conn.execute("""DELETE FROM public.place_source_refs r USING physical_new n
                WHERE r.place_id=n.id AND r.xmin::text=%s""", (txid,))
        conn.execute("DELETE FROM public.places p USING physical_new n WHERE p.id=n.id")
        if 'place_source_refs' in archived:
            release_promoted_fsq_keys(conn,country)
        regular_timeout = conn.execute("SHOW statement_timeout").fetchone()[0]
        conn.execute("SELECT set_config('statement_timeout',%s,true)", (f"{archive_insert_timeout_ms}ms",))
        restore_archived(conn, archived)
        conn.execute("SELECT set_config('statement_timeout',%s,true)", (regular_timeout,))
        if 'place_source_refs' in archived:
            link_promoted_aliases(conn)
        release_time = conn.execute("SELECT to_jsonb(changed_at) FROM public.place_catalog_releases WHERE country=%s",
                                    (country,)).fetchone()[0]
        physical_tourapi.patch(conn, undo.get("tourapi_quarantine", []), release_time, rollback=True)
        touched = conn.execute("""
            UPDATE public.places p SET active=f.active,deactivated_at=f.deactivated_at,deactivated_reason=f.deactivated_reason
            FROM jsonb_to_recordset(%s) AS f(id bigint,active boolean,deactivated_at timestamptz,
                   deactivated_reason text,selected boolean,release_reason text)
            CROSS JOIN public.place_catalog_releases r
            WHERE p.id=f.id AND p.country=%s AND r.country=p.country
              AND p.active=f.selected
              AND p.deactivated_at IS NOT DISTINCT FROM CASE WHEN f.selected THEN NULL ELSE r.changed_at END
              AND p.deactivated_reason IS NOT DISTINCT FROM CASE WHEN f.selected THEN NULL
                 ELSE coalesce(f.release_reason,'catalog') END
        """, (Jsonb(undo["flags"]), country)).rowcount
        require(touched == spec["physical_counts"]["changed"])
        require(core.user_ref_counts(conn) == before)
        set_pin(conn, country, undo["prior_pin"], undo["prior_receipt"])


if __name__ == "__main__":
    import argparse
    import os

    import psycopg

    parser = argparse.ArgumentParser(description=prepare.__doc__)
    for arg in ("manifest", "catalog", "selection", "output"):
        parser.add_argument(arg, type=Path)
    args = parser.parse_args()
    manifest = json.loads(args.manifest.read_bytes())
    with psycopg.connect(os.environ["PLACE_RELEASE_DSN"], autocommit=True, connect_timeout=5) as connection:
        # 실제 적용은 ECS 작업 정의의 단계 승인을 거친다. 이 명령은 격리 준비에만 사용한다.
        require(re.fullmatch(r"trip_core_rebuild_[a-z0-9_]+", connection.info.dbname))
        try:
            print(encode(prepare(connection, manifest, args.catalog, args.selection, args.output)).decode())
        except PhysicalIdentityMismatch as error:
            print(encode({"status": "BLOCKED", "reason": str(error)}).decode())
            raise SystemExit(1) from None
