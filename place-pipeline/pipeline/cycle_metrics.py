"""
수집 주기 전후에 같은 SQL로 재는 확보율. 전체 카탈로그(Parquet)·DB 장소·실제 일정이 쓴 장소를 따로 센다.
"""
from __future__ import annotations

import os

_COVERAGE = """
    SELECT count(*) AS places,
      count(*) FILTER (WHERE coalesce(place_role, '') = ANY(%(roles)s)) AS searchable,
      count(*) FILTER (WHERE EXISTS (SELECT 1 FROM place_web_sources s WHERE s.place_id = p.id AND s.status <> 'REJECTED')) AS with_url,
      count(*) FILTER (WHERE EXISTS (SELECT 1 FROM place_web_sources s WHERE s.place_id = p.id AND s.status = 'CONFIRMED')) AS confirmed_page,
      count(*) FILTER (WHERE opening_hours IS NOT NULL AND opening_hours <> '') AS hours,
      count(*) FILTER (WHERE image_url IS NOT NULL) AS image,
      count(*) FILTER (WHERE admission_fee_source IS NOT NULL OR EXISTS (SELECT 1 FROM place_fact_claims c
                       WHERE c.place_id = p.id AND c.field = 'admission_fee' AND c.superseded_at IS NULL)) AS fee,
      count(*) FILTER (WHERE EXISTS (SELECT 1 FROM place_fact_claims c
                       WHERE c.place_id = p.id AND c.field = 'menu' AND c.superseded_at IS NULL)) AS menu,
      count(*) FILTER (WHERE website_url IS NOT NULL) AS website,
      count(*) FILTER (WHERE phone IS NOT NULL) AS phone,
      count(*) FILTER (WHERE embedding IS NULL) AS no_embedding
    FROM places p WHERE p.active AND p.merged_into_id IS NULL AND p.country = %(country)s {scope}"""
# 필드마다 추출(출처 수준별)·쓸 수 있는 값(공식·관광기관·최신 참고)·places 반영. 메뉴·가격대·주차는 아직 places에 반영하지 않는다.
_FACTS = """
    WITH c AS (
        SELECT c.place_id, c.field, c.source_kind,
               coalesce((c.value ->> 'stale')::boolean, false) OR coalesce((c.value ->> 'partial')::boolean, false) AS weak
        FROM place_fact_claims c JOIN places p ON p.id = c.place_id
        WHERE c.superseded_at IS NULL AND p.active AND p.merged_into_id IS NULL AND p.country = %(country)s)
    SELECT field, count(DISTINCT place_id) AS extracted,
           count(DISTINCT place_id) FILTER (WHERE source_kind IN ('OFFICIAL', 'TOURISM', 'OPEN_DATA')) AS official,
           count(DISTINCT place_id) FILTER (WHERE source_kind = 'REFERENCE') AS reference,
           count(DISTINCT place_id) FILTER (WHERE source_kind = 'LISTING') AS listing,
           count(DISTINCT place_id) FILTER (WHERE source_kind IN ('OFFICIAL', 'TOURISM', 'OPEN_DATA', 'REFERENCE') AND NOT weak) AS usable
    FROM c GROUP BY field"""
_APPLIED = """
    SELECT count(*) FILTER (WHERE opening_hours_source IN ('site', 'tourism', 'reference', 'listing')) AS opening_hours,
           count(*) FILTER (WHERE admission_fee_source IS NOT NULL) AS admission_fee,
           count(*) FILTER (WHERE website_url IS NOT NULL) AS website,
           count(*) FILTER (WHERE phone IS NOT NULL) AS phone,
           count(*) FILTER (WHERE image_url IN (SELECT url FROM place_images i WHERE i.place_id = p.id)) AS web_image,
           count(*) FILTER (WHERE image_url IS NOT NULL) AS image
    FROM places p WHERE p.active AND p.merged_into_id IS NULL AND p.country = %(country)s"""
