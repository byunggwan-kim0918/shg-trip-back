"""Plan the active PostgreSQL core and build a versioned serving Parquet for one country."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile

import duckdb
import psycopg
from psycopg import sql

from . import names
from .catalog import SERVING_ROW_GROUP_SIZE

TARGETS = Path(__file__).resolve().parent.parent / "countries" / "core-targets.json"
LOCAL = {"127.0.0.1", "::1", "localhost"}
ISO = re.compile(r"[A-Z]{2}")
ISOLATED_DB = re.compile(r"trip_core_rebuild_[a-z0-9_]+")
TRUSTED = ("OFFICIAL", "TOURISM", "OPEN_DATA")
USER_LINKS = (("itinerary_steps", "place_id"), ("alternative_options", "place_id"),
              ("itineraries", "cover_place_id"), ("user_place_wishlists", "place_id"))


def target_for(country, path=TARGETS):
    policy = json.loads(path.read_text(encoding="utf-8"))
    target = policy["targets"].get(country, policy["default_target"])
    if type(target) is not int or target < 1:
        raise ValueError(f"{country}: invalid active place target")
    return target


def has_relation(conn, name):
    return conn.execute("SELECT to_regclass(%s) IS NOT NULL", (name,)).fetchone()[0]


def configure_transaction(conn, apply):
    db, client, server = conn.execute("SELECT current_database(), inet_client_addr(), inet_server_addr()").fetchone()
    if apply and (not ISOLATED_DB.fullmatch(db) or conn.info.host not in LOCAL or client is None or server is None):
        raise ValueError("apply requires an isolated local trip_core_rebuild_* database")
    conn.execute("SET LOCAL max_parallel_workers_per_gather=0")
    conn.execute("SET LOCAL lock_timeout='5s'")
    conn.execute("SET LOCAL statement_timeout='180s'")
    return db


def plan_query(conn):
    refs = [sql.SQL("SELECT {col} AS id FROM {table} WHERE {col} IS NOT NULL").format(
        col=sql.Identifier(column), table=sql.Identifier(table))
        for table, column in USER_LINKS if has_relation(conn, table)]
    references = sql.SQL(" UNION ").join(refs) if refs else sql.SQL("SELECT NULL::bigint AS id WHERE false")
    claims = sql.SQL("""
        SELECT c.place_id, count(DISTINCT c.field) FILTER (
            WHERE c.field IN ('opening_hours','seasonal_hours','menu','admission_fee','accessibility','check_in')
        ) AS supported_fields,
        coalesce(bool_or(c.field = 'listing_status'
            AND lower(c.value->>'status') IN ('closed','permanently_closed')
            AND c.value->>'from' IS NULL AND c.value->>'through' IS NULL), false)
            AND NOT coalesce(bool_or(c.field = 'listing_status'
                AND lower(c.value->>'status') IN ('open','reopened')), false) AS closed
        FROM place_fact_claims c JOIN places p ON p.id=c.place_id
        WHERE p.country=%(country)s AND c.superseded_at IS NULL
          AND c.source_kind=ANY(%(trusted)s)
          AND lower(coalesce(c.value->>'stale', 'false')) <> 'true'
          AND lower(coalesce(c.value->>'partial', 'false')) <> 'true'
          AND (c.field <> 'listing_status' OR (
                coalesce(c.value->>'scope', '') IN ('', 'place', 'regular_visit')
                AND btrim(coalesce(c.value->>'condition', '')) = ''
                AND lower(coalesce(c.value->>'seasonal', 'false')) <> 'true'))
        GROUP BY c.place_id
    """) if has_relation(conn, "place_fact_claims") else sql.SQL(
        "SELECT NULL::bigint AS place_id, 0 AS supported_fields, false AS closed WHERE false")
    if has_relation(conn, "place_quality_holds"):
        scoped = conn.execute("""SELECT EXISTS (SELECT 1 FROM information_schema.columns
            WHERE table_schema='public' AND table_name='place_quality_holds' AND column_name='scope')""").fetchone()[0]
        holds = sql.SQL("SELECT place_id FROM place_quality_holds WHERE scope='place'" if scoped else
                        "SELECT place_id FROM place_quality_holds")
    else:
        holds = sql.SQL("SELECT NULL::bigint AS place_id WHERE false")
    return sql.SQL("""
        WITH user_refs AS ({references}), referenced AS (
            SELECT DISTINCT coalesce(p.merged_into_id,p.id) AS id FROM user_refs u JOIN places p ON p.id=u.id
        ), claims AS ({claims}), held AS ({holds}),
        scored AS (
            SELECT p.id, p.country, p.region, p.source, p.active, p.deactivated_reason, r.id IS NOT NULL AS referenced,
                   p.enriched_at IS NOT NULL AS enriched,
                   (p.embedding IS NOT NULL AND vector_dims(p.embedding)=768 AND l2_norm(p.embedding)>0) AS embedded,
                   CASE WHEN coalesce(c.closed,false) THEN 'closure_evidence'
                        WHEN h.place_id IS NOT NULL THEN 'place_hold'
                        WHEN NOT p.active AND p.deactivated_reason='policy' THEN 'inactive_policy'
                        WHEN p.latitude NOT BETWEEN -90 AND 90 OR p.longitude NOT BETWEEN -180 AND 180
                             OR (p.latitude=0 AND p.longitude=0) THEN 'coordinate'
                        WHEN length(trim(p.name))=0 OR length(trim(p.region))=0 THEN 'name_or_region'
                        ELSE 'eligible' END AS reason,
                   coalesce(nullif(p.place_role,''), 'OTHER') AS role,
                   CASE
                       -- 공항 내부 탑승구가 터미널로 분류돼도 지역의 공항 대표를 대신하지 않는다.
                       WHEN p.place_role='TRANSIT'
                           AND p.category ~* '> ((International|Domestic|Regional) )?Airport$' THEN 'airport'
                       WHEN p.place_role='TRANSIT' AND p.category ~* '> (Train Station|Railway Station|Rail Station)$'
                            THEN 'rail'
                       WHEN p.place_role='TRANSIT' AND p.category ~* '> (Port|Passenger Port|Ferry Terminal)$' THEN 'ferry'
                   END AS transport_gateway,
                   ((p.active OR p.deactivated_reason='catalog') AND h.place_id IS NULL AND NOT coalesce(c.closed, false)
                    AND p.latitude BETWEEN -90 AND 90 AND p.longitude BETWEEN -180 AND 180
                    AND (p.latitude <> 0 OR p.longitude <> 0)
                    AND length(trim(p.name)) > 0 AND length(trim(p.region)) > 0) IS TRUE AS valid,
                   (CASE WHEN p.last_candidate_at IS NOT NULL THEN 16 ELSE 0 END
                    + CASE WHEN p.opening_hours_source IN ('official','site','tourism')
                                AND nullif(p.opening_hours,'') IS NOT NULL THEN 12 ELSE 0 END
                    + 6 * least(coalesce(c.supported_fields,0), 5)
                    + 4 * least(coalesce(p.traveler_fame, 0), 5)
                    + 3 * ln(1 + greatest(coalesce(p.wikidata_sitelinks,0),0))
                    + 2 * ln(1 + greatest(coalesce(p.user_rating_count,0),0))
                    + CASE WHEN coalesce(p.missing_runs,0) > 0 THEN -10 ELSE 0 END
                    + CASE WHEN nullif(trim(p.address),'') IS NOT NULL THEN 2 ELSE 0 END) AS score
            FROM places p LEFT JOIN referenced r ON r.id=p.id LEFT JOIN claims c ON c.place_id=p.id
            LEFT JOIN held h ON h.place_id=p.id
            WHERE p.country=%(country)s AND p.merged_into_id IS NULL
              AND (p.active OR p.deactivated_reason IN ('catalog','policy'))
        ), ranked AS (
            SELECT scored.*,
                   row_number() OVER (PARTITION BY region, role
                       ORDER BY referenced DESC, score DESC, id) AS regional_rank,
                   row_number() OVER (PARTITION BY region, role, source
                       ORDER BY referenced DESC, score DESC, id) AS source_rank,
                   row_number() OVER (PARTITION BY region, transport_gateway
                       ORDER BY referenced DESC, (source = 'gateway') DESC NULLS LAST, score DESC, id) AS gateway_rank
            FROM scored WHERE valid AND (role <> 'NOT_VISITABLE' OR referenced)
        ), prioritized AS (
            SELECT ranked.*, (referenced OR (transport_gateway IS NOT NULL AND gateway_rank = 1)) AS protected
            FROM ranked
        ), core AS (
            SELECT id FROM prioritized
            ORDER BY protected DESC, referenced DESC, (regional_rank <= 8) DESC,
                     score + CASE WHEN source_rank <= 3 AND regional_rank <= 20 THEN 3 ELSE 0 END DESC,
                     regional_rank, id
            LIMIT greatest(%(target)s, (SELECT count(*) FROM prioritized WHERE protected))
        )
        SELECT scored.*, core.id IS NOT NULL AS selected
        FROM scored LEFT JOIN core USING (id)
    """).format(references=references, claims=claims, holds=holds)


def _links(conn):
    if not has_relation(conn, "place_source_refs"):
        return sql.SQL("ARRAY[]::text[]")
    return sql.SQL("""ARRAY(SELECT s.source || ':' || s.source_record_id FROM place_source_refs s
                      WHERE s.place_id=p.id ORDER BY s.source,s.source_record_id)""")


def _tail_rows(conn):
    evidence = sql.SQL("""
        SELECT c.place_id, jsonb_agg(jsonb_build_object('field',c.field,'value',c.value,
           'source_kind',c.source_kind,'method',c.method,'observed_at',c.observed_at,
           'evidence',CASE WHEN c.method='reviewed' THEN c.evidence END,
           'source_ref',CASE WHEN c.method='reviewed' THEN c.source_ref
                             ELSE split_part(split_part(c.source_ref,'?',1),'#',1) END)
           ORDER BY c.field,c.source_ref,c.id)::text AS claims
        FROM place_fact_claims c JOIN places x ON x.id=c.place_id
        WHERE x.country=%(country)s AND c.source_kind=ANY(%(trusted)s) AND c.superseded_at IS NULL
          AND lower(coalesce(c.value->>'stale','false')) <> 'true'
          AND lower(coalesce(c.value->>'partial','false')) <> 'true'
        GROUP BY c.place_id
    """) if has_relation(conn, "place_fact_claims") else sql.SQL(
        "SELECT NULL::bigint AS place_id, NULL::text AS claims WHERE false")
    fingerprints = conn.execute("""SELECT column_name FROM information_schema.columns
        WHERE table_schema='public' AND table_name='places'
          AND column_name IN ('enrich_input_fp','embedding_text_fp')""").fetchall()
    present = {column for column, in fingerprints}
    enrich_fp = sql.SQL("p.enrich_input_fp" if "enrich_input_fp" in present else "NULL::text")
    vector_fp = sql.SQL("p.embedding_text_fp" if "embedding_text_fp" in present else "NULL::text")
    return sql.SQL("""
        SELECT p.id AS archive_place_id,p.name,p.name_ko,p.address,
               p.latitude::float8 AS latitude,p.longitude::float8 AS longitude,
               p.category,p.region,p.country,
               CASE p.source WHEN 'foursquare' THEN 'fsq' ELSE coalesce(p.source,'legacy') END AS source,
               p.fsq_place_id,p.wikidata_id,p.wikidata_sitelinks,p.place_role,p.cuisine,p.description,
               p.opening_hours,p.opening_hours_source,
               to_json(coalesce(p.tags,ARRAY[]::text[]))::text AS tags_json,
               CASE WHEN plan.valid AND NOT plan.selected AND plan.embedded
                    THEN p.embedding::text END AS embedding,
               p.updated_at::text AS place_updated_at, p.enriched_at::text AS enriched_at,
               {enrich_fp} AS enrich_input_fp,{vector_fp} AS embedding_text_fp,
               coalesce(e.claims, '[]') AS recognized_evidence_json,
               CASE WHEN plan.valid THEN 'eligible' ELSE 'held' END AS listing_state,
               p.wikidata_matched_at IS NOT NULL AS wikidata_checked,
               coalesce(CASE WHEN p.fsq_place_id IS NOT NULL THEN 'fsq:' || p.fsq_place_id END,
                        CASE WHEN p.tourapi_content_id IS NOT NULL THEN 'tourapi:' || p.tourapi_content_id END,
                        refs.items[1], 'pg-place:' || p.id::text) AS source_ref,
               to_json(refs.items)::text AS refs_json,
               coalesce(aliases.names, '[]') AS aliases_json,
               plan.valid,plan.selected
        FROM plan JOIN places p USING (id)
        CROSS JOIN LATERAL (SELECT {links} AS items) refs
        LEFT JOIN ({evidence}) e ON e.place_id=p.id
        LEFT JOIN (
            SELECT q.merged_into_id, json_agg(q.name ORDER BY q.id)::text AS names
            FROM places q WHERE q.country=%(country)s AND q.merged_into_id IS NOT NULL AND q.merge_relation='SAME'
            GROUP BY q.merged_into_id
        ) aliases ON aliases.merged_into_id=p.id
    """).format(links=_links(conn), evidence=evidence, enrich_fp=enrich_fp, vector_fp=vector_fp)


def export_catalog(conn, plan, params, national, out):
    with tempfile.TemporaryDirectory(dir=out.parent) as staging:
        csv_path = Path(staging) / "postgres.csv"
        command = sql.SQL("COPY (WITH plan AS ({plan}) {rows}) TO STDOUT (FORMAT CSV, HEADER)")
        with csv_path.open("wb") as file:
            with conn.cursor().copy(command.format(plan=plan, rows=_tail_rows(conn)), params) as copy:
                for block in copy:
                    file.write(block)
        with duckdb.connect(config={"threads": 1, "memory_limit": "2GB", "temp_directory": staging}) as duck:
            duck.create_function("exact_key", names.exact_key, ["VARCHAR"], "VARCHAR", null_handling="special")
            duck.create_function("bare_key", names.bare_key, ["VARCHAR"], "VARCHAR", null_handling="special")
            duck.execute("""
                CREATE TEMP TABLE reviewed AS FROM read_csv(?, header=true, types={
                    'archive_place_id':'BIGINT','latitude':'DOUBLE','longitude':'DOUBLE',
                    'fsq_place_id':'VARCHAR','wikidata_id':'VARCHAR','wikidata_sitelinks':'INTEGER',
                    'name_ko':'VARCHAR','embedding':'VARCHAR','tags_json':'VARCHAR',
                    'opening_hours':'VARCHAR','opening_hours_source':'VARCHAR',
                    'refs_json':'VARCHAR','aliases_json':'VARCHAR','wikidata_checked':'BOOLEAN',
                    'place_updated_at':'VARCHAR','enriched_at':'VARCHAR','enrich_input_fp':'VARCHAR',
                    'embedding_text_fp':'VARCHAR','recognized_evidence_json':'VARCHAR',
                    'selected':'BOOLEAN','valid':'BOOLEAN'})
            """, (str(csv_path),))
            duck.execute("""
                CREATE TEMP TABLE disputed_refs AS
                SELECT ref FROM reviewed r
                CROSS JOIN unnest(list_distinct(list_prepend(r.source_ref,r.refs_json::VARCHAR[]))) x(ref)
                GROUP BY ref HAVING count(*)>1
            """)
            duck.execute("""
                CREATE TEMP TABLE eligible AS
                SELECT r.* EXCLUDE(tags_json, refs_json, aliases_json, valid, selected, source_ref),
                       CASE WHEN list_contains(disputed.refs,r.source_ref) THEN 'pg-place:'||archive_place_id::VARCHAR
                            ELSE r.source_ref END AS source_ref,
                       selected AS in_postgres_core,
                       exact_key(name) AS name_key, bare_key(name) AS bare_key,
                       exact_key(name_ko) AS name_ko_key, tags_json::VARCHAR[] AS tags,
                       list_filter(refs_json::VARCHAR[], ref -> ref <> r.source_ref
                                   AND NOT list_contains(disputed.refs,ref)) AS member_refs,
                       list_filter(list_distinct(list_prepend(r.source_ref,refs_json::VARCHAR[])),
                                   ref -> list_contains(disputed.refs,ref)) AS conflicting_source_refs,
                       list_distinct(list_transform(aliases_json::VARCHAR[], item -> exact_key(item))) AS alias_keys
                FROM reviewed r CROSS JOIN (SELECT coalesce(list(ref),[]::VARCHAR[]) AS refs FROM disputed_refs) disputed
                WHERE valid
            """)
            extra = ""
            overlap = {"input": 0, "linked_valid": 0, "blocked": 0, "postgres_only_by_source": None}
            if national:
                duck.execute("CREATE TEMP TABLE national AS FROM read_parquet(?) WHERE country=?", (str(national), params["country"]))
                if duck.execute("SELECT count(*) FROM national").fetchone()[0] == 0:
                    raise ValueError("national Parquet has no rows for the requested country")
                duck.execute("""
                    CREATE TEMP TABLE covered AS
                    SELECT n.country,n.source_ref, bool_or(r.valid) AS valid FROM national n
                    CROSS JOIN unnest(list_prepend(n.source_ref,coalesce(n.member_refs,[]))) k(ref)
                    JOIN (SELECT country, valid, unnest(list_prepend(source_ref,refs_json::VARCHAR[])) AS ref
                          FROM reviewed UNION ALL SELECT country,true,source_ref FROM eligible
                         ) r ON r.country=n.country AND r.ref=k.ref
                    GROUP BY n.country,n.source_ref
                """)
                overlap["input"], overlap["linked_valid"], overlap["blocked"], overlap["postgres_only_by_source"] = duck.execute("""
                    WITH native_refs AS (
                        SELECT DISTINCT unnest(list_prepend(source_ref,coalesce(member_refs,[]))) AS ref FROM national
                    ), linked_pg AS (
                        SELECT DISTINCT p.archive_place_id FROM reviewed p
                        CROSS JOIN unnest(list_prepend(p.source_ref,p.refs_json::VARCHAR[])) k(ref)
                        JOIN native_refs n ON n.ref=k.ref WHERE p.valid
                    )
                    SELECT (SELECT count(*) FROM national),count(*) FILTER(WHERE valid),
                           count(*) FILTER(WHERE NOT valid),
                           (SELECT count(*) FROM eligible)-(SELECT count(*) FROM linked_pg)
                    FROM covered
                """).fetchone()
                has_core = "in_postgres_core" in {row[0] for row in duck.execute("DESCRIBE national").fetchall()}
                projection = "n.* EXCLUDE (in_postgres_core)" if has_core else "n.*"
                extra = """UNION ALL BY NAME
                    SELECT """ + projection + """, false AS in_postgres_core
                    FROM national n ANTI JOIN covered USING(country,source_ref)"""
            duck.execute(f"""
                COPY (SELECT * FROM (SELECT * FROM eligible {extra})
                      ORDER BY region, floor(latitude / 0.05), longitude, source_ref)
                TO ? (FORMAT PARQUET, COMPRESSION ZSTD, ROW_GROUP_SIZE {SERVING_ROW_GROUP_SIZE})
            """, (str(out),))
            rows, archived, regions, core, distinct_refs = duck.execute("""SELECT count(*),count(archive_place_id),
                count(distinct region),count(*) FILTER (WHERE in_postgres_core),count(distinct source_ref)
                FROM read_parquet(?)""", (str(out),)).fetchone()
            if rows != distinct_refs:
                raise ValueError("full catalog contains duplicate or missing source references")
            exported = duck.execute("SELECT count(*) FROM eligible WHERE NOT in_postgres_core").fetchone()[0]
            overlap["catalog_only_by_source"] = overlap["input"] - overlap["linked_valid"] - overlap["blocked"]
            overlap["disputed_reference_keys"] = duck.execute("SELECT count(*) FROM disputed_refs").fetchone()[0]
            return rows, archived, regions, exported, core, overlap


def apply_plan(conn, params):
    changed = conn.execute("""
        UPDATE places p SET active=r.selected, deactivated_at=CASE WHEN r.selected THEN NULL ELSE now() END,
               deactivated_reason=CASE WHEN r.selected THEN NULL WHEN r.valid THEN 'catalog' ELSE 'policy' END
        FROM core_plan r WHERE p.id=r.id AND (
                 p.active IS DISTINCT FROM r.selected OR
                 (NOT r.selected AND NOT r.valid AND p.deactivated_reason='catalog'))
    """).rowcount
    remaining = conn.execute("""SELECT count(*) FROM places WHERE country=%(country)s
                                AND active AND merged_into_id IS NULL""", params).fetchone()[0]
    expected = conn.execute("SELECT count(*) FROM core_plan WHERE selected").fetchone()[0]
    if expected != remaining:
        raise ValueError("selected core does not match active representatives")
    return changed


def user_ref_counts(conn):
    counts = {}
    for table, column in USER_LINKS:
        if not has_relation(conn, table):
            continue
        query = sql.SQL("""
            SELECT count(*), count(*) FILTER (WHERE p.id IS NULL),
                   md5(string_agg(r.id::text||':'||r.{column}::text, ',' ORDER BY r.id))
            FROM {table} r LEFT JOIN places p ON p.id=r.{column} WHERE r.{column} IS NOT NULL
        """).format(table=sql.Identifier(table), column=sql.Identifier(column))
        count, orphans, checksum = conn.execute(query).fetchone()
        counts[table] = {"references": count, "orphans": orphans, "checksum": checksum}
    return counts


def dump_for_recovery(conn, command, path):
    with path.open("wb") as output, gzip.GzipFile(filename="", fileobj=output, mode="wb", compresslevel=1, mtime=0) as archive:
        with conn.cursor().copy(command) as copy:
            for block in copy:
                archive.write(block)


def compact_plan(conn, pending):
    """Remove exported rows that have no relational or known historical references."""
    conn.execute("""CREATE TEMP TABLE removable AS SELECT id FROM core_plan
                    WHERE valid AND NOT selected AND NOT referenced""")
    foreign = conn.execute("""
        SELECT n.nspname,t.relname,a.attname
        FROM pg_constraint c JOIN pg_class t ON t.oid=c.conrelid
        JOIN pg_namespace n ON n.oid=t.relnamespace
        JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum=c.conkey[1]
        JOIN pg_attribute p ON p.attrelid=c.confrelid AND p.attnum=c.confkey[1]
        WHERE c.contype='f' AND c.confrelid='places'::regclass AND p.attname='id'
          AND cardinality(c.conkey)=1 AND cardinality(c.confkey)=1
        UNION
        SELECT table_schema,table_name,column_name FROM information_schema.columns
        WHERE table_schema='public' AND data_type IN ('bigint','integer')
          AND column_name ~ '(^|_)place_id$'
    """).fetchall()
    for schema, table, column in foreign:
        if (schema, table, column) == ("public", "place_web_status", "place_id"):
            continue
        query = sql.SQL("DELETE FROM removable r USING {table} t WHERE t.{column}=r.id").format(
            table=sql.Identifier(schema, table), column=sql.Identifier(column))
        conn.execute(query)
    conn.execute("CREATE UNIQUE INDEX ON removable(id)")
    count = conn.execute("SELECT count(*) FROM removable").fetchone()[0]
    if not count:
        return 0
    dump_for_recovery(conn, """COPY (SELECT to_jsonb(p)::text FROM places p JOIN removable USING (id)
                               ORDER BY p.id) TO STDOUT (FORMAT CSV)""", pending / "removed-places.csv.gz")
    if has_relation(conn, "place_web_status"):
        dump_for_recovery(conn, """COPY (SELECT to_jsonb(w)::text FROM place_web_status w
                                   JOIN removable r ON r.id=w.place_id ORDER BY w.place_id) TO STDOUT (FORMAT CSV)""",
                          pending / "removed-web-status.csv.gz")
        conn.execute("DELETE FROM place_web_status w USING removable r WHERE w.place_id=r.id")
    # The self-FK checks the target of every delete; this index belongs only to the rebuild.
    conn.execute("CREATE INDEX core_rebuild_merged_fk ON places (merged_into_id) WHERE merged_into_id IS NOT NULL")
    removed = conn.execute("DELETE FROM places p USING removable r WHERE p.id=r.id").rowcount
    conn.execute("DROP INDEX core_rebuild_merged_fk")
    if removed != count:
        raise ValueError("recovery export and compacted row counts differ")
    return removed


def summarize(conn, plan, params):
    query = sql.SQL("""
        WITH plan AS ({plan})
        SELECT count(*) FILTER (WHERE active),count(*) FILTER (WHERE selected),
               count(*) FILTER (WHERE valid AND NOT selected),count(*) FILTER (WHERE NOT valid),
               count(*) FILTER (WHERE selected AND enriched),count(*) FILTER (WHERE selected AND embedded),
               count(*) FILTER (WHERE referenced),count(*) FILTER (WHERE referenced AND selected),
               count(DISTINCT region) FILTER (WHERE active),count(DISTINCT region) FILTER (WHERE selected)
        FROM plan
    """).format(plan=plan)
    keys = ("before", "selected", "valid_tail", "held", "selected_enriched", "selected_embedded",
            "referenced_representatives", "selected_referenced", "before_regions", "selected_regions")
    return dict(zip(keys, conn.execute(query, params).fetchone()))


def export_selection(conn, plan, params, path):
    command = sql.SQL("""COPY (WITH plan AS ({plan})
        SELECT id,region,role,source,active,selected,valid,reason,referenced,enriched,embedded,transport_gateway
        FROM plan ORDER BY id) TO STDOUT (FORMAT CSV, HEADER)""").format(plan=plan)
    with path.open("wb") as file, conn.cursor().copy(command, params) as rows:
        for block in rows:
            file.write(block)


def inventory(conn, country):
    keys = ("total", "active", "active_representatives", "same_alias", "part_of", "inactive",
            "inactive_policy", "catalog_only", "enriched", "embedding_768_nonzero", "places_table_bytes",
            "pgvector_index_bytes")
    row = conn.execute("""
        SELECT count(*),count(*) FILTER(WHERE active),count(*) FILTER(WHERE active AND merged_into_id IS NULL),
               count(*) FILTER(WHERE merge_relation='SAME'),count(*) FILTER(WHERE merge_relation='PART'),
               count(*) FILTER(WHERE NOT active),count(*) FILTER(WHERE NOT active AND deactivated_reason='policy'),
               count(*) FILTER(WHERE NOT active AND deactivated_reason='catalog'),count(enriched_at),
               count(*) FILTER(WHERE vector_dims(embedding)=768 AND l2_norm(embedding)>0),
               pg_relation_size('places'),coalesce((SELECT sum(pg_relation_size(i.indexrelid))
                 FROM pg_index i JOIN pg_class c ON c.oid=i.indexrelid
                 JOIN pg_am a ON a.oid=c.relam WHERE i.indrelid='places'::regclass AND a.amname IN ('hnsw','ivfflat')),0)
        FROM places WHERE country=%s
    """, (country,)).fetchone()
    return {key: int(value) for key, value in zip(keys, row)}


def file_hash(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def review(conn, country, out):
    """Publish a scheduled selection from a read-only PostgreSQL snapshot."""
    params = {"country": country, "target": target_for(country), "trusted": list(TRUSTED)}
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out.parent) as pending, conn.transaction():
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
        configure_transaction(conn, False)
        plan = plan_query(conn)
        result = summarize(conn, plan, params) | {
            "country": country, "target": params["target"], "mode": "report",
            "policy_sha256": file_hash(TARGETS),
            "selection_logic_sha256": file_hash(Path(__file__)),
        }
        selection = Path(pending) / "selection.csv"
        export_selection(conn, plan, params, selection)
        result["selection_sha256"] = file_hash(selection)
        os.link(selection, out / "selection.csv")
        return result


def run(args):
    if not ISO.fullmatch(args.country):
        raise ValueError("provide a two-letter uppercase country code")
    params = {"country": args.country, "target": target_for(args.country, args.policy), "trusted": list(TRUSTED)}
    if args.out.exists():
        raise FileExistsError(args.out)
    if args.compact_isolated and not args.apply_isolated:
        raise ValueError("compaction requires --apply-isolated")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.out.parent) as temp:
        pending = Path(temp)
        with psycopg.connect(os.environ["PLACE_CORE_DSN"], autocommit=True) as conn:
            mode = "READ WRITE" if args.apply_isolated else "READ ONLY"
            with conn.transaction():
                conn.execute(sql.SQL("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ " + mode))
                db = configure_transaction(conn, args.apply_isolated)
                if args.apply_isolated:
                    conn.execute("LOCK TABLE places IN SHARE ROW EXCLUSIVE MODE")
                plan = plan_query(conn)
                prior = inventory(conn, args.country)
                stats = summarize(conn, plan, params)
                if stats["before"] == 0:
                    raise ValueError("database has no active representatives for the requested country")
                if args.apply_isolated:
                    conn.execute(sql.SQL("CREATE TEMP TABLE core_plan AS ") + plan, params)
                    plan = sql.SQL("SELECT * FROM core_plan")
                path = pending / f"{args.country.lower()}.parquet"
                rows, archived, regions, exported, core, overlap = export_catalog(conn, plan, params, args.catalog, path)
                if exported != stats["valid_tail"] or core != stats["selected"]:
                    raise ValueError("full catalog does not cover the selected and unselected eligible representatives")
                selection = pending / "selection.csv"
                export_selection(conn, plan, params, selection)
                refs = user_ref_counts(conn)
                removed = compact_plan(conn, pending) if args.compact_isolated else 0
                changed = apply_plan(conn, params) if args.apply_isolated else 0
                if args.apply_isolated and user_ref_counts(conn) != refs:
                    raise ValueError("user place references changed")
                actual = inventory(conn, args.country) if args.apply_isolated else prior
        manifest = {
            **stats, "schema": 1, "country": args.country, "database": db, "target": params["target"],
            "mode": "isolated" if args.apply_isolated else "report", "updated": changed,
            "removed": removed, "user_refs": refs,
            "database_inventory_before": prior, "database_inventory_after": actual,
            "catalog_source_comparison": overlap, "catalog_scope": args.catalog_scope,
            "selection": {"name": selection.name, "sha256": file_hash(selection)},
            "policy_sha256": file_hash(args.policy),
            "selection_logic_sha256": file_hash(Path(__file__)),
            "input_catalog_sha256": file_hash(args.catalog) if args.catalog else None,
            "catalog": {"name": path.name, "rows": rows, "archived": archived, "regions": regions,
                        "bytes": path.stat().st_size, "sha256": file_hash(path)},
        }
        recovery = sorted(pending.glob("removed-*.csv.gz"))
        manifest["recovery"] = [{"name": f.name, "bytes": f.stat().st_size, "sha256": file_hash(f)} for f in recovery]
        (pending / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        if args.out.exists():
            raise FileExistsError(args.out)
        # Transfer the whole version; readers only see a manifest once its Parquet is complete.
        publish = pending / "publish"
        publish.mkdir()
        path.rename(publish / path.name)
        selection.rename(publish / selection.name)
        for file in recovery:
            file.rename(publish / file.name)
        (pending / "manifest.json").rename(publish / "manifest.json")
        publish.rename(args.out)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--country", required=True)
    parser.add_argument("--policy", default=TARGETS, type=Path)
    parser.add_argument("--catalog", type=Path)
    parser.add_argument("--catalog-scope", choices=("national_sources", "regional_sample", "postgres_snapshot"),
                        default="postgres_snapshot")
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--apply-isolated", action="store_true")
    parser.add_argument("--compact-isolated", action="store_true")
    print(json.dumps(run(parser.parse_args()), ensure_ascii=False))


if __name__ == "__main__":
    main()
