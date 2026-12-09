"""승인된 카탈로그로 한 나라의 장소를 비우고 선정본을 다시 적재한다."""

import gzip
import hashlib
import json
from pathlib import Path
import re

from psycopg import sql
from psycopg.types.json import Jsonb

from apply_release import country_baseline, digest_records, lock_writers, membership, require_idle_queue
from physical_handoff import catalog_counts, validate_fields
from report_worker import SHA, encode, report_bundle, require

ISOLATED_DB = r"trip_core_rebuild_[a-z0-9_]+"
# 앱을 내리고 실행하는 작업이다. 전체 아카이브를 읽고 쓰는 문장은 일반 상한을 넘는다.
STATEMENT_TIMEOUT = "900s"

# 장소에 딸린 행. 값은 장소 id를 담는 열이다.
PLACE_ROWS = {
    "place_events": ("place_id",),
    "place_fact_claims": ("place_id",),
    "place_facts": ("place_id",),
    "place_images": ("place_id",),
    "place_pair_verdicts": ("low_id", "high_id"),
    "place_quality_holds": ("place_id",),
    "place_search_aliases": ("place_id",),
    "place_search_regions": ("place_id",),
    "place_source_refs": ("place_id",),
    "place_web_sources": ("place_id",),
    "place_web_status": ("place_id",),
}
# 공급자 원문은 보관 기한이 있고 대기열은 다시 쌓이므로 아카이브에 남기지 않는다.
TRANSIENT_ROWS = {"place_enrich_requests": ("place_id",), "provider_records": ("place_id",)}
# 판정 쌍은 옛 행 사이의 관계라 옮기지 않고, 행사는 장소 소유가 아니라 연결만 바꾼다.
CARRIED_ROWS = tuple(t for t in PLACE_ROWS if t not in ("place_pair_verdicts", "place_events"))
# 넓은 JSON 본문이 아니라 기본키로 정렬한다.
ARCHIVE_ORDER = {
    "place_facts": "place_id", "place_pair_verdicts": "low_id,high_id", "place_quality_holds": "place_id",
    "place_source_refs": "source,source_record_id", "place_web_sources": "place_id,page_id",
    "place_web_status": "place_id",
}
# 첫 열 인덱스가 없는 FK는 장소를 지울 때 행마다 표를 훑는다. 교체하는 트랜잭션 안에서만 둔다.
DELETE_INDEXES = {
    "physical_merged_fk": "public.places(merged_into_id) WHERE merged_into_id IS NOT NULL",
    "physical_events_fk": "public.place_events(place_id)",
    "physical_regions_fk": "public.place_search_regions(place_id)",
    "physical_aliases_fk": "public.place_search_aliases(place_id)",
}
# 일정과 대화. 위에서부터 지우고 아래에서부터 되살린다. 값은 지울 행의 조건이다.
USER_ROWS = {
    "alternative_options": "step_id IN (SELECT id FROM public.itinerary_steps "
                           "WHERE itinerary_id IN (SELECT id FROM physical_trips))",
    "itinerary_steps": "itinerary_id IN (SELECT id FROM physical_trips)",
    "itinerary_edit_events": "itinerary_id IN (SELECT id FROM physical_trips)",
    "generation_traces": "itinerary_id IN (SELECT id FROM physical_trips)",
    "itineraries": "id IN (SELECT id FROM physical_trips)",
    "trip_chat_sessions": "id IN (SELECT id FROM physical_chats)",
}
USER_PLACE_COLUMNS = {
    "alternative_options": ("place_id",),
    "itineraries": ("cover_place_id",),
    "itinerary_steps": ("place_id",),
}
ID_AT = '$.keyvalue() ? (@.key == "placeId" || @.key == "fromPlaceId" || @.key == "toPlaceId"'
# (대상, 표, 대상 id 열, JSON 열, 장소 id가 있는 경로)
JSON_REFERENCES = (
    ("physical_trips", "itinerary_steps", "itinerary_id", "transportation_route", (
        '$.keyvalue() ? (@.key == "fromPlaceId" || @.key == "toPlaceId").value',
    )),
    ("physical_trips", "itinerary_edit_events", "itinerary_id", "payload", (
        ID_AT + ' || @.key == "before" || @.key == "after").value[*]',
    )),
    ("physical_trips", "generation_traces", "itinerary_id", "generated_steps", (
        '$[*].keyvalue() ? (@.key == "placeId" || @.key == "alternatives").value[*]',
    )),
    ("physical_trips", "itineraries", "id", "plan_context", (
        '$.rules.requiredExperiences.keyvalue().key',
        '$.rules.reservations[*].placeId',
        '$.rules.conditions.chosenPlaceIds[*]',
        '$.rules.conditions.wants[*].placeIds[*]',
        '$.consultation.matches.*.placeId',
        '$.consultation.previous.visits[*].placeId',
        '$.consultation.previous.excluded.keyvalue().key',
    )),
    ("physical_chats", "trip_chat_sessions", "id", "state", (
        '$.matches.*.placeId',
        '$.savedTrip.visits[*].placeId',
        '$.savedTrip.excluded.keyvalue().key',
    )),
)
# 카탈로그에 없는 값이라 같은 곳으로 확인된 이전 행에서만 가져온다.
CARRIED_COLUMNS = (
    "admission_currency", "admission_fee", "admission_fee_local", "admission_fee_source", "attributes",
    "enrich_version", "google_place_id", "google_synced_at", "image_credit", "image_license",
    "image_source_url", "image_url", "image_wikidata_id", "opening_hours", "opening_hours_source",
    "phone", "photo_reference", "price_level", "rating", "recommended_duration_minutes",
    "recommended_time_slots", "source_url", "tourapi_checked_at", "tourapi_common_at",
    "tourapi_content_type", "tourapi_detail_at", "tourapi_images_at", "tourapi_info_at",
    "traveler_fame", "user_rating_count", "website_url",
)
SEED = """
    archive_id bigint PRIMARY KEY CHECK(archive_id > 0),
    source_ref text NOT NULL UNIQUE, name text NOT NULL, name_ko text, address text NOT NULL,
    latitude numeric(10,8) NOT NULL CHECK(latitude BETWEEN -90 AND 90),
    longitude numeric(11,8) NOT NULL CHECK(longitude BETWEEN -180 AND 180),
    category text NOT NULL, region text, source text NOT NULL, fsq text, wd text,
    sitelinks int, role text, cuisine text, tags jsonb NOT NULL, description text,
    enriched_at timestamptz, enrich_input_fp text, embedding_text_fp text, embedding halfvec(768),
    wikidata_checked boolean, member_refs jsonb NOT NULL
"""