# 입장료는 출처 있는 무료·유료와 미확인을 가른다. 출처 없는 0은 보강 추정값이라 미확인이다.
# 사진은 주소가 있는 것과 표시할 수 있는 것(라이선스·공공 원천이 있고 확인에서 깨지지 않은 것)을 가른다.
USABLE_GROUPS = {"food": ("MEAL", "CAFE", "BAR"), "sight": ("SIGHT", "ACTIVITY", "MARKET"), "lodging": ("LODGING",),
                 "shopping": ("SHOPPING",)}
_USABLE = """
    WITH p AS (
        SELECT p.*, CASE {groups} ELSE 'other' END AS grp,
               coalesce(p.place_role, '') = ANY(%(roles)s) AS searchable,
               CASE WHEN cardinality(%(itinerary)s::bigint[]) > 0 THEN p.id = ANY(%(itinerary)s::bigint[])
                    ELSE EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id) END AS itinerary
        FROM places p WHERE p.active AND p.merged_into_id IS NULL AND p.country = %(country)s),
    f AS (
        SELECT p.id, p.grp, p.searchable, p.itinerary,
          (p.opening_hours IS NOT NULL AND p.opening_hours <> '') AS hours,
          EXISTS (SELECT 1 FROM place_fact_claims c WHERE c.place_id = p.id AND c.field = 'closed_days' AND c.superseded_at IS NULL
                  AND c.source_kind <> 'LISTING') AS closed_days,
          p.website_url IS NOT NULL AS website,
          p.image_url IS NOT NULL AS image_url,
          p.image_url IS NOT NULL AND (p.image_license IS NOT NULL OR p.image_url LIKE '%%visitkorea.or.kr/%%')
            AND NOT EXISTS (SELECT 1 FROM place_images i WHERE i.place_id = p.id AND i.url = p.image_url AND i.status <> 'OK')
            AS image_shown,
          EXISTS (SELECT 1 FROM place_fact_claims c WHERE c.place_id = p.id AND c.field = 'menu' AND c.superseded_at IS NULL
                  AND c.source_kind IN ('OFFICIAL', 'TOURISM', 'OPEN_DATA', 'REFERENCE')) AS menu,
          EXISTS (SELECT 1 FROM place_fact_claims c WHERE c.place_id = p.id AND c.field = 'price_range' AND c.superseded_at IS NULL)
            AS price,
          (p.admission_fee_source IS NOT NULL AND coalesce(p.admission_fee, p.admission_fee_local) = 0)
            OR EXISTS (SELECT 1 FROM place_fact_claims c WHERE c.place_id = p.id AND c.field = 'admission_fee'
                       AND c.superseded_at IS NULL AND (c.value ->> 'free')::boolean
                       AND NOT coalesce((c.value ->> 'stale')::boolean, false)) AS fee_free,
          (p.admission_fee_source IS NOT NULL AND coalesce(p.admission_fee, p.admission_fee_local) > 0)
            OR EXISTS (SELECT 1 FROM place_fact_claims c WHERE c.place_id = p.id AND c.field = 'admission_fee'
                       AND c.superseded_at IS NULL AND (c.value ->> 'amount')::numeric > 0) AS fee_paid,
          p.phone IS NOT NULL AS phone
        FROM p)
    SELECT scope, count(*) AS places, count(*) FILTER (WHERE hours) AS hours, count(*) FILTER (WHERE closed_days) AS closed_days,
           count(*) FILTER (WHERE website) AS website, count(*) FILTER (WHERE image_url) AS image_url,
           count(*) FILTER (WHERE image_shown) AS image_shown, count(*) FILTER (WHERE menu) AS menu,
           count(*) FILTER (WHERE price) AS price_range, count(*) FILTER (WHERE fee_free AND NOT fee_paid) AS fee_confirmed_free,
           count(*) FILTER (WHERE fee_paid) AS fee_paid, count(*) FILTER (WHERE NOT fee_free AND NOT fee_paid) AS fee_unknown,
           count(*) FILTER (WHERE phone) AS phone
    FROM f, LATERAL (VALUES ('catalog'), (CASE WHEN searchable THEN 'searchable' END), (CASE WHEN itinerary THEN 'itinerary' END),
                            (CASE WHEN grp <> 'other' THEN grp END),
                            (CASE WHEN grp = 'sight' AND fee_paid THEN 'paid_sight' END)) v(scope)
    WHERE scope IS NOT NULL GROUP BY scope ORDER BY 2 DESC"""


