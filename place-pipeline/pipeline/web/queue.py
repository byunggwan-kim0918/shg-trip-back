"""
증분 수집 대기열. 장소마다 상태(place_web_status.state)·빠진 사실·다음 시각을 두고, 실행마다 다음 시각이 지난 장소를 우선순위와
기다린 시간 순으로 맡는다. 장소 처리를 마친 뒤에만 다음 시각을 미뤄, 도중에 멈추거나 검색 한도로 못 한 장소가 다음 실행에서
다시 앞에 온다. 같은 실행을 두 번 돌려도 이미 끝난 장소(다음 시각이 미래)는 다시 맡지 않는다.
"""
from __future__ import annotations

from dataclasses import dataclass
from datetime import timedelta

# 우선순위 가중치. 일정이 쓴 장소 → 원천이 바뀐 장소 → 검색 한도로 미룬 장소 → 처음 보는 장소 → 일시 실패 → 빠진 사실이 남은 장소 →
# 갱신 주기가 된 장소 순이고, 기다린 날짜만큼 더해 오래 밀린 장소도 결국 앞에 온다.
WEIGHTS = {"itinerary": 100, "CHANGED": 70, "QUOTA_WAIT": 65, "PENDING": 60, "TEMP_FAILED": 45, "URL_FOUND": 45,
           "NEEDS_MORE": 30, "COMPLETE": 10}
AGING_PER_DAY = 2
MAX_AGING = 60
URL_FOUND_RETRY = timedelta(hours=1)


@dataclass(frozen=True)
class Outcome:
    place_id: int
    state: str
    missing: tuple
    delay: timedelta
    reason: str


def select_due(conn, country, roles, limit):
    """다음 시각이 지난 장소 id를 우선순위 순으로. 상태 행이 없는 장소는 PENDING이다."""
    weights = " ".join(f"WHEN '{state}' THEN {w}" for state, w in WEIGHTS.items() if state != "itinerary")
    rows = conn.execute(f"""
        SELECT p.id FROM places p LEFT JOIN place_web_status w ON w.place_id = p.id
        WHERE p.active AND p.merged_into_id IS NULL AND p.country = %(country)s
          AND coalesce(p.place_role, '') = ANY(%(roles)s) AND (w.place_id IS NULL OR w.next_attempt_at <= now())
        ORDER BY (CASE WHEN EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id) THEN {WEIGHTS['itinerary']} ELSE 0 END
                  + CASE coalesce(w.state, 'PENDING') {weights} ELSE 0 END
                  + LEAST({MAX_AGING}, {AGING_PER_DAY} * extract(epoch FROM now() - coalesce(w.next_attempt_at, p.created_at)) / 86400)
                 ) DESC, coalesce(p.wikidata_sitelinks, 0) DESC, p.id
        LIMIT %(limit)s""", {"country": country, "roles": list(roles), "limit": limit}).fetchall()
    return [r[0] for r in rows]


def mark_url_found(conn, place_ids):
    """새 페이지 주소가 생긴 장소를 지금 받을 차례로 둔다. 상태 행이 없는 장소는 이미 PENDING이라 그대로 둔다.
    검색 한도·일시 실패로 미룬 장소는 그 대기를 지킨다."""
    if not place_ids:
        return 0
    return conn.execute("""
        UPDATE place_web_status SET state = 'URL_FOUND', next_attempt_at = now()
        WHERE place_id = ANY(%s) AND next_attempt_at > now() AND state IN ('NEEDS_MORE', 'COMPLETE')""",
                        (list(place_ids),)).rowcount


def pending_count(conn, country, roles):
    """지금 맡을 수 있는 장소 수(다음 실행 대상)와 미뤄 둔 장소 수."""
    return conn.execute("""
        SELECT count(*) FILTER (WHERE w.place_id IS NULL OR w.next_attempt_at <= now()),
               count(*) FILTER (WHERE w.next_attempt_at > now() AND w.state IN ('QUOTA_WAIT', 'TEMP_FAILED')),
               count(*) FILTER (WHERE w.next_attempt_at > now() AND w.state = 'NEEDS_MORE')
        FROM places p LEFT JOIN place_web_status w ON w.place_id = p.id
        WHERE p.active AND p.merged_into_id IS NULL AND p.country = %s AND coalesce(p.place_role, '') = ANY(%s)""",
                        (country, list(roles))).fetchone()


def decide(place_id, missing, attempts, refresh, quota_skipped=False, pages_left=False, temp_failed=False):
    """장소 하나의 다음 상태. refresh는 나라 설정의 refresh 구역(기간은 timedelta로 바꾼 것)."""
    missing = tuple(sorted(missing))
    if quota_skipped:
        return Outcome(place_id, "QUOTA_WAIT", missing, refresh["quota_wait"], "search_quota")
    if pages_left:
        return Outcome(place_id, "URL_FOUND", missing, URL_FOUND_RETRY, "pages_left")
    if not missing:
        return Outcome(place_id, "COMPLETE", missing, refresh["complete"], "complete")
    if temp_failed:
        return Outcome(place_id, "TEMP_FAILED", missing, refresh["temp_failed"], "fetch_failed")
    steps = refresh["needs_more"]
    return Outcome(place_id, "NEEDS_MORE", missing, steps[min(attempts, len(steps) - 1)], "missing_" + "_".join(missing)[:30])


def finish(conn, outcomes):
    """처리를 마친 장소의 상태·다음 시각. 빠진 사실이 그대로인 채 다시 실패하면 시도 수를 올려 간격을 늘린다."""
    for o in outcomes:
        conn.execute("""
            INSERT INTO place_web_status (place_id, state, missing, attempts, next_attempt_at, last_reason, discovered_at,
                                          extracted_at, updated_at)
            VALUES (%s, %s, %s, CASE WHEN %s IN ('NEEDS_MORE', 'TEMP_FAILED') THEN 1 ELSE 0 END, now() + %s, %s, now(), now(), now())
            ON CONFLICT (place_id) DO UPDATE SET state = EXCLUDED.state, missing = EXCLUDED.missing,
                attempts = CASE WHEN EXCLUDED.state IN ('NEEDS_MORE', 'TEMP_FAILED') THEN place_web_status.attempts + 1 ELSE 0 END,
                next_attempt_at = EXCLUDED.next_attempt_at, last_reason = EXCLUDED.last_reason,
                discovered_at = coalesce(place_web_status.discovered_at, EXCLUDED.discovered_at),
                extracted_at = now(), updated_at = now()""",
                     (o.place_id, o.state, list(o.missing), o.state, o.delay, o.reason))


def attempts_of(conn, place_ids):
    return dict(conn.execute("SELECT place_id, attempts FROM place_web_status WHERE place_id = ANY(%s)",
                             (list(place_ids),)).fetchall())


def refresh_of(config):
    from ..countries import duration
    r = config.refresh if config else {}
    return {"complete": duration(r.get("complete", "30d")), "temp_failed": duration(r.get("temp_failed", "1d")),
            "quota_wait": duration(r.get("quota_wait", "12h")),
            "needs_more": [duration(x) for x in r.get("needs_more", ["7d", "30d", "90d"])]}