def validate_spec(spec):
    from pipeline import core_rebuild as core

    require(spec.get("mode") == "physical")
    validate_fields(spec)
    require(spec["physical_logic_sha256"] == core.file_hash(Path(__file__)))
    for name in ("archive", "archive_content", "physical_logic_sha256"):
        require(re.fullmatch(SHA, spec[name]))
    for name in ("archive_version", "selection_version"):
        require(type(spec[name]) is str and spec[name] not in ("", "null"))
    counts = spec["physical_counts"]
    require(all(type(n) is int and n >= 0 for n in counts.values()))
    require(counts["inserted"] == spec["selected"])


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
            fsq_place_id,wikidata_id,wikidata_sitelinks,place_role,cuisine,to_json(coalesce(tags,[])),
            description,enriched_at,enrich_input_fp,embedding_text_fp,embedding,wikidata_checked,
            to_json(coalesce(member_refs,[]))
          FROM read_parquet(?) WHERE in_postgres_core AND country=? ORDER BY archive_place_id
        """, [str(catalog), code])
        count = 0
        with conn.cursor().copy("COPY physical_seed FROM STDIN") as copy:
            while batch := cursor.fetchmany(4096):
                for row in batch:
                    copy.write_row(row)
                count += len(batch)
    require(count == spec["selected"])
    conn.execute("CREATE INDEX ON physical_seed(name,latitude,longitude)")
    conn.execute("ANALYZE physical_seed")


def require_known_references(conn):
    # 모르는 참조는 지우거나 CASCADE에 넘기지 않는다.
    known = {**PLACE_ROWS, **TRANSIENT_ROWS, **USER_PLACE_COLUMNS}
    links = conn.execute("""
        SELECT n.nspname,c.relname,a.attname,cardinality(f.conkey)
        FROM pg_constraint f JOIN pg_class c ON c.oid=f.conrelid
        JOIN pg_namespace n ON n.oid=c.relnamespace
        JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum=f.conkey[1]
        WHERE f.contype='f' AND f.confrelid='public.places'::regclass
    """).fetchall()
    for schema, table, column, width in links:
        require(schema == "public" and width == 1 and (
            column in known.get(table, ()) or (table, column) == ("places", "merged_into_id")
        ))
    columns = conn.execute("""
        SELECT c.relname,a.attname FROM pg_attribute a JOIN pg_class c ON c.oid=a.attrelid
        JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relkind IN ('r','p') AND a.attnum>0 AND NOT a.attisdropped
          AND a.atttypid IN ('bigint'::regtype,'integer'::regtype,'smallint'::regtype)
          AND a.attname ~* '(^|_)place_?id$'
    """).fetchall()
    for table, column in columns:
        require(column in known.get(table, ()))


def mark_removal(conn, code):
    """지울 장소와, 그 장소를 담은 일정·대화를 임시 테이블에 모은다."""
    conn.execute("CREATE TEMP TABLE physical_places ON COMMIT DROP AS SELECT id FROM public.places WHERE country=%s",
                 (code,))
    conn.execute("ALTER TABLE physical_places ADD PRIMARY KEY(id)")
    conn.execute("ANALYZE physical_places")
    require(not conn.execute("""
        SELECT EXISTS(SELECT FROM public.places p JOIN physical_places d ON d.id=p.merged_into_id
                      WHERE p.country IS DISTINCT FROM %s)
    """, (code,)).fetchone()[0])
    for target, table in (("physical_trips", "itineraries"), ("physical_chats", "trip_chat_sessions")):
        conn.execute(sql.SQL("CREATE TEMP TABLE {} ON COMMIT DROP AS SELECT id FROM public.{} WITH NO DATA").format(
            sql.Identifier(target), sql.Identifier(table)))
        conn.execute(sql.SQL("ALTER TABLE {} ADD PRIMARY KEY(id)").format(sql.Identifier(target)))
    conn.execute("""
        INSERT INTO physical_trips
        SELECT s.itinerary_id FROM public.itinerary_steps s JOIN physical_places p ON p.id=s.place_id
        UNION SELECT s.itinerary_id FROM public.alternative_options a JOIN physical_places p ON p.id=a.place_id
              JOIN public.itinerary_steps s ON s.id=a.step_id
        UNION SELECT i.id FROM public.itineraries i JOIN physical_places p ON p.id=i.cover_place_id
    """)
    for target, table, owner, field, paths in JSON_REFERENCES:
        conn.execute(sql.SQL("""
            INSERT INTO {target}
            SELECT a.{owner} FROM public.{table} a CROSS JOIN unnest(%s::text[]) j(path)
            CROSS JOIN LATERAL jsonb_path_query(a.{field},j.path::jsonpath) v
            JOIN physical_places p
              ON p.id=CASE WHEN v#>>'{{}}' ~ '^[1-9][0-9]{{0,17}}$' THEN (v#>>'{{}}')::bigint END
            WHERE a.{owner} IS NOT NULL
            ON CONFLICT DO NOTHING
        """).format(target=sql.Identifier(target), table=sql.Identifier(table), owner=sql.Identifier(owner),
                    field=sql.Identifier(field)), (list(paths),))


def place_match(columns):
    return sql.SQL(" OR ").join(
        sql.SQL("t.{} IN (SELECT id FROM physical_places)").format(sql.Identifier(column)) for column in columns
    )


def archived_conditions():
    """아카이브에 담는 표와 행 조건. places가 먼저고 나머지는 복구 순서다."""
    yield "places", sql.SQL("t.id IN (SELECT id FROM physical_places)")
    for table, columns in PLACE_ROWS.items():
        yield table, place_match(columns)
    for table, condition in reversed(USER_ROWS.items()):
        yield table, sql.SQL(condition)


def capture_archive(conn, code, write):
    write(encode({"format": 2, "country": code}) + b"\n")
    for table, condition in archived_conditions():
        if table == "places":
            query = sql.SQL("""
                COPY (SELECT jsonb_build_array('places',
                        to_jsonb((SELECT p FROM public.places p WHERE p.id=ids.id)))::text
                FROM (SELECT id FROM physical_places ORDER BY id OFFSET 0) ids ORDER BY ids.id) TO STDOUT WITH CSV
            """)
        else:
            query = sql.SQL("""
                COPY (SELECT jsonb_build_array({name},to_jsonb(t))::text
                FROM public.{t} t WHERE {condition} ORDER BY {order}) TO STDOUT WITH CSV
            """).format(name=sql.Literal(table), t=sql.Identifier(table), condition=condition,
                        order=sql.SQL(ARCHIVE_ORDER.get(table, "id")))
        with conn.cursor().copy(query) as data:
            for block in data:
                write(block)


def column_digest(conn):
    """아카이브 대상 표의 열 정의. 달라지면 아카이브를 그대로 되살릴 수 없다."""
    return conn.execute("""
        SELECT md5(string_agg(table_name||'.'||column_name||':'||udt_name||':'||is_nullable,','
                              ORDER BY table_name,column_name))
        FROM information_schema.columns WHERE table_schema='public' AND table_name=ANY(%s)
    """, (["places", *PLACE_ROWS, *USER_ROWS],)).fetchone()[0]


def stage_reuse(conn, code):
    """삭제 전에 다시 쓸 값을 옮겨 담는다. 어느 행인지 애매하면 옮기지 않는다."""
    # 이름·좌표·출처가 1:1로 맞고 공급자 id가 어긋나지 않는 행만 같은 곳으로 본다.
    conn.execute("""
        CREATE TEMP TABLE physical_pairs ON COMMIT DROP AS
        WITH matches AS (
          SELECT s.archive_id,p.id AS old_id
          FROM physical_seed s JOIN public.places p
            ON p.name=s.name AND p.latitude=s.latitude AND p.longitude=s.longitude
           AND coalesce(p.source,'legacy')=s.source
          WHERE p.country=%s AND p.merged_into_id IS NULL
            AND (s.fsq IS NULL OR p.fsq_place_id IS NULL OR s.fsq=p.fsq_place_id)
            AND (s.source_ref NOT LIKE 'tourapi:%%' OR p.tourapi_content_id IS NULL
                 OR s.source_ref='tourapi:'||p.tourapi_content_id)
        )
        SELECT archive_id,old_id FROM (
          SELECT *,count(*) OVER (PARTITION BY archive_id) AS per_seed,
                 count(*) OVER (PARTITION BY old_id) AS per_place FROM matches
        ) m WHERE per_seed=1 AND per_place=1
    """, (code,))
    columns = sql.SQL(",").join(
        sql.SQL("p.{}").format(sql.Identifier(c))
        for c in (*CARRIED_COLUMNS, "tourapi_content_id", "wikidata_matched_at")
    )
    conn.execute(sql.SQL("""
        CREATE TEMP TABLE physical_old ON COMMIT DROP AS
        SELECT x.archive_id,{} FROM physical_pairs x JOIN public.places p ON p.id=x.old_id
    """).format(columns))
    # 임베딩은 원문 지문이 같으면 어느 행의 것이든 같은 값이다.
    conn.execute("""
        CREATE TEMP TABLE physical_vectors ON COMMIT DROP AS
        SELECT DISTINCT ON (p.embedding_text_fp) p.embedding_text_fp AS fp,p.embedding
        FROM public.places p
        WHERE p.country=%s AND p.embedding IS NOT NULL
          AND p.embedding_text_fp IN (SELECT embedding_text_fp FROM physical_seed)
        ORDER BY p.embedding_text_fp,p.id
    """, (code,))


def count_changes(conn, code):
    counts = dict(conn.execute("""
        SELECT 'inserted',count(*) FROM physical_seed
        UNION ALL SELECT 'deleted',count(*) FROM physical_places
        UNION ALL SELECT 'carried',count(*) FROM physical_pairs
        UNION ALL SELECT 'embedded',count(*) FROM physical_seed s
          LEFT JOIN physical_vectors v ON v.fp=s.embedding_text_fp
          WHERE coalesce(s.embedding,v.embedding) IS NOT NULL
    """).fetchall())
    counts["mixed_country_itineraries"] = conn.execute("""
        SELECT count(DISTINCT s.itinerary_id) FROM public.itinerary_steps s
        JOIN physical_trips t ON t.id=s.itinerary_id JOIN public.places p ON p.id=s.place_id
        WHERE p.country IS DISTINCT FROM %s
    """, (code,)).fetchone()[0]
    for table, condition in archived_conditions():
        if table != "places":
            counts[table] = conn.execute(sql.SQL("SELECT count(*) FROM public.{} t WHERE {}").format(
                sql.Identifier(table), condition)).fetchone()[0]
    return counts


def build(conn, spec, catalog, selection, write_archive):
    code = spec["country"]
    require_known_references(conn)
    load_selection(conn, spec, catalog, selection)
    mark_removal(conn, code)
    conn.execute("SET LOCAL TIME ZONE 'UTC'")
    capture_archive(conn, code, write_archive)
    stage_reuse(conn, code)
    current = conn.execute("""
        SELECT generation,sha256,object_version,physical_receipt FROM public.place_catalog_releases WHERE country=%s
    """, (code,)).fetchone()
    previous = dict(prior_receipt=current[3] if current else None,
                    prior_pin=list(current[:3]) if current else None, columns=column_digest(conn))
    return count_changes(conn, code), previous


def current_pin(conn, country):
    return conn.execute("""
        SELECT generation,sha256,object_version,physical_receipt
        FROM public.place_catalog_releases WHERE country=%s FOR UPDATE
    """, (country,)).fetchone()


def set_statement_timeout(conn):
    conn.execute("SELECT set_config('statement_timeout',%s,true)", (STATEMENT_TIMEOUT,))


def lock_physical(conn, code):
    lock_writers(conn, code, read_committed=True)
    conn.execute("SET LOCAL statement_timeout='5s'")
    # 임시 인덱스를 지울 때 필요한 잠금이다. 읽는 세션이 있으면 작업을 시작하기 전에 실패해야 한다.
    exclusive = ("places", "place_events", "place_search_aliases", "place_search_regions")
    shared = sorted({*PLACE_ROWS, *TRANSIENT_ROWS, *USER_ROWS} - set(exclusive))
    for mode, tables in (("ACCESS EXCLUSIVE", exclusive), ("SHARE ROW EXCLUSIVE", shared)):
        conn.execute(sql.SQL("LOCK TABLE {} IN {} MODE").format(
            sql.SQL(", ").join(sql.Identifier("public", name) for name in tables), sql.SQL(mode)))
    set_statement_timeout(conn)
    require_idle_queue(conn, code)


def archive_content(path):
    with gzip.open(path, "rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def prepare(conn, spec, catalog, selection, output):
    """저장된 데이터는 바꾸지 않고, 지울 행의 아카이브와 영향 건수를 만든다."""
    output.mkdir(mode=0o700)
    with conn.transaction(force_rollback=True):
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        set_statement_timeout(conn)
        with (output / "archive.csv.gz").open("xb") as f:
            with gzip.GzipFile(filename="", fileobj=f, mode="wb", mtime=0, compresslevel=1) as archive:
                counts, undo = build(conn, spec, catalog, selection, archive.write)
        from pipeline.core_rebuild import user_ref_counts
        references = digest_records(user_ref_counts(conn))
        baseline = country_baseline(conn, spec["country"])
    (output / "undo.json").write_bytes(encode(undo))
    return dict(physical_counts=counts, references=references, baseline=baseline,
                backup=report_bundle.checksum(output / "undo.json"),
                archive=report_bundle.checksum(output / "archive.csv.gz"),
                archive_content=archive_content(output / "archive.csv.gz"))


def remove_marked(conn):
    for name, target in DELETE_INDEXES.items():
        conn.execute(sql.SQL("CREATE INDEX {} ON {}").format(sql.Identifier(name), sql.SQL(target)))
    for table, condition in USER_ROWS.items():
        conn.execute(sql.SQL("DELETE FROM public.{} WHERE {}").format(sql.Identifier(table), sql.SQL(condition)))
    # 행사는 원천이 (source, source_id)로 다시 쓰는 행이라 지우지 않고 연결만 끊는다.
    conn.execute("UPDATE public.place_events SET place_id=NULL WHERE place_id IN (SELECT id FROM physical_places)")
    for table, columns in {**TRANSIENT_ROWS, **PLACE_ROWS}.items():
        if table != "place_events":
            conn.execute(sql.SQL("DELETE FROM public.{} t WHERE {}").format(
                sql.Identifier(table), place_match(columns)))
    conn.execute("DELETE FROM public.places p USING physical_places d WHERE p.id=d.id")
    for name in DELETE_INDEXES:
        conn.execute(sql.SQL("DROP INDEX public.{}").format(sql.Identifier(name)))


def allocate_targets(conn):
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
        SELECT archive_id,nextval(pg_get_serial_sequence('public.places','id')) AS id FROM physical_seed
    """)
    conn.execute("ALTER TABLE physical_targets ADD PRIMARY KEY(archive_id)")


