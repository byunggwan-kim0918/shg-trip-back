"""
카탈로그 판(pipeline.catalog) → 장소 DB 동기화. 장소 id는 바꾸지 않고, 원천 행 ↔ 장소는 place_source_refs로 잇는다.
같은 장소인지는 풀 안 병합과 같은 판정(dedup.judge: Wikidata 항목·전체 이름·별칭·주소·전화·고유 도메인·역할·분류·부속 표지)으로
DB 장소와 원천 행을 견주어 정한다. 이름 일부나 거리 하나로는 정하지 않는다.

  잇기     원천 id(DB fsq_place_id = 원천 행·Overture 행의 FSQ 출처 id)가 같거나, 판정이 SAME이고 원천 행 쪽 상대가 하나뿐이면
           place_source_refs에 남긴다. 이미 이어진 장소에 같은 장소의 다른 원천 행이 SAME이면 그 행도 잇는다
  보류     판정이 REVIEW·PART_OF이거나 SAME 상대 장소가 둘 이상인 카탈로그 행, 대표·구성원의 FSQ id를 이미 다른 장소가 쓰는 행.
           DB에 넣지 않고 holds-<시각>.parquet에 근거와 함께 남긴다
  신규     카탈로그 행 가운데 DB 장소와 SAME·보류 관계가 없고(DISTINCT이거나 관계 없음), DB 선정 기준(build.db_select: outcome이면
           build.db_outcomes 등급(기본 추천), budget이면 카탈로그 구축의 예산 정책이 고른 행)에 드는 행. 지명 항목 행은 카탈로그
           구축이 이미 뺐다. 지명도가 높은데(FAMOUS_SITELINKS) DB에 같은 장소가 없는 행은 놓친 중복일 수
           있어 보류한다. 실행당 build.max_new_per_run곳까지 추천 등급·역할 순으로 넣는다. 지역은 가까운
           기존 장소의 지역이고 없으면(서비스 지역 밖) 넣지 않는다. 그래서 장소가 없는 새 나라의 첫 지역은 여행지 적재가 연다. 그 밖의 행은 카탈로그에만 둔다(PlaceCatalogPromoter가 필요할 때 승격).
           현지어 이름이 없어도 넣는다. 한국어 이름은 보강 배치가 채운다
  변경     원천이 그 장소의 대표 원천(places.source)인 행은 카탈로그 값과 DB 값을 직접 견줘 다른 필드(이름·주소·분류·좌표)만
           고친다. 원천이 값을 비우면(빈 주소·Unknown 분류) 덮지 않는다. 다른 원천의 변경은 기록만 한다
  사라짐   원천에서 사라진 행에 이어진 장소는 후보로만 기록한다. 다른 원천에도 없고 웹에서 폐업 사실이 있으면 폐업 후보다.
           비활성화는 하지 않는다
원천 판의 변경(changes.parquet)과 이 실행이 DB에 실제로 한 일(sync-<시각>.json)을 따로 남긴다. 나라 설정 build.sync_mode가
apply가 아니면(기본 report) DB에 쓰지 않고 같은 판정을 report-<시각>.json으로만 남긴다. 같은 판을 다시 돌리면 이미 이어진
행·넣은 장소·고친 필드는 차이가 없어 다시 쓰지 않는다.
"""
from __future__ import annotations

import json
import os
import tempfile
import time
from datetime import datetime, timezone

from .archived_facts import archive_projection, hours_source, restore_claims
from . import catalog, dedup, names

# 가까운 기존 장소가 없으면 해당 서비스 지역을 정할 수 없다.
REGION_KM = 15
# 널리 알려진 항목은 DB에 멀리 떨어진 같은 명소가 있거나 발전소처럼 방문지가 아닐 수 있다.
FAMOUS_SITELINKS = 10
KEEP_REPORTS = 14
# DB 행 rid는 원천 풀 rid와 겹치지 않게 이만큼 띄운다.
DB_RID_OFFSET = 10 ** 10


def run(conn, config, log=print, dry_run=True, max_new=None):
    """반환은 요약. conn은 autocommit psycopg 연결. dry_run이 False일 때만 DB에 쓴다."""
    version_dir = catalog.current(config.code)
    if version_dir is None:
        return {"skipped": "카탈로그 판 없음"}
    spec = config.raw.get("build") or {}
    max_new = spec.get("max_new_per_run", 0) if max_new is None else max_new
    started = time.monotonic()
    with tempfile.TemporaryDirectory() as tmp:
        con = _connect(spec, tmp)
        try:
            _load_db(conn, con, config.code, tmp)
            return _run(conn, con, config, version_dir, dry_run, max_new, started, log)
        finally:
            con.close()


