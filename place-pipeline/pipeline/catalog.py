"""
나라 장소 카탈로그 구축. 원천 스냅샷(나라 설정 sources) → 공통 후보 → 출처 간 연결·증거 → 역할·등급 선별 → 풀 안 중복 병합 →
OSM·위키보야주 근거 → 다시 선별 → 저장 정책 → 카탈로그 Parquet과 직전 판 대비 변경 목록. 규칙은 각 모듈(candidates·evidence·
selection·dedup·osm_link·wikivoyage·storage_policy)에 있고 여기서는 순서와 입출력만 정한다. DB에는 쓰지 않는다(적재는 sync).

  출력  build/catalog/<코드>/<판>/catalog/<코드>.parquet  PlaceCatalog 계약 열 + role·outcome(추천 등급). PlaceCatalog는 폴더의
                                                         *.parquet를 모두 읽어 카탈로그만 따로 폴더에 둔다
        build/catalog/serving/<코드>.parquet         나라별 current 카탈로그 링크(place.catalog.path로 쓰는 폴더)
        build/catalog/<코드>/<판>/changes.parquet   source_ref별 new·changed·dropped(직전 판에 있었는데 이번에 없음)
        build/catalog/<코드>/<판>/pool.parquet      원천 행 전부(source_ref·이름 키·좌표·FSQ id·군집 대표). sync가 DB 장소를 잇는 데 쓴다
        build/catalog/<코드>/<판>/manifest.json     원천 판·단계별 행 수·소요
        build/catalog/<코드>/current               마지막으로 끝까지 만든 판(링크)
  판    version(): 원천 지문 + Wikidata 판정 목록 + 구축 규칙·코드 + 동기화 키(SYNC_KEYS)를 뺀 build 설정. 같으면 다시 만들지 않는다.

나라 설정 build 절: policy(storage_policy.Policy 인자), lat_range(OSM 연결 위도 띠 범위), name_ko_from_name(현지어가 한국어인 나라),
wikidata(스냅샷 경로, 옆에 -area·brand·business·kind 목록), geonames(광역 판정), db_budget(나라 DB를 예산 정책으로 고르는 나라만:
places 상한·shares 역할 몫·destinations 여행지·floors 여행지별 최소치). 예산은 나라마다 DB 성능·품질 측정으로 정하고 전역 상한은 없다.
"""
from __future__ import annotations

import json
import os
import shutil
import time

from . import candidates, countries, names
from .storage_policy import Policy

ROOT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "build", "catalog")
DUCKDB_MEMORY = "3GB"
# 큰 벡터 열도 운영 DuckDB의 256MB 안에서 읽을 수 있도록 저장 묶음을 제한한다.
SERVING_ROW_GROUP_SIZE = 4096
# 같은 원천 행의 좌표가 이만큼 넘게 움직이면 변경으로 본다(원천 좌표 보정의 흔한 폭보다 크다).
MOVED_METERS = 50
# 새 판 카탈로그가 직전 판보다 이 비율 넘게 줄면 규칙·원천 이상으로 보고 current를 바꾸지 않는다(원천 갱신 검증과 같은 폭).
MAX_SHRINK = 0.2
# current 말고 남겨 둘 지난 판 수. 되돌릴 판이 있어야 하고, 판마다 원천 풀 전체를 담아 다 남기면 디스크가 계속 는다.
KEEP_VERSIONS = 2
# 카탈로그 결과와 무관한 build 설정(DB 동기화 방식). 바꿔도 판을 다시 만들지 않는다.
SYNC_KEYS = ("sync_mode", "max_new_per_run", "db_outcomes", "db_select")
# 지명 항목에 이어진 행 가운데 이 분류는 섬·곶·국립공원·스키장처럼 그 자체가 방문지라 남긴다.
VISITABLE_AREA_PREFIXES = ("Landmarks and Outdoors > ", "Sports and Recreation")
NOT_VISITABLE_AREA_PREFIXES = ("Landmarks and Outdoors > Historic and Protected Site", "Landmarks and Outdoors > Monument",
                               "Landmarks and Outdoors > Plaza", "Landmarks and Outdoors > Bridge")