def hold_carried_rows(conn):
    for table in (*CARRIED_ROWS, "place_events"):
        conn.execute(sql.SQL("""
            CREATE TEMP TABLE {} ON COMMIT DROP AS
            SELECT t.* FROM public.{} t JOIN physical_pairs x ON x.old_id=t.place_id
        """).format(sql.Identifier("physical_held_" + table), sql.Identifier(table)))


def reattach_carried_rows(conn):
    for table in (*CARRIED_ROWS, "place_events"):
        held = sql.Identifier("physical_held_" + table)
        conn.execute(sql.SQL("""
            UPDATE {} h SET place_id=g.id FROM physical_pairs x JOIN physical_targets g USING(archive_id)
            WHERE h.place_id=x.old_id
        """).format(held))
        if table == "place_events":
            conn.execute("""UPDATE public.place_events e SET place_id=h.place_id
                            FROM physical_held_place_events h WHERE e.id=h.id""")
            continue
        # 원천 id는 선정본이 가진 연결이 먼저다.
        skip = sql.SQL(" ON CONFLICT (source,source_record_id) DO NOTHING"
                       if table == "place_source_refs" else "")
        conn.execute(sql.SQL("INSERT INTO public.{} OVERRIDING SYSTEM VALUE SELECT * FROM {}{}").format(
            sql.Identifier(table), held, skip))


