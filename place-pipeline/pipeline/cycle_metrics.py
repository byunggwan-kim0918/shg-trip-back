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
    if "delta" not in summary:
        return summary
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
    args = parser.parse_args()
    config = countries.load(args.country)
    with psycopg.connect(os.environ[config.database["dsn_env"]]) as conn:
        print(json.dumps(snapshot(conn, config), ensure_ascii=False, indent=1, default=str))


if __name__ == "__main__":
    main()