def version_dir(code, version):
    return os.path.join(ROOT, code, version)


# 카탈로그 결과를 바꾸는 규칙 파일·코드. 하나라도 바뀌면 판이 바뀌어 다시 만든다.
_RULE_FILES = ("name_rules.tsv", "item_kinds.tsv", "overture_categories.csv", "roles.tsv", "osm_roles.tsv",
               "wikivoyage_sections.tsv", "url_hosts.tsv", "catalog.py", "candidates.py", "evidence.py", "identity.py",
               "selection.py", "dedup.py", "osm_link.py", "wikivoyage.py", "storage_policy.py", "budget_policy.py",
               "policy.py", "rules.py", "categories.py", "names.py", "geonames.py", "metrics.py", "snapshot.py")


def version(config, *, source_digest=None):
    """원천 판 + Wikidata 연결 판정 목록 + 구축 규칙·코드 + 나라 build 설정의 지문."""
    import hashlib
    from .cycle import source_fingerprint
    from .releases import wikidata_list
    digest = hashlib.sha256((source_digest if source_digest is not None else source_fingerprint(config)).encode())
    here = os.path.dirname(os.path.abspath(__file__))
    paths = [os.path.join(here, f) for f in _RULE_FILES]
    if config.sources.get("wikidata"):
        paths += [wikidata_list(config.path(config.sources["wikidata"]), n) + ".manifest.json"
                  for n in ("area", "brand", "business", "kind")]
    spec = config.raw.get("build") or {}
    if (spec.get("db_budget") or {}).get("destinations"):
        paths.append(config.path(spec["db_budget"]["destinations"]))
    if spec.get("geonames"):
        paths.append(config.path(spec["geonames"]))
    for path in paths:
        if os.path.exists(path):
            with open(path, "rb") as f:
                while chunk := f.read(1 << 20):
                    digest.update(chunk)
    digest.update(json.dumps({k: v for k, v in spec.items() if k not in SYNC_KEYS}, sort_keys=True).encode())
    return digest.hexdigest()[:16]


def catalog_file(version_path, code):
    return os.path.join(version_path, "catalog", f"{code.lower()}.parquet")


def current(code):
    """마지막으로 만든 판의 폴더. 없으면 None."""
    link = os.path.join(ROOT, code, "current")
    return os.path.realpath(link) if os.path.exists(link) else None