def record_source_refs(conn):
    # 승격과 같이 대표 원천 id와 구성원 원천 id를 모두 잇는다.
    for refs in ("SELECT s.archive_id,s.source_ref AS ref FROM physical_seed s",
                 "SELECT s.archive_id,jsonb_array_elements_text(s.member_refs) AS ref FROM physical_seed s"):
        conn.execute(sql.SQL("""
            INSERT INTO public.place_source_refs(source,source_record_id,place_id)
            SELECT split_part(r.ref,':',1),substring(r.ref FROM position(':' IN r.ref)+1),g.id
            FROM ({}) r JOIN physical_targets g USING(archive_id)
            WHERE r.ref ~ '^[^:]+:.+$' ORDER BY r.archive_id,r.ref
            ON CONFLICT (source,source_record_id) DO NOTHING
        """).format(sql.SQL(refs)))


def load_new_places(conn, code):
    # 이름·설명은 임베딩 원문이라 지문과 어긋나지 않게 카탈로그 값만 쓴다.
    conn.execute(sql.SQL("""
        INSERT INTO public.places(id,name,name_ko,address,latitude,longitude,category,region,country,source,
          fsq_place_id,wikidata_id,wikidata_sitelinks,place_role,cuisine,description,tags,active,
          embedding,embedding_text_fp,enrich_input_fp,enriched_at,tourapi_content_id,wikidata_matched_at,{columns})
        SELECT g.id,s.name,s.name_ko,s.address,s.latitude,s.longitude,s.category,s.region,%s,
          s.source,s.fsq,s.wd,s.sitelinks,s.role,s.cuisine,s.description,
          ARRAY(SELECT jsonb_array_elements_text(s.tags)),true,
          coalesce(s.embedding,v.embedding),
          CASE WHEN coalesce(s.embedding,v.embedding) IS NOT NULL THEN s.embedding_text_fp END,
          s.enrich_input_fp,s.enriched_at,
          CASE WHEN s.source_ref ~ '^tourapi:[0-9]+$' THEN split_part(s.source_ref,':',2)
               WHEN NOT EXISTS(SELECT FROM physical_seed x WHERE x.source_ref='tourapi:'||o.tourapi_content_id)
               THEN o.tourapi_content_id END,
          coalesce(o.wikidata_matched_at,CASE WHEN s.wikidata_checked THEN now() END),{carried}
        FROM physical_targets g JOIN physical_seed s USING(archive_id)
        LEFT JOIN physical_old o USING(archive_id) LEFT JOIN physical_vectors v ON v.fp=s.embedding_text_fp
    """).format(
        columns=sql.SQL(",").join(map(sql.Identifier, CARRIED_COLUMNS)),
        carried=sql.SQL(",").join(sql.SQL("o.{}").format(sql.Identifier(c)) for c in CARRIED_COLUMNS),
    ), (code,))
    record_source_refs(conn)
    reattach_carried_rows(conn)