# 웹 사실의 원천은 그 페이지를 이은 경로(discovered_by)이고, 하위 페이지는 페이지 행이 따로 없어 subpage로 센다.
# 중복률은 같은 장소·필드를 다른 원천도 준 비율이다. 검색 공급자는 실제 호출 수(api_call_usage) 1,000건당 장소·필드 수를 더한다.
_SOURCES = """
    WITH c AS (
        SELECT c.place_id, c.field, c.source_ref FROM place_fact_claims c JOIN places p ON p.id = c.place_id
        WHERE c.superseded_at IS NULL AND p.country = %(country)s AND p.active
          AND c.field IN ('opening_hours', 'closed_days', 'admission_fee', 'menu', 'price_range', 'phone', 'website')),
    origin AS (
        SELECT DISTINCT c.place_id, c.field,
               coalesce(CASE WHEN s.discovered_by LIKE 'search:%%' THEN s.discovered_by ELSE split_part(s.discovered_by, ':', 1) END,
                        CASE WHEN c.source_ref LIKE 'http%%' THEN 'subpage' ELSE split_part(c.source_ref, ':', 1) END) AS src
        FROM c LEFT JOIN web_pages w ON w.url = c.source_ref
        LEFT JOIN place_web_sources s ON s.page_id = w.id AND s.place_id = c.place_id),
    per AS (SELECT o.*, count(*) OVER (PARTITION BY place_id, field) AS sources FROM origin o),
    links AS (
        SELECT CASE WHEN s.discovered_by LIKE 'search:%%' THEN s.discovered_by ELSE split_part(s.discovered_by, ':', 1) END AS src,
               count(DISTINCT s.place_id) AS linked, count(DISTINCT s.place_id) FILTER (WHERE s.status = 'CONFIRMED') AS confirmed,
               count(*) FILTER (WHERE s.status = 'REJECTED') AS rejected_links, count(*) AS links
        FROM place_web_sources s JOIN places p ON p.id = s.place_id AND p.country = %(country)s GROUP BY 1),
    queries AS (
        SELECT regexp_replace(provider, '^search:' || %(country)s || ':', 'search:') AS src, sum(calls) AS queries
        FROM api_call_usage WHERE provider LIKE 'search:' || %(country)s || ':%%' OR provider !~ '^search:[A-Z]{2}:' GROUP BY 1)
    SELECT coalesce(f.src, l.src) AS src, l.linked, l.confirmed, l.rejected_links, l.links, f.places, f.place_fields,
           f.only_here, round(1 - f.only_here::numeric / nullif(f.place_fields, 0), 3) AS duplicate_rate, q.queries,
           round(f.place_fields * 1000.0 / nullif(q.queries, 0), 1) AS fields_per_1000_queries
    FROM (SELECT src, count(DISTINCT place_id) AS places, count(*) AS place_fields, count(*) FILTER (WHERE sources = 1) AS only_here
          FROM per GROUP BY 1) f
    FULL JOIN links l ON l.src = f.src LEFT JOIN queries q ON q.src = coalesce(f.src, l.src)
    ORDER BY f.place_fields DESC NULLS LAST"""


def sources(conn, config):
    """원천마다 이은 장소·확인 장소·사실이 생긴 장소와 장소·필드 수·다른 원천과의 중복률·질의 1,000건당 장소·필드."""
    cur = conn.execute(_SOURCES, {"country": config.code})
    names = [d.name for d in cur.description]
    return {row[0]: {k: (float(v) if hasattr(v, "is_finite") else v) for k, v in zip(names[1:], row[1:])} for row in cur.fetchall()}