def build(config, version, log=print):
    """판 하나를 만든다. 반환은 manifest. 중간에 실패하면 current를 바꾸지 않는다.
    이미 끝까지 만든 판이면 다시 만들지 않고 current만 그 판으로 돌린다(교체 직전 중단·원천 되돌리기)."""
    spec = config.raw.get("build") or {}
    out = version_dir(config.code, version)
    if os.path.exists(os.path.join(out, "manifest.json")):
        with open(os.path.join(out, "manifest.json"), encoding="utf-8") as f:
            manifest = json.load(f)
        _point_current(config.code, version)
        return manifest
    work = out + ".work"
    shutil.rmtree(work, ignore_errors=True)
    os.makedirs(work)
    started = time.monotonic()
    con = _connect(os.path.join(work, "build.duckdb"), work, spec.get("duckdb_memory", DUCKDB_MEMORY), spec.get("threads", 2))
    steps = {}

    def step(name, fn):
        t = time.monotonic()
        fn()
        steps[name] = round(time.monotonic() - t, 1)
        log(f"[{config.code}] 카탈로그 {name} {steps[name]}초")

    raw = _raw(config)
    wd = _wikidata(con, config, spec)
    step("candidates", lambda: candidates.build(con, raw.get("overture"), raw.get("overture_release"), raw.get("fsq"),
                                                raw.get("fsq_release"), "candidates"))
    from . import dedup, evidence, osm_link, selection, storage_policy, wikivoyage
    step("evidence", lambda: evidence.build(con, "candidates", raw.get("fsq"), "evidence", wd.get("raw"), wd.get("area"),
                                            wd.get("brand"), wd.get("business"), wd.get("kind")))
    step("selection", lambda: selection.build(con, "evidence", "candidates", raw.get("fsq"), None, "selection"))
    step("dedup", lambda: dedup.build(con, "evidence", "candidates", "selection", work_dir=work))
    if raw.get("osm"):
        step("osm", lambda: osm_link.build(con, "evidence_dedup", "candidates", raw["osm"], wd.get("raw"), "selection",
                                           tuple(spec.get("lat_range", (-90, 90)))))
    if raw.get("wikivoyage"):
        extra = "place_names_extra" if raw.get("osm") else None
        if extra:
            con.execute("CREATE OR REPLACE TEMP VIEW place_names_extra AS SELECT source, source_id, value FROM place_names")
        step("wikivoyage", lambda: wikivoyage.link(con, raw["wikivoyage"], "evidence_dedup", "candidates",
                                                   "wikivoyage_links", extra, wd.get("raw")))
    step("selection_plus", lambda: selection.build(con, "evidence_dedup", "candidates", raw.get("fsq"), None, "selection_plus",
                                                   osm="osm_evidence" if raw.get("osm") else None,
                                                   wikivoyage="wikivoyage_links" if raw.get("wikivoyage") else None))
    policy = Policy(**{k: tuple(v) if isinstance(v, list) else v for k, v in spec.get("policy", {"name": "rec"}).items()})
    step("policy", lambda: storage_policy.build(con, policy, "selection_plus", "stored"))
    if spec.get("db_budget"):
        step("budget", lambda: _budget(con, config, spec, wd, bool(raw.get("wikivoyage"))))
    os.makedirs(os.path.join(work, "catalog"))
    path = catalog_file(work, config.code)
    step("export", lambda: _export(con, config, spec, wd, path))
    step("pool", lambda: _export_pool(con, os.path.join(work, "pool.parquet")))
    previous = current(config.code)
    changes = os.path.join(work, "changes.parquet")
    step("changes", lambda: _changes(con, path, catalog_file(previous, config.code) if previous else None, changes))
    counts = {
        "candidates": _count(con, "candidates"),
        "candidates_by_source": dict(con.execute("SELECT source, count(*) FROM candidates GROUP BY 1").fetchall()),
        "pool": _count(con, "evidence"),
        "after_dedup": _count(con, "evidence_dedup"),
        "merged_clusters": con.execute("SELECT count(DISTINCT cluster_id) FROM place_clusters WHERE status = 'merged'").fetchone()[0],
        "outcome": dict(con.execute("SELECT outcome, count(*) FROM selection_plus GROUP BY 1").fetchall()),
        "kept": con.execute("SELECT count(*) FROM stored WHERE kept").fetchone()[0],
        "catalog": con.execute(f"SELECT count(*) FROM read_parquet('{path}')").fetchone()[0],
        "changes": dict(con.execute(f"SELECT change, count(*) FROM read_parquet('{changes}') GROUP BY 1").fetchall()),
    }
    con.close()
    os.remove(os.path.join(work, "build.duckdb"))
    _check_size(previous, config.code, counts["catalog"])
    manifest = {"country": config.code, "version": version, "previous": os.path.basename(previous) if previous else None,
                "sources": raw.get("releases", {}), "policy": spec.get("policy"), "wikidata": bool(wd.get("raw")),
                "counts": counts, "seconds": steps, "total_seconds": round(time.monotonic() - started, 1)}
    with open(os.path.join(work, "manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=1, default=str)
    shutil.rmtree(out, ignore_errors=True)
    os.replace(work, out)
    _point_current(config.code, version)
    _prune_versions(config.code)
    return manifest


def _connect(path, work, memory, threads):
    """원천이 큰 나라는 출처 간 연결 단계가 메모리를 많이 써서 나라 설정 build.duckdb_memory·threads로 정한다."""
    import duckdb
    con = duckdb.connect(path, config={"memory_limit": memory, "threads": threads, "temp_directory": os.path.join(work, "tmp"),
                                       "preserve_insertion_order": False})
    # 무인 실행 로그에 진행 표시줄이 수 MB씩 쌓인다.
    con.execute("SET enable_progress_bar = false")
    candidates.register_functions(con)
    for fn in ("exact_key", "bare_key"):
        if not con.execute("SELECT count(*) FROM duckdb_functions() WHERE function_name = ?", [fn]).fetchone()[0]:
            con.create_function(fn, getattr(names, fn), ["VARCHAR"], "VARCHAR", null_handling="special")
    return con


def _raw(config):
    """원천 이름 → read_parquet 식. 판 이름(release)은 매니페스트에서 읽는다."""
    out, releases = {}, {}
    for name in ("overture", "fsq", "osm"):
        value = config.sources.get(name)
        if value and os.path.exists(config.path(value)):
            path = config.path(value)
            out[name] = f"read_parquet('{path}')"
            manifest = path + ".manifest.json"
            release = None
            if os.path.exists(manifest):
                with open(manifest, encoding="utf-8") as f:
                    release = json.load(f).get("release")
            out[f"{name}_release"] = releases[name] = release
    wv = [config.path(p) for p in (config.sources.get("wikivoyage") or "").split(",") if p]
    if wv and all(os.path.exists(p) for p in wv):
        out["wikivoyage"] = "read_parquet([" + ", ".join(f"'{p}'" for p in wv) + "])"
    out["releases"] = releases
    if "overture" not in out and "fsq" not in out:
        raise RuntimeError(f"{config.code}: 카탈로그를 만들 원천(Overture·FSQ)이 없다")
    return out


def _wikidata(con, config, spec):
    """스냅샷과 연결 판정 목록 표. 스냅샷이나 목록 하나라도 없으면 Wikidata 없이 만든다(evidence가 목록 없이 잇지 않는다)."""
    from .releases import wikidata_list
    value = config.sources.get("wikidata")
    if not value:
        return {}
    path = config.path(value)
    lists = {name: wikidata_list(path, name) for name in ("area", "brand", "business", "kind")}
    if not os.path.exists(path) or not all(os.path.exists(p) for p in lists.values()):
        return {}
    out = {"raw": f"read_parquet('{path}')"}
    for name, p in lists.items():
        con.execute(f"CREATE OR REPLACE TABLE wd_{name} AS SELECT * FROM read_parquet('{p}')")
        out[name] = f"wd_{name}"
    return out


def _budget(con, config, spec, wd, has_wikivoyage):
    """DB에 둘 행(db_selected). 나라 DB를 예산 정책(budget_policy: 상한·역할 몫·여행지 반경·여행지별 최소치)으로 고른 나라는 같은
    정책으로 고른다. 카탈로그에는 영향이 없고, sync가 build.db_select = budget일 때 이 표시만 본다."""
    from . import budget_policy
    budget = spec["db_budget"]
    if not wd.get("raw"):
        raise RuntimeError(f"{config.code}: 예산 정책은 Wikidata 스냅샷이 있어야 한다(유명 항목 판정)")
    dumps = config.path(spec["geonames"])
    con.execute(f"""CREATE OR REPLACE TEMP TABLE settlements AS
                    SELECT CAST(column04 AS DOUBLE) AS lat, CAST(column05 AS DOUBLE) AS lon, TRY_CAST(column14 AS BIGINT) AS pop
                    FROM read_csv('{dumps}', delim='\t', header=false, quote='', all_varchar=true, null_padding=true)
                    WHERE column06 = 'P'""")
    if not has_wikivoyage:
        con.execute("CREATE OR REPLACE TEMP TABLE wikivoyage_links AS SELECT NULL::VARCHAR AS source, NULL::VARCHAR AS source_id, "
                    "NULL::INTEGER AS wv_articles WHERE false")
    budget_policy.values(con, "stored", "evidence_dedup", "wikivoyage_links", "settlements", wd["raw"],
                         "(SELECT qid FROM wd_area)")
    regions = None
    floors = budget.get("floors")
    if budget.get("destinations"):
        with open(config.path(budget["destinations"]), encoding="utf-8") as f:
            data = json.load(f)
        items = data if isinstance(data, list) else data["destinations"]
        con.execute("CREATE OR REPLACE TEMP TABLE destinations (name VARCHAR, lat DOUBLE, lon DOUBLE, km DOUBLE)")
        con.executemany("INSERT INTO destinations VALUES (?, ?, ?, ?)",
                        [(d["name"], d["lat"], d["lng"], d["radiusKm"]) for d in items if d["country"] == config.code])
        con.execute("CREATE OR REPLACE TEMP TABLE base_kept AS SELECT * FROM stored WHERE kept AND source <> 'osm'")
        regions = budget_policy.assign_destinations(con, "base_kept", "destinations", "budget_destinations", temp=True)
        if gateway_lodging := budget.get("gateway_lodging"):
            gateways = {g["name"]: (g["lat"], g["lng"])
                        for d in items if d["country"] == config.code for g in d.get("gateways", ())}
            gateways.update({g["name"]: (g["lat"], g["lng"]) for g in gateway_lodging.get("stations", ())})
            if gateways:
                con.execute("CREATE OR REPLACE TEMP TABLE lodging_gateways (name VARCHAR, lat DOUBLE, lon DOUBLE, km DOUBLE)")
                con.executemany("INSERT INTO lodging_gateways VALUES (?, ?, ?, ?)",
                                [(name, lat, lon, gateway_lodging["radius_km"])
                                 for name, (lat, lon) in sorted(gateways.items())])
                max_transit = gateway_lodging.get("max_transit_per_gateway", 0)
                regions = budget_policy.add_gateway_lodging(con, regions, "base_kept", "budget_values",
                                                            "lodging_gateways", gateway_lodging["max_per_gateway"],
                                                            max_transit=max_transit)
                if max_transit:
                    floors = dict(budget_policy.DESTINATION_FLOORS if floors is None else floors)
                    floors["transit"] = max_transit
    sight, food, support = (x / 100 for x in budget["shares"])
    budget_policy.build(con, "stored", "budget_values", budget["places"], "db_budget",
                        {"sight": sight, "food": food, "support": support}, regions, floors)


def _export(con, config, spec, wd, path):
    """PlaceCatalog 계약 열로 쓴다. 지역은 GeoNames 광역 키(나라:adm1:코드)이고, DB에 넣을 때 sync가 그 DB 지역으로 다시 정한다.
    wikidata_checked는 이 판이 Wikidata 스냅샷과 견줘 wikidata_id·sitelinks를 정했는지다. 승격한 장소는 이 값이 참이면 DB의
    지역 단위 Wikidata 매칭을 기다리지 않고 보강 대상이 된다(지역 단위 매칭은 승격 장소의 광역 지역을 다루지 않는다)."""
    from . import geonames
    area = ""
    if wd.get("area"):
        _area_rows(con, wd)
        area = "AND (s.source, s.source_id) NOT IN (SELECT source, source_id FROM area_rows)"
    con.execute(f"""CREATE OR REPLACE TEMP TABLE catalog_rows AS
                    SELECT s.*, s.source || ':' || s.source_id AS rid FROM stored s WHERE s.kept {area}""")
    region, admin1 = "NULL::VARCHAR", "NULL::VARCHAR"
    dumps = [config.path(spec["geonames"])] if spec.get("geonames") else []
    if dumps and os.path.exists(dumps[0]):
        con.execute(f"CREATE OR REPLACE TEMP TABLE catalog_points AS SELECT rid, '{config.code}' AS country, lat, lon FROM catalog_rows")
        geonames.admin1_regions(con, "catalog_points", dumps, "catalog_admin1")
        region, admin1 = "a.admin1_key", "a.admin1_name"
    admin_join = "LEFT JOIN catalog_admin1 a ON a.rid = r.rid" if dumps and os.path.exists(dumps[0]) else ""
    con.execute("""
        CREATE OR REPLACE TEMP TABLE catalog_aliases AS
        SELECT r.source, r.source_id,
               list_distinct(list(exact_key(c.name)) || list(bare_key(c.name))) AS alias_keys,
               list_sort(list(m.source || ':' || m.source_id)) AS member_refs
        FROM place_clusters r JOIN place_clusters m ON m.cluster_id = r.cluster_id AND NOT m.is_representative
        JOIN candidates c ON c.source = m.source AND c.source_id = m.source_id
        WHERE r.is_representative AND r.status = 'merged' GROUP BY 1, 2""")
    evidence_cols = {r[0] for r in con.execute("DESCRIBE evidence_dedup").fetchall()}
    wd_ko = "e.wd_name_ko" if "wd_name_ko" in evidence_cols else "NULL::VARCHAR"
    wd_qid = "e.wd_qid" if "wd_qid" in evidence_cols else "NULL::VARCHAR"
    sitelinks = "e.wd_sitelinks" if "wd_sitelinks" in evidence_cols else "NULL::INTEGER"
    # 현지어가 한국어인 나라는 원천 이름이 곧 한국어 이름이다. 그 밖의 나라는 Wikidata 한국어 라벨만 쓴다(보강이 나머지를 짓는다).
    has_budget = bool(con.execute("SELECT count(*) FROM duckdb_tables() WHERE table_name = 'db_budget'").fetchone()[0])
    db_selected = "coalesce(b.kept, false)" if has_budget else "NULL::BOOLEAN"
    budget_join = "LEFT JOIN db_budget b USING (source, source_id)" if has_budget else ""
    name_ko = (f"coalesce({wd_ko}, CASE WHEN regexp_matches(r.name, '[가-힣]') THEN r.name END)"
               if spec.get("name_ko_from_name") else wd_ko)
    con.execute(f"""
        COPY (
            SELECT left(r.name, 255) AS name, exact_key(r.name) AS name_key, bare_key(r.name) AS bare_key,
                   {name_ko} AS name_ko, exact_key({name_ko}) AS name_ko_key, NULL::VARCHAR[] AS readings,
                   NULL::VARCHAR AS latin, coalesce(c.address, '') AS address, r.lat AS latitude, r.lon AS longitude,
                   coalesce(r.pool_category, 'Unknown') AS category, {region} AS region, '{config.code}' AS country,
                   {admin1} AS admin1, r.source, CASE WHEN r.source = 'fsq' THEN r.source_id END AS fsq_place_id,
                   {wd_qid} AS wikidata_id, {sitelinks} AS wikidata_sitelinks, NULL::VARCHAR AS place_role,
                   NULL::VARCHAR AS cuisine, NULL::VARCHAR AS description, []::VARCHAR[] AS tags, NULL::VARCHAR AS embedding,
                   coalesce(al.alias_keys, []::VARCHAR[]) AS alias_keys, r.rid AS source_ref,
                   coalesce(al.member_refs, []::VARCHAR[]) AS member_refs, r.role, r.outcome, {db_selected} AS db_selected,
                   {str(bool(wd.get("raw"))).upper()} AS wikidata_checked
            FROM catalog_rows r
            LEFT JOIN evidence_dedup e USING (source, source_id)
            LEFT JOIN candidates c USING (source, source_id)
            LEFT JOIN catalog_aliases al USING (source, source_id)
            {admin_join}
            {budget_join}
            ORDER BY region, floor(r.lat / 0.05), r.lon
        ) TO '{path}' (FORMAT parquet, ROW_GROUP_SIZE {SERVING_ROW_GROUP_SIZE}, COMPRESSION zstd)""")


def _area_rows(con, wd):
    """지명 항목(면·리·군·동네) 자체인 행. Wikidata 항목에서 들어온 행이라 이름이 항목 라벨과 같다. 섬·곶·국립공원처럼
    그 자체가 방문지인 분류는 남기고, 항목 이름을 품은 시설(○○읍성)은 지명이 아니라 남긴다."""
    columns = {r[0] for r in con.execute(f"DESCRIBE SELECT * FROM {wd['raw']}").fetchall()}
    keys = " || ".join([f"[exact_key({c})]" for c in ("ko", "ja", "en") if c in columns]
                       + [f"list_transform(coalesce({c}, []), x -> exact_key(x))" for c in ("labels", "aliases") if c in columns])
    visitable = " OR ".join(f"starts_with(s.pool_category, '{p}')" for p in VISITABLE_AREA_PREFIXES)
    not_visitable = " OR ".join(f"starts_with(s.pool_category, '{p}')" for p in NOT_VISITABLE_AREA_PREFIXES)
    con.execute(f"""
        CREATE OR REPLACE TEMP TABLE area_rows AS
        WITH items AS (SELECT qid, {keys or '[]::VARCHAR[]'} AS keys FROM {wd['raw']} WHERE qid IN (SELECT qid FROM wd_area))
        SELECT s.source, s.source_id FROM stored s JOIN evidence_dedup e USING (source, source_id) JOIN items i ON i.qid = e.wd_qid
        WHERE s.kept AND list_contains(i.keys, exact_key(regexp_replace(s.name, '\\s*[(（].*[)）]$', '')))
          AND NOT (({visitable}) AND NOT ({not_visitable}))""")


def _export_pool(con, path):
    """원천 행 전부. 담기지 않은 행도 DB 장소의 원천 id가 될 수 있고, 원천에서 사라졌는지도 이 표로 본다.
    병합 뒤 풀 행에는 같은 장소 판정(dedup.judge) 열을 함께 둔다. sync가 DB 장소와 같은 규칙으로 견준다."""
    from . import dedup
    dedup._rows(con, "evidence_dedup", "candidates", "selection_plus")
    con.execute(f"""
        COPY (
            SELECT c.source || ':' || c.source_id AS source_ref, c.source, c.source_id, c.name_key, c.lat, c.lon,
                   list_distinct(coalesce(list_transform(c.links, l -> l.id), []::VARCHAR[])
                                 || CASE WHEN c.source = 'fsq' THEN [c.source_id] ELSE []::VARCHAR[] END) AS fsq_ids,
                   d.rid IS NOT NULL AS in_pool, d.pool_basis, d.pool_category, d.name, d.names, d.country, d.phones,
                   d.address_key, d.own_host, d.wd_qid, d.wd_meters, d.role, d.large_feature, d.container, d.info_rank
            FROM candidates c
            LEFT JOIN dd_rows d ON d.source = c.source AND d.source_id = c.source_id
        ) TO '{path}' (FORMAT parquet, COMPRESSION zstd)""")


def _changes(con, path, previous, out):
    """source_ref별 변경. 직전 판이 없으면 모두 new다. 좌표는 MOVED_METERS 넘게 움직였을 때만 바뀐 것으로 본다."""
    if previous is None:
        con.execute(f"""COPY (SELECT source_ref, 'new' AS change, []::VARCHAR[] AS fields FROM read_parquet('{path}'))
                        TO '{out}' (FORMAT parquet)""")
        return
    moved = ("2 * 6371000 * asin(sqrt(pow(sin(radians(n.latitude - o.latitude) / 2), 2) + cos(radians(o.latitude)) "
             "* cos(radians(n.latitude)) * pow(sin(radians(n.longitude - o.longitude) / 2), 2)))")
    con.execute(f"""
        COPY (
            SELECT coalesce(n.source_ref, o.source_ref) AS source_ref,
                   CASE WHEN o.source_ref IS NULL THEN 'new' WHEN n.source_ref IS NULL THEN 'dropped' ELSE 'changed' END AS change,
                   CASE WHEN o.source_ref IS NULL OR n.source_ref IS NULL THEN []::VARCHAR[] ELSE list_filter([
                       CASE WHEN n.name IS DISTINCT FROM o.name THEN 'name' END,
                       CASE WHEN n.address IS DISTINCT FROM o.address THEN 'address' END,
                       CASE WHEN n.category IS DISTINCT FROM o.category THEN 'category' END,
                       CASE WHEN n.outcome IS DISTINCT FROM o.outcome THEN 'outcome' END,
                       CASE WHEN {moved} > {MOVED_METERS} THEN 'location' END], x -> x IS NOT NULL) END AS fields
            FROM read_parquet('{path}') n FULL JOIN read_parquet('{previous}') o USING (source_ref)
        ) TO '{out}' (FORMAT parquet)""")
    con.execute(f"COPY (SELECT * FROM read_parquet('{out}') WHERE change <> 'changed' OR len(fields) > 0) TO '{out}.tmp' "
                "(FORMAT parquet)")
    os.replace(out + ".tmp", out)


def _check_size(previous, code, rows):
    """새 판이 비었거나 직전 판보다 MAX_SHRINK 넘게 줄면 멈춘다. .work 폴더를 남겨 원인을 볼 수 있다."""
    if not rows:
        raise RuntimeError(f"{code}: 새 카탈로그가 비었다")
    if previous:
        import duckdb
        old = duckdb.sql(f"SELECT count(*) FROM read_parquet('{catalog_file(previous, code)}')").fetchone()[0]
        if rows < old * (1 - MAX_SHRINK):
            raise RuntimeError(f"{code}: 카탈로그 행 수가 너무 줄었다({old} → {rows})")


def _prune_versions(code):
    """current와 최근 KEEP_VERSIONS개 판만 남긴다. 만들고 있는 .work 폴더는 건드리지 않는다."""
    root = os.path.join(ROOT, code)
    keep = {os.path.basename(current(code) or "")}
    done = [d for d in os.listdir(root) if os.path.exists(os.path.join(root, d, "manifest.json")) and d not in keep
            and not os.path.islink(os.path.join(root, d))]
    done.sort(key=lambda d: os.path.getmtime(os.path.join(root, d, "manifest.json")), reverse=True)
    for old in done[KEEP_VERSIONS:]:
        shutil.rmtree(os.path.join(root, old))


def _point_current(code, version):
    _swap_link(os.path.join(ROOT, code, "current"), version)
    serving = os.path.join(ROOT, "serving")
    os.makedirs(serving, exist_ok=True)
    _swap_link(os.path.join(serving, f"{code.lower()}.parquet"), os.path.join("..", code, "current", "catalog",
                                                                         f"{code.lower()}.parquet"))


def _swap_link(link, target):
    tmp = link + ".tmp"
    if os.path.lexists(tmp):
        os.remove(tmp)
    os.symlink(target, tmp)
    os.replace(tmp, link)


def _count(con, table):
    return con.execute(f"SELECT count(*) FROM {table}").fetchone()[0]


def main():
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("--country", required=True)
    args = parser.parse_args()
    config = countries.load(args.country)
    from .cycle import _file_lock
    lock = _file_lock(config.code)
    if lock is None:
        raise SystemExit(f"{config.code} 주기가 돌고 있다. 끝난 뒤 다시 실행한다")
    try:
        print(json.dumps(build(config, version(config)), ensure_ascii=False, indent=1, default=str))
    finally:
        lock.close()


if __name__ == "__main__":
    main()