def active_ids_digest(conn, country):
    return conn.execute("""
        SELECT count(*), md5(string_agg(id::text,',' ORDER BY id))
        FROM public.places WHERE country=%s AND active AND merged_into_id IS NULL
    """, (country,)).fetchone()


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
    validate_spec(spec)
    require(digest_records(undo) == spec["backup"])
    code = spec["country"]
    pin = (spec["generation"], spec["catalog"], spec["catalog_version"])
    with conn.transaction():
        lock_physical(conn, code)
        current = current_pin(conn, code)
        if current and current[:3] == pin:
            require(current[3] and current[3]["release"] == release)
            require(tuple(current[3]["active_ids"]) == active_ids_digest(conn, code))
            return "UNCHANGED"
        require(not current or current[0] < pin[0])
        require(country_baseline(conn, code) == spec["baseline"])
        # 잠금 아래에서는 아카이브를 다시 압축하지 않고 원본 레코드 지문만 확인한다.
        archive_digest = hashlib.sha256()
        counts, previous = build(conn, spec, catalog, selection, archive_digest.update)
        require(archive_digest.hexdigest() == spec["archive_content"])
        require(previous == undo and previous["prior_pin"] == spec["previous_pin"])
        require(counts == spec["physical_counts"])
        from pipeline.core_rebuild import user_ref_counts
        require(digest_records(user_ref_counts(conn)) == spec["references"])
        allocate_targets(conn)
        hold_carried_rows(conn)
        remove_marked(conn)
        load_new_places(conn, code)
        actual = active_ids_digest(conn, code)
        require(actual == conn.execute(
            "SELECT count(*),md5(string_agg(id::text,',' ORDER BY id)) FROM physical_targets").fetchone())
        set_pin(conn, code, pin, dict(release=release, archive=spec["archive"],
                archive_version=spec["archive_version"], active_ids=list(actual)))
    return "APPLIED"