def _run(conn, con, config, version_dir, dry_run, max_new, started, log):
    report = _evaluate(conn, con, config, version_dir, dry_run, max_new, log)
    report["seconds"] = round(time.monotonic() - started, 1)
    stamp = f"{datetime.now(timezone.utc):%Y%m%dT%H%M%S}"
    kind = "report" if dry_run else "sync"
    _write_holds(con, os.path.join(version_dir, f"holds-{kind}-{stamp}.parquet"))
    with open(os.path.join(version_dir, f"{kind}-{stamp}.json"), "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=1, default=str)
    _prune(version_dir)
    return report


def _load_report_parquet(con, table, path, required, optional=()):
    # 대조에 쓰이지 않는 보강·벡터 등 넓은 열은 읽지도 않고 메모리나 임시 디스크에도 적재하지 않는다.
    available = {r[0] for r in con.execute("DESCRIBE SELECT * FROM read_parquet(?)", [path]).fetchall()}
    fields = ", ".join((*required, *(name for name in optional if name in available)))
    con.execute(f"CREATE TABLE {table} AS SELECT {fields} FROM read_parquet(?)", [path])


def _evaluate(conn, con, config, version_dir, dry_run, max_new, log):
    files = (os.path.join(version_dir, "pool.parquet"), catalog.catalog_file(version_dir, config.code),
             os.path.join(version_dir, "changes.parquet"))
    if dry_run:
        _load_report_parquet(con, "pool", files[0], (
            "source_ref", "source", "source_id", "in_pool", "pool_category", "name", "name_key",
            "names", "lat", "lon", "country", "phones", "address_key", "own_host", "wd_qid",
            "role", "large_feature", "container", "fsq_ids",
        ))
        _load_report_parquet(con, "cat", files[1], (
            "source_ref", "member_refs", "name", "name_ko", "address", "category", "latitude", "longitude",
            "outcome", "wikidata_id", "wikidata_sitelinks",
        ), ("db_selected", "wikidata_checked"))
        _load_report_parquet(con, "changes", files[2], ("source_ref", "change"))
    else:
        for table, path in zip(("pool", "cat", "changes"), files):
            con.execute(f"CREATE TABLE {table} AS SELECT * FROM read_parquet(?)", [path])
    report = {"version": os.path.basename(version_dir), "dry_run": dry_run}
    report["linked"] = _link(conn, con, config.code, dry_run)
    report["judged"] = _classify(con)
    wikidata_matched = _built_with_wikidata(version_dir)
    report["new"] = _insert_new(conn, con, config, max_new, dry_run, log, wikidata_matched)
    report["changed"] = _apply_changes(conn, con, dry_run, wikidata_matched)
    report["missing"] = _missing(conn, con)
    report["counts"] = {
        "db_places": con.execute("SELECT count(*) FROM db").fetchone()[0],
        "db_places_with_ref": con.execute("SELECT count(DISTINCT place_id) FROM refs").fetchone()[0],
        "catalog": con.execute("SELECT count(*) FROM cat").fetchone()[0],
        "catalog_linked": con.execute("SELECT count(*) FROM judged WHERE status = 'linked'").fetchone()[0],
    }
    return report


def _write_holds(con, path, compression="snappy"):
    con.sql("SELECT * FROM holds ORDER BY source_ref").write_parquet(str(path), compression=compression)


def _prune(version_dir):
    """매일 도는 보고가 판 폴더에 쌓이지 않게 종류별로 최근 KEEP_REPORTS개만 남긴다."""
    for prefix in ("report-", "sync-", "holds-report-", "holds-sync-"):
        files = sorted(f for f in os.listdir(version_dir) if f.startswith(prefix))
        for old in files[:-KEEP_REPORTS]:
            os.remove(os.path.join(version_dir, old))


def _built_with_wikidata(version_dir):
    path = os.path.join(version_dir, "manifest.json")
    if not os.path.exists(path):
        return False
    with open(path, encoding="utf-8") as f:
        return bool(json.load(f).get("wikidata"))


def _connect(spec=None, tmp=None):
    import duckdb
    from . import candidates
    spec = spec or {}
    # 무인 실행이 노트북 팬을 돌리지 않게 스레드를 둘로 둔다.
    settings = {"memory_limit": spec.get("duckdb_memory", catalog.DUCKDB_MEMORY), "threads": spec.get("threads", 2),
                "preserve_insertion_order": False}
    if tmp:
        settings["temp_directory"] = os.path.join(tmp, "duckdb")
    con = duckdb.connect(config=settings)
    con.execute("SET enable_progress_bar = false")
    candidates.register_functions(con)
    con.create_function("exact_key", names.exact_key, ["VARCHAR"], "VARCHAR", null_handling="special")
    return con


_DB_COLUMNS = {"id": "BIGINT", "name": "VARCHAR", "name_ko": "VARCHAR", "latitude": "DOUBLE", "longitude": "DOUBLE",
               "fsq": "VARCHAR", "source": "VARCHAR", "region": "VARCHAR", "active": "BOOLEAN", "merged": "BOOLEAN",
               "category": "VARCHAR", "address": "VARCHAR", "phone": "VARCHAR", "wikidata_id": "VARCHAR",
               "wikidata_checked": "BOOLEAN"}
DB_SNAPSHOT_FILES = ("places.csv", "refs.csv", "closed.csv")


def _load_db(conn, con, code, tmp, *, snapshot=False):
    """DB 장소·원천 연결을 DuckDB로 옮긴다(COPY로 한 번에). 장소가 없는 나라도 열 형식이 같게 형식을 정해 읽는다."""
    from psycopg import sql
    places, refs = os.path.join(tmp, "places.csv"), os.path.join(tmp, "refs.csv")
    _copy_out(conn, sql.SQL("""
        COPY (SELECT id, name, coalesce(name_ko, '') AS name_ko, latitude, longitude, coalesce(fsq_place_id, '') AS fsq,
                     coalesce(source, '') AS source, coalesce(region, '') AS region, active, merged_into_id IS NOT NULL AS merged,
                     coalesce(category, '') AS category, coalesce(address, '') AS address, coalesce(phone, '') AS phone,
                     coalesce(wikidata_id, '') AS wikidata_id, wikidata_matched_at IS NOT NULL AS wikidata_checked
              FROM places WHERE country = {} {}) TO STDOUT (FORMAT csv, HEADER)"""
        ).format(sql.Literal(code), sql.SQL("ORDER BY id" if snapshot else "")), places)
    _copy_out(conn, sql.SQL("""
        COPY (SELECT r.source || ':' || r.source_record_id AS ref, r.place_id FROM place_source_refs r
              JOIN places p ON p.id = r.place_id AND p.country = {} {}) TO STDOUT (FORMAT csv, HEADER)"""
        ).format(sql.Literal(code), sql.SQL('ORDER BY r.source COLLATE "C", r.source_record_id COLLATE "C"'
                                            if snapshot else "")), refs)
    # PostgreSQL CSV는 따옴표를 두 번 써서 감싼다. 형식을 정해 읽으면 DuckDB가 escape를 추측하지 않아 따로 준다.
    csv = "header=true, delim=',', quote='\"', escape='\"'"
    con.execute(f"CREATE TABLE db AS SELECT * FROM read_csv(?, {csv}, columns={_DB_COLUMNS!r})", [places])
    con.execute(f"CREATE TABLE refs AS SELECT * FROM read_csv(?, {csv}, "
                "columns={'ref': 'VARCHAR', 'place_id': 'BIGINT'})", [refs])
    if snapshot:
        closed = os.path.join(tmp, DB_SNAPSHOT_FILES[2])
        _copy_out(conn, sql.SQL("""
            COPY (SELECT DISTINCT c.place_id FROM place_fact_claims c JOIN places p ON p.id = c.place_id
                  WHERE p.country = {} AND c.field = 'listing_status' AND c.superseded_at IS NULL
                    AND c.value ->> 'status' = 'closed' ORDER BY c.place_id) TO STDOUT (FORMAT csv, HEADER)
            """).format(sql.Literal(code)), closed)
        con.execute(f"CREATE TABLE closed_facts AS SELECT * FROM read_csv(?, {csv}, columns={{'place_id': 'BIGINT'}})",
                    [closed])


def _copy_out(conn, statement, path):
    with open(path, "wb") as f, conn.cursor().copy(statement) as copy:
        for block in copy:
            f.write(block)


def _link(conn, con, code, dry_run):
    """원천 id가 같은 짝, 같은 장소 판정이 SAME이고 원천 행 쪽 상대가 하나뿐인 짝을 잇는다. 반환은 규칙별 수.
    한 장소에는 같은 FSQ id를 가진 원천 행(FSQ 행 자신과 그 행을 출처로 둔 Overture 행)이 여럿 이어질 수 있다."""
    con.execute("""
        CREATE TEMP TABLE fsq_owners AS
        SELECT DISTINCT f.source_ref, d.id, d.merged FROM
            (SELECT source_ref, unnest(fsq_ids) AS fsq FROM pool) f
        JOIN db d ON d.fsq = f.fsq WHERE d.fsq <> ''""")
    con.execute("""
        CREATE TEMP TABLE id_pairs AS
        SELECT min(id) AS id, source_ref, 'source_id' AS rule FROM fsq_owners
        WHERE source_ref NOT IN (SELECT ref FROM refs)
        GROUP BY source_ref HAVING count(*) = 1 AND NOT bool_or(merged)""")
    _save_refs(conn, con, "id_pairs", dry_run)
    _judge(con, code)
    con.execute("""
        CREATE TEMP TABLE same_pairs AS
        SELECT place_id AS id, source_ref, 'same:' || min(rule) AS rule FROM cross_pairs
        WHERE relation = 'SAME' AND source_ref NOT IN (SELECT ref FROM refs)
          AND source_ref NOT IN (SELECT source_ref FROM fsq_owners)
        GROUP BY place_id, source_ref
        QUALIFY count(*) OVER (PARTITION BY source_ref) = 1""")
    _save_refs(conn, con, "same_pairs", dry_run)
    return dict(con.execute("SELECT rule, count(*) FROM (SELECT rule FROM id_pairs UNION ALL SELECT rule FROM same_pairs) "
                            "GROUP BY 1 ORDER BY 2 DESC").fetchall())


def _save_refs(conn, con, table, dry_run):
    found = con.execute(f"SELECT source_ref, id FROM {table}").fetchall()
    if not dry_run and found:
        with conn.transaction(), conn.cursor() as cur:
            cur.executemany("""INSERT INTO place_source_refs (source, source_record_id, place_id)
                               VALUES (split_part(%s, ':', 1), substr(%s, strpos(%s, ':') + 1), %s)
                               ON CONFLICT (source, source_record_id) DO NOTHING""",
                            [(ref, ref, ref, pid) for ref, pid in found])
            if cur.rowcount != len(found):
                cur.execute("""SELECT t.ref, r.place_id FROM unnest(%s::text[]) AS t(ref) JOIN place_source_refs r
                               ON r.source = split_part(t.ref, ':', 1) AND r.source_record_id = substr(t.ref, strpos(t.ref, ':')+1)""",
                            ([ref for ref, _ in found],))
                con.executemany("INSERT INTO refs VALUES (?, ?)", cur.fetchall())
                return
    con.execute(f"INSERT INTO refs SELECT source_ref, id FROM {table}")


def _judge(con, code):
    """원천 풀 행과 DB 장소를 한 dd_rows 표에 넣고 dedup.judge로 쌍 관계를 정한다. cross_pairs는 원천 행 ↔ 장소 쌍만이다."""
    large, container = dedup.feature_flags("d.category")
    from .selection import _roles_table
    _roles_table(con)
    has_db = con.execute("SELECT EXISTS (SELECT 1 FROM db WHERE NOT merged)").fetchone()[0]
    # 원천과 DB를 나누는 번호로만 사용한다. 판정·연결·보류 산출물에 원천 번호 순서는 전달되지 않는다.
    con.execute(f"""
        CREATE OR REPLACE TEMP TABLE dd_rows AS
        SELECT row_number() OVER () AS rid, p.source, p.source_id, p.pool_category, p.name,
               p.name_key,
               list_concat(p.names, CASE WHEN c.name_ko IS NOT NULL AND c.name_ko <> p.name
                                         THEN [struct_pack(value := c.name_ko, lang := 'ko', kind := 'wikidata')] ELSE [] END)
                   AS names,
               p.lat, p.lon, p.country, p.phones, p.address_key, p.own_host, p.wd_qid, p.role, p.large_feature, p.container
        FROM pool p LEFT JOIN cat c ON c.source_ref = p.source_ref WHERE p.in_pool
          AND {str(has_db).lower()}
        UNION ALL
        SELECT {DB_RID_OFFSET} + d.id, 'db', d.id::VARCHAR, d.category, d.name, name_key(d.name),
               list_filter([struct_pack(value := d.name, lang := 'und', kind := 'primary'),
                            struct_pack(value := nullif(d.name_ko, ''), lang := 'ko', kind := 'common')], n -> n.value IS NOT NULL),
               d.latitude, d.longitude, '{code}', {_phones("d.phone")},
               CASE WHEN length(name_key(d.address)) >= {dedup.ADDRESS_MIN_LENGTH} THEN name_key(d.address) END,
               NULL, nullif(d.wikidata_id, ''), m.role, {large}, {container}
        FROM db d
        LEFT JOIN (SELECT d2.category, arg_max(m.role, length(m.label_prefix)) AS role
                   FROM (SELECT DISTINCT category FROM db WHERE NOT merged) d2
                   JOIN role_map m ON starts_with(d2.category, m.label_prefix) GROUP BY 1) m ON m.category = d.category
        WHERE NOT d.merged""")
    dedup.judge(con, split_at=DB_RID_OFFSET)
    con.execute(f"""
        CREATE OR REPLACE TEMP TABLE cross_pairs AS
        SELECT CASE WHEN p.a_rid >= {DB_RID_OFFSET} THEN p.a_rid ELSE p.b_rid END - {DB_RID_OFFSET} AS place_id,
               r.source || ':' || r.source_id AS source_ref, p.relation, p.rule, p.meters, p.a_name, p.b_name
        FROM dedup_pairs p
        JOIN dd_rows r ON r.rid = CASE WHEN p.a_rid >= {DB_RID_OFFSET} THEN p.b_rid ELSE p.a_rid END
        WHERE (p.a_rid >= {DB_RID_OFFSET}) <> (p.b_rid >= {DB_RID_OFFSET})""")


def _phones(column):
    """DB 전화 한 칸 → dd_rows phones(끝자리 목록). candidates._phone_tails와 같은 정규화다."""
    from .candidates import _phone_tails
    return _phone_tails(f"CASE WHEN {column} = '' THEN []::VARCHAR[] ELSE [{column}] END")


def _classify(con):
    """카탈로그 행마다 DB 대조 결과: linked(이어짐)·hold(보류)·distinct(DB에 같은 장소 없음)."""
    # 병합된 장소도 FSQ id를 점유하므로 대표·구성원 사이의 소유권 충돌은 보류해야 한다.
    con.execute("""
        CREATE OR REPLACE TEMP TABLE judged AS
        WITH members AS (SELECT source_ref, source_ref AS member FROM cat
                         UNION ALL SELECT source_ref, unnest(member_refs) FROM cat),
             linked AS (SELECT m.source_ref, list(DISTINCT r.place_id ORDER BY r.place_id) AS place_ids
                        FROM members m JOIN refs r ON r.ref = m.member GROUP BY 1),
             taken AS (SELECT DISTINCT m.source_ref FROM members m JOIN fsq_owners f ON f.source_ref = m.member
                       LEFT JOIN linked l ON l.source_ref = m.source_ref
                       WHERE NOT list_contains(coalesce(l.place_ids, []), f.id) OR f.merged),
             rel AS (SELECT source_ref, list_sort(list(DISTINCT relation || ':' || rule)) AS rules,
                            count(DISTINCT place_id) FILTER (WHERE relation = 'SAME') AS same_places,
                            bool_or(relation IN ('REVIEW', 'PART_OF')) AS unsure
                     FROM cross_pairs GROUP BY 1)
        SELECT c.source_ref,
               CASE WHEN len(l.place_ids) > 1 OR c.source_ref IN (SELECT source_ref FROM taken) THEN 'hold'
                    WHEN len(l.place_ids) = 1 THEN 'linked'
                    WHEN coalesce(r.same_places, 0) > 0 OR coalesce(r.unsure, false) THEN 'hold'
                    ELSE 'distinct' END AS status,
               coalesce(l.place_ids, []) AS linked_places,
               coalesce(r.rules, []) || CASE WHEN len(l.place_ids) > 1 THEN ['HOLD:conflicting_refs']
                                             WHEN c.source_ref IN (SELECT source_ref FROM taken)
                                             THEN ['HOLD:source_id_taken'] ELSE [] END AS rules
        FROM cat c LEFT JOIN rel r USING (source_ref) LEFT JOIN linked l USING (source_ref)""")
    con.execute("""
        CREATE OR REPLACE TEMP TABLE holds AS
        SELECT j.source_ref, c.name, c.category, c.latitude, c.longitude, c.outcome, j.rules,
               (SELECT list(struct_pack(place_id := x.place_id, relation := x.relation, rule := x.rule, meters := x.meters)
                            ORDER BY x.place_id, x.relation, x.rule, x.meters)
                FROM cross_pairs x WHERE x.source_ref = j.source_ref) AS against
        FROM judged j JOIN cat c USING (source_ref) WHERE j.status = 'hold'""")
    out = dict(con.execute("SELECT status, count(*) FROM judged GROUP BY 1").fetchall())
    out["hold_rules"] = dict(con.execute("""SELECT r, count(*) FROM (SELECT unnest(rules) AS r FROM judged WHERE status = 'hold')
                                            GROUP BY 1 ORDER BY 2 DESC, 1 LIMIT 12""").fetchall())
    return out


def _insert_new(conn, con, config, max_new, dry_run, log, wikidata_matched=False):
    from psycopg import Rollback, sql
    out = select_new(con, config)
    if dry_run or max_new <= 0:
        out["remaining"] = out["new_candidates"] - out["no_region"]
        return out
    checked = _wikidata_check(con, "new_rows", wikidata_matched)
    evidence = archive_projection({r[0] for r in con.execute("DESCRIBE new_rows").fetchall()})
    rows = con.execute(f"""
        SELECT name, name_ko, address, latitude, longitude, category, db_region, source, fsq_place_id, wikidata_id,
               wikidata_sitelinks, source_ref, member_refs, {checked}, {evidence}
        FROM new_rows WHERE db_region IS NOT NULL
        ORDER BY outcome = 'recommend' DESC, role IN ('destination', 'experience') DESC, source_ref
        LIMIT {int(max_new)}""").fetchall()
    for (name, name_ko, address, lat, lon, category, region, source, fsq, qid, sitelinks, ref, members,
         checked, hours, hours_kind, claims) in rows:
        source_refs = sorted({ref, *(members or [])})
        lock_refs = [*source_refs, f"fsq:{fsq}"] if fsq else source_refs
        with conn.transaction() as tx:
            # 앱과 같은 원천 키를 같은 순서로 잠가 두 판의 공유 구성원도 직렬화한다.
            conn.execute("""SELECT pg_advisory_xact_lock(hashtextextended('place-promote:ref:' || k, 0))
                            FROM (SELECT DISTINCT k COLLATE "C" AS k FROM unnest(%s::text[]) AS x(k)) keys
                            ORDER BY k""", (lock_refs,))
            if conn.execute("""SELECT 1 FROM unnest(%s::text[]) AS t(ref) JOIN place_source_refs r
                               ON r.source = split_part(ref, ':', 1) AND r.source_record_id = substr(ref, strpos(ref, ':')+1)
                               LIMIT 1""", (source_refs,)).fetchone():
                continue
            # Wikidata 없이 만든 판이면 매칭 배치가 이 장소를 다시 보도록 매칭 시각을 비운다(보강이 매칭을 기다린다).
            inserted = conn.execute("""
                INSERT INTO places (name, name_ko, address, latitude, longitude, category, region, country, source,
                                    fsq_place_id, wikidata_id, wikidata_sitelinks, wikidata_matched_at,
                                    opening_hours, opening_hours_source, active)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, CASE WHEN %s THEN now() END, %s, %s, true)
                ON CONFLICT (fsq_place_id) DO NOTHING RETURNING id""",
                                    (name[:255], name_ko, address or "", lat, lon, category, region, config.code, source,
                                     fsq, qid, sitelinks, checked, hours, hours_source(hours, hours_kind))).fetchone()
            if not inserted:
                continue
            saved = conn.execute("""INSERT INTO place_source_refs (source, source_record_id, place_id)
                                    SELECT split_part(ref, ':', 1), substr(ref, strpos(ref, ':') + 1), %s
                                    FROM unnest(%s::text[]) AS t(ref) ORDER BY ref
                                    ON CONFLICT (source, source_record_id) DO NOTHING""", (inserted[0], source_refs))
            if saved.rowcount != len(source_refs):
                raise Rollback(tx)
            if claims and claims != "[]":
                restore_claims(conn, sql.SQL("SELECT %s AS place_id,%s::jsonb AS claims"), (inserted[0], claims))
            if config.raw.get("build", {}).get("enqueue_promoted", False):
                conn.execute("""INSERT INTO place_enrich_requests (place_id) VALUES (%s)
                                ON CONFLICT (place_id) DO NOTHING""", (inserted[0],))
            out["inserted"] += 1
    out["remaining"] = out["new_candidates"] - out["no_region"] - out["inserted"]
    log(f"[{config.code}] 새 장소 {out['inserted']}곳 넣음(남은 후보 {out['remaining']}곳)")
    return out


def select_new(con, config):
    """distinct 카탈로그 행 가운데 DB에 넣을 행(new_rows 표)과 그 수. 실제 적재와 독립 검증(bench/sync_eval)이 같이 쓴다."""
    spec = config.raw.get("build") or {}
    outcomes = spec.get("db_outcomes", ["recommend"])
    budget_missing = False
    if spec.get("db_select") == "budget":
        # 예산 선정을 기록하지 않은 구판은 새 장소의 DB 적재 근거가 없다.
        budget_missing = "db_selected" not in {r[0] for r in con.execute("DESCRIBE cat").fetchall()}
        selected = "false" if budget_missing else "coalesce(c.db_selected, false)"
    else:
        selected = f"c.outcome IN ({', '.join(repr(o) for o in outcomes)})"
    cell = REGION_KM / 111
    # 가장 가까운 기존 장소의 지역. 격자 칸(REGION_KM)과 이웃 칸만 봐서 장소마다 전체를 훑지 않는다.
    con.execute(f"""
        CREATE TEMP TABLE new_rows AS
        WITH picked AS (SELECT c.* FROM cat c JOIN judged j USING (source_ref)
                        WHERE j.status = 'distinct' AND {selected}),
             cells AS (SELECT region, latitude, longitude, floor(latitude / {cell})::BIGINT AS ci,
                              floor(longitude / {cell})::BIGINT AS cj
                       FROM db WHERE active AND NOT merged AND region <> ''),
             around AS (SELECT p.source_ref, floor(p.latitude / {cell})::BIGINT + di AS ci,
                               floor(p.longitude / {cell})::BIGINT + dj AS cj, p.latitude, p.longitude
                        FROM picked p, (SELECT unnest([-1, 0, 1]) AS di), (SELECT unnest([-1, 0, 1]) AS dj)),
             nearest AS (SELECT a.source_ref, arg_min(c.region, (pow(c.latitude - a.latitude, 2) + pow(c.longitude - a.longitude, 2), c.region))
                                AS db_region
                         FROM around a JOIN cells c USING (ci, cj)
                         WHERE abs(c.latitude - a.latitude) < {cell} AND abs(c.longitude - a.longitude) < {cell * 1.3}
                         GROUP BY 1)
        SELECT p.*, n.db_region FROM picked p LEFT JOIN nearest n USING (source_ref)""")
    famous = con.execute(f"SELECT count(*) FROM new_rows WHERE coalesce(wikidata_sitelinks, 0) >= {FAMOUS_SITELINKS}").fetchone()[0]
    con.execute(f"""INSERT INTO holds SELECT source_ref, name, category, latitude, longitude, outcome, ['HOLD:famous_unmatched'], []
                    FROM new_rows WHERE coalesce(wikidata_sitelinks, 0) >= {FAMOUS_SITELINKS}""")
    con.execute(f"DELETE FROM new_rows WHERE coalesce(wikidata_sitelinks, 0) >= {FAMOUS_SITELINKS}")
    backlog = con.execute("SELECT count(*), count(db_region) FROM new_rows").fetchone()
    distinct = con.execute("SELECT count(*) FROM judged WHERE status = 'distinct'").fetchone()[0]
    return {"new_candidates": backlog[0], "no_region": backlog[0] - backlog[1], "inserted": 0, "famous_held": famous,
            "catalog_only": distinct - backlog[0] - famous, "budget_selection_missing": budget_missing}


def _wikidata_check(con, table, legacy_checked, prefix=""):
    cols = {row[0] for row in con.execute(f"DESCRIBE {table}").fetchall()}
    return f"coalesce({prefix}wikidata_checked, false)" if "wikidata_checked" in cols else str(bool(legacy_checked)).lower()


def _apply_changes(conn, con, dry_run, wikidata_matched=False):
    """대표 원천 행과 DB 값이 다른 필드만 고친다. 좌표 이동·이름 변경도 같은 장소 id로 둔다.
    판끼리의 변경 목록이 아니라 DB 현재 값과 견줘, 보고만 하던 기간·건너뛴 판의 변경도 빠지지 않고 고친 뒤에는 차이가 없다."""
    moved = ("2 * 6371000 * asin(sqrt(pow(sin(radians(c.latitude - d.latitude) / 2), 2) + cos(radians(d.latitude)) "
             "* cos(radians(c.latitude)) * pow(sin(radians(c.longitude - d.longitude) / 2), 2)))")
    checked = _wikidata_check(con, "cat", wikidata_matched, "c.")
    preferred = (f"{checked} AND d.active AND NOT d.wikidata_checked "
                 "AND coalesce(d.wikidata_id,'') IN ('', coalesce(c.wikidata_id, ''))")
    rows = con.execute(f"""
        SELECT d.id,
               CASE WHEN left(c.name, 255) <> d.name AND c.name <> '' THEN left(c.name, 255) END,
               CASE WHEN c.address <> d.address AND c.address <> '' THEN c.address END,
               CASE WHEN c.category <> d.category AND c.category NOT IN ('', 'Unknown') THEN c.category END,
               CASE WHEN {moved} > {catalog.MOVED_METERS} THEN c.latitude END, c.longitude,
               ({preferred}) AS wikidata_checked, c.wikidata_id, c.wikidata_sitelinks
        FROM refs r JOIN cat c ON c.source_ref = r.ref JOIN db d ON d.id = r.place_id
        JOIN judged j ON j.source_ref = r.ref
        WHERE split_part(r.ref, ':', 1) = d.source AND NOT d.merged AND j.status = 'linked'
        QUALIFY count(*) OVER (PARTITION BY d.id) = 1""").fetchall()
    updates = [row for row in rows if any(row[1:4]) or row[4] is not None or row[6]]
    changes = dict(con.execute("SELECT change, count(*) FROM changes GROUP BY 1").fetchall())
    out = {"source_changes": changes, "db_updated": len(updates), "recorded_only": con.execute("""
        SELECT count(*) FROM changes ch JOIN refs r ON r.ref = ch.source_ref JOIN db d ON d.id = r.place_id
        WHERE ch.change = 'changed' AND split_part(ch.source_ref, ':', 1) <> d.source""").fetchone()[0]}
    out["fields"] = {f: sum(1 for u in updates if u[i] is not None)
                     for i, f in ((1, "name"), (2, "address"), (3, "category"), (4, "location"))}
    out["wikidata_checks_ready"] = sum(row[6] for row in updates)
    if not dry_run and updates:
        with conn.transaction(), conn.cursor() as cur:
            cur.executemany("""
                UPDATE places SET name = coalesce(%s, name), address = coalesce(%s, address),
                    category = coalesce(%s, category), latitude = coalesce(%s, latitude),
                    longitude = CASE WHEN %s::float8 IS NULL THEN longitude ELSE %s END, updated_at = now()
                WHERE id = %s AND merged_into_id IS NULL
                """, [(name, address, category, lat, lat, lon, pid)
                      for pid, name, address, category, lat, lon, _, _, _ in updates
                      if any((name, address, category)) or lat is not None])
            cur.executemany("""
                UPDATE places SET wikidata_id = coalesce(nullif(wikidata_id,''), nullif(%s,'')),
                    wikidata_sitelinks = coalesce(%s,0), wikidata_matched_at = now()
                WHERE id = %s AND active AND merged_into_id IS NULL AND wikidata_matched_at IS NULL
                  AND (nullif(wikidata_id,'') IS NULL OR wikidata_id = nullif(%s,''))
                """, [(qid, sitelinks, pid, qid) for pid, _, _, _, _, _, checked, qid, sitelinks in updates if checked])
    return out


def _missing(conn, con):
    """원천에서 사라진(원천 풀에 없는) 행에 이어진 장소. 다른 원천에 있거나 폐업 근거가 없으면 기록만 한다."""
    con.execute("""
        CREATE TEMP TABLE gone AS
        SELECT r.place_id, r.ref FROM refs r WHERE r.ref NOT IN (SELECT source_ref FROM pool)
          AND split_part(r.ref, ':', 1) IN (SELECT DISTINCT source FROM pool)""")
    con.execute("""CREATE TEMP TABLE missing_places AS SELECT DISTINCT place_id FROM gone g
                                           WHERE NOT EXISTS (SELECT 1 FROM refs o WHERE o.place_id = g.place_id
                                                             AND o.ref IN (SELECT source_ref FROM pool))""")
    places = [r[0] for r in con.execute("SELECT place_id FROM missing_places").fetchall()]
    closed = 0
    if conn is None:
        closed = con.execute("SELECT count(*) FROM closed_facts JOIN missing_places USING (place_id)").fetchone()[0]
    elif places:
        closed = conn.execute("""SELECT count(DISTINCT place_id) FROM place_fact_claims WHERE place_id = ANY(%s)
                                 AND field = 'listing_status' AND superseded_at IS NULL AND value ->> 'status' = 'closed'""",
                              (places,)).fetchone()[0]
    return {"source_gone": con.execute("SELECT count(DISTINCT place_id) FROM gone").fetchone()[0],
            "no_other_source": len(places), "closure_candidates": closed}


def main():
    import argparse
    from . import countries
    parser = argparse.ArgumentParser()
    parser.add_argument("--country", required=True)
    parser.add_argument("--apply", action="store_true", help="DB에 쓴다. 없으면 판정 보고만 한다")
    parser.add_argument("--max-new", type=int)
    args = parser.parse_args()
    config = countries.load(args.country)
    from .cycle import _file_lock
    lock = _file_lock(config.code)
    if lock is None:
        raise SystemExit(f"{config.code} 주기가 돌고 있다. 끝난 뒤 다시 실행한다")
    try:
        import psycopg

        with psycopg.connect(os.environ[config.database["dsn_env"]], autocommit=True) as conn:
            print(json.dumps(run(conn, config, dry_run=not args.apply, max_new=args.max_new), ensure_ascii=False, indent=1,
                             default=str))
    finally:
        lock.close()


if __name__ == "__main__":
    main()