def usable(conn, config, itinerary_ids=()):
    """범위(전체·검색 가능·일정·유형별·유료 관광시설)마다 서비스에서 쓸 수 있는 필드별 장소 수. itinerary_ids를 주면
    itinerary_steps 대신 그 장소들을 일정 장소로 센다."""
    from .web.run import SEARCHABLE_ROLES
    groups = " ".join(f"WHEN p.place_role IN ({', '.join(repr(r) for r in roles)}) THEN '{name}'"
                      for name, roles in USABLE_GROUPS.items())
    cur = conn.execute(_USABLE.format(groups=groups), {"country": config.code, "roles": list(SEARCHABLE_ROLES),
                                                        "itinerary": list(itinerary_ids)})
    names = [d.name for d in cur.description]
    return {row[0]: dict(zip(names[1:], row[1:])) for row in cur.fetchall()}


_IMAGES = """
    SELECT i.usage, count(DISTINCT i.place_id) FILTER (WHERE i.status = 'OK') AS ok_places,
           count(*) FILTER (WHERE i.status <> 'OK') AS broken_or_small
    FROM place_images i JOIN places p ON p.id = i.place_id AND p.country = %(country)s GROUP BY 1"""
_QUEUE = """
    SELECT coalesce(w.state, 'PENDING') AS state, count(*) FILTER (WHERE w.place_id IS NULL OR w.next_attempt_at <= now()) AS due,
           count(*) FILTER (WHERE w.next_attempt_at > now()) AS waiting
    FROM places p LEFT JOIN place_web_status w ON w.place_id = p.id
    WHERE p.active AND p.merged_into_id IS NULL AND p.country = %(country)s AND coalesce(p.place_role, '') = ANY(%(roles)s)
    GROUP BY 1"""
_PROVIDERS = """
    SELECT provider, calls, ok_calls, failed_calls, exhausted_at IS NOT NULL FROM api_call_usage WHERE day = current_date
    ORDER BY provider"""


def snapshot(conn, config):
    from .web.run import SEARCHABLE_ROLES
    params = {"country": config.code, "roles": list(SEARCHABLE_ROLES)}
    out = {"db": _row(conn, _COVERAGE.format(scope=""), params),
           "itinerary": _row(conn, _COVERAGE.format(scope="AND EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id)"),
                             params),
           "queue": {r[0]: {"due": r[1], "waiting": r[2]} for r in conn.execute(_QUEUE, params).fetchall()},
           "facts": facts(conn, params),
           "usable": usable(conn, config),
           "images": {r[0]: {"ok_places": r[1], "broken_or_small": r[2]} for r in conn.execute(_IMAGES, params).fetchall()},
           "providers_today": {r[0]: {"calls": r[1], "ok": r[2], "failed": r[3], "exhausted": r[4]}
                               for r in conn.execute(_PROVIDERS).fetchall()},
           "unapplied": conn.execute("""
               SELECT count(*) FROM place_web_status w JOIN places p ON p.id = w.place_id AND p.country = %s
               WHERE w.extracted_at IS NOT NULL AND (w.applied_at IS NULL OR w.applied_at < w.extracted_at)""",
                                     (config.code,)).fetchone()[0],
           "render_pending": conn.execute("""
               SELECT count(DISTINCT w.id) FROM web_pages w JOIN place_web_sources s ON s.page_id = w.id
               JOIN places p ON p.id = s.place_id AND p.country = %s
               WHERE w.structured ->> 'render_pending' = 'true'""", (config.code,)).fetchone()[0]}
    catalog = config.path(config.catalog)
    if catalog and os.path.exists(catalog):
        import duckdb
        out["catalog"] = {"rows": duckdb.connect().execute(f"SELECT count(*) FROM read_parquet('{catalog}')").fetchone()[0]}
    return out