def read_archive(conn, path, code):
    conn.execute("CREATE TEMP TABLE physical_archive(entry jsonb NOT NULL) ON COMMIT DROP")
    with gzip.open(path, "rb") as archive:
        require(json.loads(archive.readline(256)) == dict(format=2, country=code))
        with conn.cursor().copy("COPY physical_archive FROM STDIN WITH CSV") as copy:
            while block := archive.read(1024 * 1024):
                copy.write(block)
    require(not conn.execute("""
        SELECT EXISTS(SELECT FROM physical_archive
        WHERE entry->>0 IS NULL OR NOT (entry->>0=ANY(%s))
        OR jsonb_typeof(entry->1) IS DISTINCT FROM 'object'
        OR (entry->>0='places' AND entry->1->>'country' IS DISTINCT FROM %s))
    """, (["places", *PLACE_ROWS, *USER_ROWS], code)).fetchone()[0])


def require_complete_archive(conn, counts):
    found = dict(conn.execute("SELECT entry->>0,count(*) FROM physical_archive GROUP BY 1").fetchall())
    require(found.pop("places", 0) == counts["deleted"])
    for table in (*PLACE_ROWS, *USER_ROWS):
        require(found.get(table, 0) == counts[table])


def adjust_restored_users(conn):
    """전환 뒤 바뀐 사용자 상태에 맞춰 되살릴 일정·대화를 조정한다."""
    # 탈퇴·정리된 계정의 일정과 대화는 되살리지 않는다.
    conn.execute("""
        CREATE TEMP TABLE physical_gone ON COMMIT DROP AS
        SELECT a.entry->0 AS kind,a.entry->1->>'id' AS id FROM physical_archive a
        WHERE a.entry->>0 IN ('itineraries','trip_chat_sessions') AND NOT EXISTS(
          SELECT FROM public.users u WHERE u.id=(a.entry->1->>'user_id')::bigint AND u.deleted_at IS NULL)
    """)
    conn.execute("""
        DELETE FROM physical_archive a USING physical_gone g
        WHERE (a.entry->0=g.kind AND a.entry->1->>'id'=g.id)
           OR (g.kind='"itineraries"'::jsonb AND a.entry->1->>'itinerary_id'=g.id
               AND a.entry->>0 IN ('itinerary_steps','itinerary_edit_events','generation_traces'))
    """)
    conn.execute("""
        DELETE FROM physical_archive a WHERE a.entry->>0='alternative_options' AND NOT EXISTS(
          SELECT FROM physical_archive s WHERE s.entry->>0='itinerary_steps' AND s.entry->1->>'id'=a.entry->1->>'step_id')
    """)
    # 사용자당 진행 중 대화는 하나라, 새 대화가 있으면 이전 대화는 보관 상태로 되살린다.
    conn.execute("""
        UPDATE physical_archive a SET entry=jsonb_set(a.entry,'{1,status}','"ARCHIVED"')
        WHERE a.entry->>0='trip_chat_sessions' AND a.entry->1->>'status' IN ('ASKING','REVIEW','CONFIRMED')
          AND EXISTS(SELECT FROM public.trip_chat_sessions c
                     WHERE c.user_id=(a.entry->1->>'user_id')::bigint AND c.status IN ('ASKING','REVIEW','CONFIRMED'))
    """)


def restore_archived(conn):
    for table, _ in archived_conditions():
        relink = sql.SQL(" ON CONFLICT (source,source_id) DO UPDATE SET place_id=excluded.place_id"
                         if table == "place_events" else "")
        conn.execute(sql.SQL("""
            INSERT INTO public.{t} OVERRIDING SYSTEM VALUE
            SELECT restored.*
            FROM physical_archive AS archive
            CROSS JOIN LATERAL jsonb_populate_record(NULL::public.{t},archive.entry->1) AS restored
            WHERE archive.entry->>0=%s{relink}
        """).format(t=sql.Identifier(table), relink=relink), (table,))


def rollback(conn, spec, archive, undo, release):
    """지금 있는 해당 국가 장소와 그 장소를 담은 일정·대화를 지우고 아카이브를 되살린다.

    전환 뒤에 생긴 해당 국가 데이터는 남지 않는다.
    """
    validate_spec(spec)
    require(digest_records(undo) == spec["backup"])
    require(report_bundle.checksum(archive) == spec["archive"])
    require(archive_content(archive) == spec["archive_content"])
    require(undo["prior_pin"] == spec["previous_pin"])
    country = spec["country"]
    with conn.transaction():
        lock_physical(conn, country)
        require_known_references(conn)
        require(column_digest(conn) == undo["columns"])
        current = current_pin(conn, country)
        require(current is not None and current[:3] == (spec["generation"], spec["catalog"], spec["catalog_version"]))
        installed = current[3]
        require(installed and installed["release"] == release)
        require(installed["archive"] == spec["archive"] and installed["archive_version"] == spec["archive_version"])
        read_archive(conn, archive, country)
        require_complete_archive(conn, spec["physical_counts"])
        mark_removal(conn, country)
        remove_marked(conn)
        adjust_restored_users(conn)
        restore_archived(conn)
        set_pin(conn, country, undo["prior_pin"], undo["prior_receipt"])