def facts(conn, params):
    """필드별 추출·쓸 수 있는 값·반영 장소 수와 반영률(반영 ÷ 쓸 수 있는 값)."""
    applied = _row(conn, _APPLIED, params)
    out = {}
    for field, extracted, official, reference, listing, usable in conn.execute(_FACTS, params).fetchall():
        row = {"extracted": extracted, "official": official, "reference": reference, "listing": listing, "usable": usable}
        if field in applied:
            row["applied"] = applied[field]
            row["apply_rate"] = round(applied[field] / usable, 3) if usable else None
        out[field] = row
    out["image"] = {"applied": applied["image"], "from_web_or_wiki": applied["web_image"]}
    return out


def _row(conn, sql, params):
    cur = conn.execute(sql, params)
    return dict(zip([d.name for d in cur.description], cur.fetchone()))


def delta(before, after):
    """확보율 블록(db·itinerary)의 수치 차이."""
    return {scope: {k: after[scope][k] - before[scope].get(k, 0) for k in after[scope]}
            for scope in ("db", "itinerary") if scope in before and scope in after}


def brief(summary):
    if "delta" not in summary or "error" in summary.get("after", {}):
        return {k: v for k, v in summary.items() if k not in ("before", "after")}
    return {"seconds": summary["seconds"], "delta": summary["delta"],
            "tasks": {t: (v if isinstance(v, str) else {k: v[k] for k in list(v)[:6]}) for t, v in summary["tasks"].items()},
            "due_next": sum(v["due"] for v in summary["after"]["queue"].values()), "llm": summary["llm"]}


def main():
    import argparse
    import json
    import psycopg
    from . import countries
    parser = argparse.ArgumentParser()
    parser.add_argument("--country", required=True)
    parser.add_argument("--itinerary-ids", help="일정 장소 id 파일(평가 DB처럼 itinerary_steps가 비어 있을 때)")
    parser.add_argument("--sources", action="store_true", help="원천별 기여만")
    parser.add_argument("--quality", action="store_true", help="여행 영향이 있는 사실 누락·오연결을 읽기 전용으로 보고")
    parser.add_argument("--replay", action="append", default=[], help="보관된 재생 결과 JSONL에서 장소 ID를 수집")
    parser.add_argument("--quality-limit", type=int, default=200)
    parser.add_argument("--reviewed-evidence", help="원천 ID가 확인된 추가 검토 사실 JSON")
    parser.add_argument("--island-region", action="append", default=[], help="지리 근거로 확인된 섬 권역 키")
    args = parser.parse_args()
    if (args.replay or args.reviewed_evidence or args.island_region) and not args.quality:
        parser.error("quality review options require --quality")
    if args.quality and args.sources:
        parser.error("--quality and --sources are mutually exclusive")
    config = countries.load(args.country)
    with psycopg.connect(os.environ[config.database["dsn_env"]]) as conn:
        if args.quality:
            from pathlib import Path
            from . import quality
            conn.read_only = True
            ids = quality.replay_ids(args.replay)
            if args.itinerary_ids:
                ids += [int(x) for x in Path(args.itinerary_ids).read_text(encoding="utf-8").split() if x.isdigit()]
            if not ids and (args.itinerary_ids or args.replay):
                parser.error("explicit files contain no valid place IDs")
            evidence = json.loads(Path(args.reviewed_evidence).read_text(encoding="utf-8")) if args.reviewed_evidence else ()
            print(json.dumps(quality.report(conn, config.code, ids, args.quality_limit, evidence, args.island_region),
                             ensure_ascii=False, indent=1))
            return
        if args.sources:
            print(json.dumps(sources(conn, config), ensure_ascii=False, indent=1))
            return
        if args.itinerary_ids:
            ids = [int(x) for x in open(args.itinerary_ids, encoding="utf-8").read().split() if x.strip().isdigit()]
            print(json.dumps(usable(conn, config, ids), ensure_ascii=False, indent=1))
            return
        print(json.dumps(snapshot(conn, config), ensure_ascii=False, indent=1, default=str))


if __name__ == "__main__":
    main()