def tidy(conn):
    """대량 삭제 뒤의 검색 인덱스와 통계를 정리한다. 트랜잭션 밖에서만 실행할 수 있다."""
    require(conn.autocommit)
    conn.execute("SET statement_timeout=0")
    # 병렬 구축은 작업자마다 공유 메모리를 잡는다.
    conn.execute("SET max_parallel_maintenance_workers=0")
    conn.execute("SET maintenance_work_mem='512MB'")
    conn.execute("REINDEX INDEX CONCURRENTLY public.idx_places_embedding_hnsw")
    conn.execute("VACUUM (ANALYZE) public.places")
    for table in PLACE_ROWS:
        conn.execute(sql.SQL("VACUUM (ANALYZE) public.{}").format(sql.Identifier(table)))


def upload(bucket, spec, output, result):
    import boto3

    client = boto3.client("s3")
    code = spec["country"]
    for field, name, key in (
        ("backup_version", "undo.json", f"phase6/release/{code}/undo/{result['backup']}.json"),
        ("archive_version", "archive.csv.gz",
         f"catalog/releases/{code}/{spec['catalog']}/archive/{result['archive']}.csv.gz"),
    ):
        with (output / name).open("rb") as body:
            version = client.put_object(Bucket=bucket, Key=key, Body=body).get("VersionId")
        require(version not in (None, "", "null"))
        result[field] = version


def main():
    import argparse
    import os

    import psycopg

    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    preparing = commands.add_parser("prepare", help=prepare.__doc__)
    for arg in ("manifest", "catalog", "selection", "output"):
        preparing.add_argument(arg, type=Path)
    preparing.add_argument("--bucket", help="아카이브와 복구 파일을 올릴 버킷")
    commands.add_parser("tidy", help=tidy.__doc__)
    args = parser.parse_args()
    with psycopg.connect(os.environ["PLACE_RELEASE_DSN"], autocommit=True, connect_timeout=5) as connection:
        # 격리 DB가 아니면 대상 DB 이름을 실행 설정에 적어야 한다.
        name = connection.info.dbname
        require(re.fullmatch(ISOLATED_DB, name) or os.environ.get("PLACE_RELEASE_APPROVED_DB") == name)
        if args.command == "tidy":
            tidy(connection)
            print(json.dumps({"status": "TIDIED"}))
            return
        spec = json.loads(args.manifest.read_bytes())
        result = prepare(connection, spec, args.catalog, args.selection, args.output)
    if args.bucket:
        upload(args.bucket, spec, args.output, result)
    print(encode(result).decode())


if __name__ == "__main__":
    main()
