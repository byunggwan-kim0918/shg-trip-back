"""웹 수집 결과를 장소 DB(V74 표)에 쓴다. 실패로 이전 내용·추출 결과를 지우지 않는다."""
from __future__ import annotations

import json
from datetime import timedelta

from .hosts import NO_FETCH_KINDS, NO_FETCH_SQL

# 이보다 짧은 제목+발췌의 판정은 스크립트 페이지라 읽을 글이 없던 것이다.
JUNK_MIN_TEXT = 200
# 영업시간·휴무가 있는 페이지는 자주, 그 밖은 드물게 다시 본다. 실패는 점점 늦춘다.
REFETCH_FACT_PAGE = timedelta(days=30)
REFETCH_OTHER_PAGE = timedelta(days=90)
RETRY_AFTER_FAILURE = (timedelta(days=1), timedelta(days=7), timedelta(days=30))
# 그리지 못한 페이지는 받은 글로 사실을 남기고, 그리기만 이 간격으로 다시 시도한다(브라우저 장애가 풀리면 다음 날 바로 다시 그린다).
RETRY_RENDER = (timedelta(days=1), timedelta(days=3), timedelta(days=7), timedelta(days=30))
SEARCH_AGAIN_AFTER = timedelta(days=180)
DISCOVER_AGAIN_AFTER = timedelta(days=90)


def jsonb(value, sort_keys=False):
    """jsonb 매개변수 글. PostgreSQL은 NUL(\\u0000)이 든 jsonb·text를 받지 않아, JSON-LD 이스케이프로 들어온 NUL 하나가 페이지 저장 전체를 막는다."""
    return json.dumps(without_nul(value), ensure_ascii=False, sort_keys=sort_keys, default=str)


def _int4(value):
    """INTEGER 열 값. 깨진 사진 머리·2GB 넘는 Content-Length가 범위를 넘으면 행 저장 전체가 실패해 값을 버린다."""
    return value if isinstance(value, int) and 0 < value < 2**31 else None


def without_nul(value):
    if isinstance(value, str):
        return value.replace("\x00", "")
    if isinstance(value, dict):
        return {without_nul(k): without_nul(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [without_nul(v) for v in value]
    return value


class Store:
    def __init__(self, conn):
        self.conn = conn

    @classmethod
    def connect(cls, dsn):
        import psycopg
        return cls(psycopg.connect(dsn, autocommit=True))

    def page_id(self, url, host):
        row = self.conn.execute(
            "INSERT INTO web_pages (url, host) VALUES (%s, %s) ON CONFLICT (url) DO UPDATE SET url = EXCLUDED.url "
            "RETURNING id", (url, host)).fetchone()
        return row[0]

    def link(self, place_id, page_id, kind, discovered_by, score=None, status="CANDIDATE"):
        """새로 이은 연결이면 True. 검색으로 먼저 찾은 주소를 원천(db·overture·osm 등)도 주면 원천이 찾은 것으로 올린다
        (원천이 준 장소 자체 주소는 페이지 주체 판정을 받지 않는다)."""
        return self.conn.execute("""
            INSERT INTO place_web_sources (place_id, page_id, kind, discovered_by, match_score, status)
            VALUES (%s, %s, %s, %s, %s, %s)
            ON CONFLICT (place_id, page_id) DO UPDATE SET last_seen_at = now(),
                kind = EXCLUDED.kind,
                discovered_by = CASE WHEN (place_web_sources.discovered_by LIKE 'search:%%'
                                           OR place_web_sources.discovered_by LIKE 'site:%%')
                                      AND EXCLUDED.discovered_by NOT LIKE 'search:%%' AND EXCLUDED.discovered_by NOT LIKE 'site:%%'
                                      AND EXCLUDED.discovered_by <> 'link'
                                     THEN EXCLUDED.discovered_by ELSE place_web_sources.discovered_by END,
                match_score = coalesce(EXCLUDED.match_score, place_web_sources.match_score),
                status = CASE WHEN EXCLUDED.status = 'CANDIDATE' THEN place_web_sources.status ELSE EXCLUDED.status END
            RETURNING xmax = 0""", (place_id, page_id, kind, discovered_by, score, status)).fetchone()[0]

    def demote_shared_search_hosts(self, min_places):
        """검색으로 찾은 공식 후보 호스트가 서로 다른 장소 min_places곳 이상에 나오면 가게마다 페이지를 둔 안내 사이트다."""
        # 연결 종류와 그 사실의 출처 수준을 함께 바꾼다. 도중에 멈추면 LISTING 연결의 사실이 OFFICIAL로 남는다.
        with self.conn.transaction():
            rows = self.conn.execute("""
                WITH shared AS (
                    SELECT w.host FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
                    WHERE s.discovered_by LIKE 'search:%%' AND s.kind = 'OFFICIAL'
                    GROUP BY 1 HAVING count(DISTINCT s.place_id) >= %s)
                UPDATE place_web_sources s SET kind = 'LISTING'
                FROM web_pages w WHERE w.id = s.page_id AND s.kind = 'OFFICIAL' AND s.discovered_by LIKE 'search:%%'
                  AND w.host IN (SELECT host FROM shared)
                RETURNING s.place_id, s.page_id""", (min_places,)).fetchall()
            for place_id, page_id in rows:
                self._retag_claims(place_id, page_id, "LISTING")
            return len(rows)

    def reclassify(self, host_kinds, place_ids):
        """호스트 표가 바뀌면 이번에 맡은 장소의 연결 종류도 지금 표로 맞춘다(나머지 장소는 맡는 실행이 맞춘다)."""
        rows = self.conn.execute("SELECT s.place_id, s.page_id, s.kind, w.url FROM place_web_sources s "
                                 "JOIN web_pages w ON w.id = s.page_id WHERE s.place_id = ANY(%s)", (list(place_ids),)).fetchall()
        changed = 0
        for place_id, page_id, kind, url in rows:
            new = host_kinds.kind(url)
            if new and new != kind and not (new == "OFFICIAL" and kind == "LISTING"):
                with self.conn.transaction():
                    self.conn.execute("UPDATE place_web_sources SET kind = %s WHERE place_id = %s AND page_id = %s",
                                      (new, place_id, page_id))
                    self._retag_claims(place_id, page_id, new)
                changed += 1
        return changed

    def _retag_claims(self, place_id, page_id, kind):
        """연결 종류가 바뀐 페이지의 사실도 그 출처 수준으로 바꾼다. 다시 받지 않는 종류면 거둔다."""
        refs = "(SELECT unnest(ARRAY[url, final_url]) FROM web_pages WHERE id = %s)"
        if kind in NO_FETCH_KINDS:
            self.conn.execute(f"UPDATE place_fact_claims SET superseded_at = now() WHERE place_id = %s "
                              f"AND superseded_at IS NULL AND method <> 'reviewed' AND source_ref IN {refs}", (place_id, page_id))
        else:
            self.conn.execute(f"UPDATE place_fact_claims SET source_kind = %s WHERE place_id = %s "
                              f"AND method <> 'reviewed' AND source_ref IN {refs}", (kind, place_id, page_id))

    def due_pages(self, place_ids, extractor_version):
        """받을 때가 됐거나, 지금 추출 규칙으로 읽지 않았거나, 아직 판정하지 않은 연결(무효화·새 연결)이 있는 페이지.
        다시 읽거나 다시 그릴 페이지는 조건부 요청 없이 본문을 받는다. 304면 판정·추출·그리기를 다시 못 한다."""
        return self.conn.execute(f"""
            WITH due AS (
                SELECT w.id, w.url, w.etag, w.last_modified, w.fail_count,
                       bool_or(w.structured ->> 'extractor' IS DISTINCT FROM %s OR s.match_score IS NULL
                               OR w.structured ->> 'render_pending' = 'true') AS reread
                FROM web_pages w JOIN place_web_sources s ON s.page_id = w.id
                WHERE s.place_id = ANY(%s) AND s.status <> 'REJECTED' AND s.kind NOT IN ({NO_FETCH_SQL})
                GROUP BY w.id
                HAVING bool_or(w.next_fetch_at <= now()) OR bool_or(w.status = 'OK'
                       AND w.structured ->> 'render_pending' IS DISTINCT FROM 'true'
                       AND (w.structured ->> 'extractor' IS DISTINCT FROM %s OR s.match_score IS NULL)))
            SELECT id, url, CASE WHEN reread THEN NULL ELSE etag END, CASE WHEN reread THEN NULL ELSE last_modified END,
                   fail_count
            FROM due ORDER BY id""", (extractor_version, list(place_ids), extractor_version)).fetchall()

    def junk_hosts(self, country, min_judged, low_yield_judged, low_yield_rate):
        """검색으로 찾은 안내·공식 후보 연결을 min_judged개 넘게 판정했는데 한 번도 확인되지 않았거나, low_yield_judged개 넘게 판정해
        확인 비율이 low_yield_rate보다 낮은 호스트(검색에 걸리는 모음·스팸 사이트). 다음 받기에서 뺀다. 나라마다 따로 센다(한 나라의
        글 모음 블로그가 다른 나라에서는 장소 글을 싣는다). 관광기관·참고 사이트와 원천이 준 주소는 렌더링·규칙이 나아지면 다시 읽어야
        해 세지 않고, 본문이 짧은 판정(스크립트로 그리는 페이지·받기 실패)은 이름을 볼 글이 없어 판정 수에 넣지 않는다."""
        return {r[0] for r in self.conn.execute("""
            WITH h AS (
                SELECT w.host,
                       count(*) FILTER (WHERE s.match_score IS NOT NULL
                                        AND length(coalesce(w.title, '') || coalesce(w.text_excerpt, '')) >= %(text)s) AS judged,
                       count(*) FILTER (WHERE s.status = 'CONFIRMED') AS confirmed
                FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id JOIN places p ON p.id = s.place_id
                WHERE s.discovered_by LIKE 'search:%%' AND s.kind IN ('LISTING', 'OFFICIAL') AND p.country = %(country)s
                GROUP BY w.host)
            SELECT host FROM h
            WHERE (judged >= %(min_judged)s AND confirmed = 0)
               OR (judged >= %(low_judged)s AND confirmed < judged * %(rate)s)""",
            {"text": JUNK_MIN_TEXT, "country": country, "min_judged": min_judged, "low_judged": low_yield_judged,
             "rate": low_yield_rate}).fetchall()}

    def reject_pages(self, page_ids):
        """받지 않기로 한 페이지(모음·스팸 호스트)의 판정 전 연결을 거둔다."""
        if page_ids:
            self.conn.execute("UPDATE place_web_sources SET status = 'REJECTED', match_score = 0, last_seen_at = now() "
                              "WHERE page_id = ANY(%s) AND status = 'CANDIDATE'", (list(page_ids),))

    def places_of_pages(self, page_ids):
        """{페이지 id: [(장소 id, 종류, 찾은 경로)]}. 받을 페이지 전체를 한 번에 읽는다."""
        out = {}
        for page_id, place_id, kind, by in self.conn.execute("""
                SELECT s.page_id, s.place_id, s.kind, s.discovered_by FROM place_web_sources s
                WHERE s.page_id = ANY(%s) AND s.status <> 'REJECTED'""", (list(page_ids),)).fetchall():
            out.setdefault(page_id, []).append((place_id, kind, by))
        return out

    def recent_images(self, place_ids, within):
        """within 안에 받아 본 사진 {(장소 id, 주소)}. 다시 받아도 결과가 같은 상태만 담는다(일시 오류 BROKEN은 다시 받는다)."""
        return set(self.conn.execute("""
            SELECT place_id, url FROM place_images WHERE place_id = ANY(%s) AND checked_at > now() - %s
              AND status IN ('OK', 'TOO_SMALL', 'NOT_IMAGE')""", (list(set(place_ids)), within)).fetchall())

    def update_image_meta(self, place_id, c):
        """다시 받지 않은 사진도 지금 규칙의 용도·출처·근거로 고친다. 상태와 확인 시각은 그대로 둔다."""
        self.conn.execute("""
            UPDATE place_images SET usage = %s, license = %s, credit = %s, match_basis = %s, score = %s
            WHERE place_id = %s AND url = %s AND usage <> 'SERVE'""", (c.usage, c.license, c.credit, c.match_basis, c.score, place_id, c.url[:2000]))

    def places_of_page(self, page_id):
        return self.conn.execute("""
            SELECT s.place_id, s.kind, s.discovered_by FROM place_web_sources s WHERE s.page_id = %s
              AND s.status <> 'REJECTED'""", (page_id,)).fetchall()

    def save_fetch(self, page_id, response, title=None, text_excerpt=None, structured=None, rendered=False,
                   has_facts=False, render_pending=False):
        """render_pending: 그려야 읽을 수 있는데 이번에 그리지 못한 페이지. structured.render_pending·render_tries로 남겨
        due_pages가 RETRY_RENDER 간격으로 조건부 요청 없이 다시 받아 그린다."""
        if response.outcome == "OK" and response.not_modified:
            self.conn.execute("UPDATE web_pages SET status = 'OK', fetched_at = now(), fail_count = 0, "
                              "next_fetch_at = now() + %s WHERE id = %s",
                              (REFETCH_FACT_PAGE if has_facts else REFETCH_OTHER_PAGE, page_id))
            return
        if response.outcome == "OK":
            self.conn.execute("""
                UPDATE web_pages SET status = 'OK', http_status = %(status)s, final_url = %(final_url)s, etag = %(etag)s,
                    last_modified = %(last_modified)s,
                    changed_at = CASE WHEN content_hash IS DISTINCT FROM %(hash)s THEN now() ELSE changed_at END,
                    content_hash = %(hash)s, content_type = %(content_type)s, rendered = %(rendered)s, title = %(title)s,
                    text_excerpt = coalesce(%(excerpt)s, text_excerpt),
                    structured = CASE WHEN %(pending)s THEN coalesce(%(structured)s::jsonb, '{}') || jsonb_build_object(
                                     'render_pending', true,
                                     'render_tries', coalesce((structured ->> 'render_tries')::int, 0) + 1)
                                 ELSE coalesce(%(structured)s::jsonb, structured) END,
                    fetched_at = now(), fail_count = 0, last_error = CASE WHEN %(pending)s THEN %(error)s END,
                    next_fetch_at = now() + CASE WHEN %(pending)s
                        THEN (%(render_retry)s::interval[])[least(coalesce((structured ->> 'render_tries')::int, 0) + 1,
                                                                   %(render_steps)s)]
                        ELSE %(refetch)s END
                WHERE id = %(id)s""", {
                "status": response.status, "final_url": response.final_url, "etag": response.etag,
                "last_modified": response.last_modified, "hash": response.content_hash,
                "content_type": response.content_type[:100], "rendered": rendered, "title": without_nul(title or "")[:500],
                "excerpt": without_nul(text_excerpt) if text_excerpt else text_excerpt, "structured": jsonb(structured) if structured else None,
                "pending": render_pending, "error": without_nul(response.error or "")[:300] or None, "render_retry": list(RETRY_RENDER), "render_steps": len(RETRY_RENDER),
                "refetch": REFETCH_FACT_PAGE if has_facts else REFETCH_OTHER_PAGE, "id": page_id})
            return
        fails = self.conn.execute("SELECT fail_count FROM web_pages WHERE id = %s", (page_id,)).fetchone()[0]
        delay = RETRY_AFTER_FAILURE[min(fails, len(RETRY_AFTER_FAILURE) - 1)]
        # robots.txt 금지와 사설망 주소는 다시 받아도 같아서 가장 긴 간격으로 미룬다.
        if response.outcome in ("ROBOTS", "BLOCKED_HOST", "NOT_HTML", "NO_HOST"):
            delay = RETRY_AFTER_FAILURE[-1]
        self.conn.execute("""
            UPDATE web_pages SET status = %s, http_status = %s, final_url = %s, fail_count = fail_count + 1,
                last_error = %s, next_fetch_at = now() + %s WHERE id = %s""",
                          (response.outcome, response.status or None, response.final_url,
                           without_nul(response.error or "")[:300], delay, page_id))

    def mark_rejection(self, place_id, page_id, reason, rules_version):
        """판정 규칙으로 거절·후보로 내린 연결의 사유와 규칙 판. 규칙이 바뀌면 revalidate가 이 행만 골라 다시 판정한다."""
        self.conn.execute("UPDATE place_web_sources SET reject_reason = %s, rules_version = %s WHERE place_id = %s AND page_id = %s",
                          (reason[:64], rules_version, place_id, page_id))

    def set_link_status(self, place_id, page_id, status, score):
        """확정이 아니면 그 페이지와, 그 페이지에서 따라간 같은 사이트 하위 페이지의 사실을 이 장소에서 거둔다."""
        # 연결 상태와 사실 회수를 함께 남긴다. 도중에 멈추면 거절한 연결의 사실이 남는다.
        with self.conn.transaction():
            self.conn.execute("UPDATE place_web_sources SET status = %s, match_score = %s, last_seen_at = now() "
                              "WHERE place_id = %s AND page_id = %s", (status, score, place_id, page_id))
            if status == "CONFIRMED":
                return
            # 같은 사이트의 다른 페이지가 이 장소로 확인돼 있으면 그 페이지에서 따라간 하위 페이지는 그대로 둔다.
            self.conn.execute("""
                UPDATE place_web_sources s SET status = 'CANDIDATE'
                FROM web_pages w, web_pages parent
                WHERE s.place_id = %s AND s.discovered_by = 'link' AND s.status = 'CONFIRMED' AND w.id = s.page_id
                  AND parent.id = %s AND w.host = parent.host
                  AND NOT EXISTS (SELECT 1 FROM place_web_sources o JOIN web_pages ow ON ow.id = o.page_id
                                  WHERE o.place_id = s.place_id AND o.status = 'CONFIRMED' AND o.discovered_by <> 'link'
                                    AND o.page_id <> parent.id AND ow.host = parent.host)""", (place_id, page_id))
            self.conn.execute("""
                UPDATE place_fact_claims c SET superseded_at = now()
                WHERE c.place_id = %s AND c.superseded_at IS NULL AND c.method <> 'reviewed' AND c.source_ref LIKE 'http%%'
                  AND NOT EXISTS (SELECT 1 FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
                                  WHERE s.place_id = c.place_id AND s.status = 'CONFIRMED'
                                    AND c.source_ref IN (w.url, w.final_url))""", (place_id,))

    def replace_rule_claims(self, place_id, claims, source_kind, source_ref):
        """한 페이지를 다시 읽은 결과로 그 페이지의 규칙 추출 값을 바꾼다. 이번에 읽히지 않은 필드는 대체됨으로 둔다."""
        self.add_claims(place_id, claims, source_kind, source_ref)
        self.conn.execute("""
            UPDATE place_fact_claims SET superseded_at = now()
            WHERE place_id = %s AND source_ref = %s AND superseded_at IS NULL AND method <> 'reviewed'
              AND NOT (field || '/' || method = ANY(%s))""",
                          (place_id, source_ref[:2000], [f"{c.field}/{c.method}" for c in claims]))

    def add_claims(self, place_id, claims, source_kind, source_ref):
        """같은 장소·필드·출처·방법은 한 행이다. 새 관측이 값을 바꾸고 대체 표시를 지운다."""
        for c in claims:
            value = jsonb(c.value, sort_keys=True)
            self.conn.execute("""
                INSERT INTO place_fact_claims (place_id, field, value, source_kind, source_ref, method, evidence)
                VALUES (%s, %s, %s::jsonb, %s, %s, %s, %s)
                ON CONFLICT (place_id, field, source_ref, method) DO UPDATE SET
                    value = EXCLUDED.value, evidence = EXCLUDED.evidence, source_kind = EXCLUDED.source_kind,
                    observed_at = now(), superseded_at = NULL
                """, (place_id, c.field, value, source_kind, source_ref[:2000], c.method, without_nul(c.evidence or "")[:500]))

    def add_image(self, place_id, c, status=None, content_type=None, size=None):
        self.conn.execute("""
            INSERT INTO place_images (place_id, url, source, page_url, usage, license, credit, width, height, bytes,
                                      content_type, match_basis, score, status, checked_at)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, CASE WHEN %s::text IS NULL THEN NULL ELSE now() END)
            ON CONFLICT (place_id, url) DO UPDATE SET status = EXCLUDED.status, checked_at = EXCLUDED.checked_at,
                usage = EXCLUDED.usage, license = EXCLUDED.license, credit = EXCLUDED.credit,
                source = EXCLUDED.source, page_url = EXCLUDED.page_url, content_type = EXCLUDED.content_type,
                match_basis = EXCLUDED.match_basis,
                width = coalesce(EXCLUDED.width, place_images.width), height = coalesce(EXCLUDED.height, place_images.height),
                bytes = coalesce(EXCLUDED.bytes, place_images.bytes), score = EXCLUDED.score
            WHERE place_images.usage <> 'SERVE' OR EXCLUDED.usage = 'SERVE'
            """, (place_id, c.url[:2000], c.source, c.page_url, c.usage, c.license, c.credit, _int4(c.width), _int4(c.height),
                  _int4(size), (content_type or "")[:60] or None, c.match_basis, c.score, status or "UNCHECKED", status))

    def cached_search(self, provider, query):
        row = self.conn.execute("SELECT status, results FROM web_search_results WHERE provider = %s AND query = %s "
                                "AND status IN ('OK', 'EMPTY') AND searched_at > now() - %s",
                                (provider, query, SEARCH_AGAIN_AFTER)).fetchone()
        return (row[1] or [], row[0]) if row else None

    def save_search(self, provider, query, results, status):
        self.conn.execute("""
            INSERT INTO web_search_results (provider, query, status, results) VALUES (%s, %s, %s, %s::jsonb)
            ON CONFLICT (provider, query) DO UPDATE SET status = EXCLUDED.status, results = EXCLUDED.results,
                searched_at = now()""", (provider, query, status, jsonb(results)))

    def provider_usable(self, provider, daily_limit, usage_key=None, zone="UTC"):
        """쉬는 중이 아니고 오늘(공급처 시간대) 상한 안이면 True. 쉬는 시간이 지난 공급자는 다음 질의가 시험 질의가 된다.
        usage_key는 그 나라 몫을 세는 이름(나라:공급자)이고, 쉬는 상태는 공급자 하나로 함께 본다."""
        row = self.conn.execute("SELECT state, blocked_until > now() FROM search_provider_state WHERE provider = %s",
                                (provider,)).fetchone()
        if row and row[0] in ("BLOCKED", "AUTH_REQUIRED", "QUOTA") and row[1]:
            return False
        used = self.conn.execute("SELECT calls FROM api_call_usage WHERE provider = %s AND day = (now() AT TIME ZONE %s)::date",
                                 ("search:" + (usage_key or provider), zone)).fetchone()
        return (used[0] if used else 0) < daily_limit

    def record_provider(self, provider, status, cooldown_hours, usage_key=None, zone="UTC"):
        """질의 결과로 공급자 상태를 바꾼다. 막히면 연속 횟수만큼 두 배로 오래 쉬게 하고, 하루 쿼터 소진은 공급처 시간대 자정까지 쉰다."""
        self.conn.execute("""
            INSERT INTO api_call_usage (provider, day, calls) VALUES (%s, (now() AT TIME ZONE %s)::date, 1)
            ON CONFLICT (provider, day) DO UPDATE SET calls = api_call_usage.calls + 1""", ("search:" + (usage_key or provider), zone))
        if status in ("OK", "EMPTY"):
            self.conn.execute("""
                INSERT INTO search_provider_state (provider, state, last_ok_at, consecutive_blocks, blocked_until)
                VALUES (%s, 'OK', now(), 0, NULL)
                ON CONFLICT (provider) DO UPDATE SET state = 'OK', last_ok_at = now(), consecutive_blocks = 0,
                    blocked_until = NULL, updated_at = now()""", (provider,))
        elif status == "QUOTA":
            self.conn.execute("""
                INSERT INTO search_provider_state (provider, state, consecutive_blocks, blocked_until, last_error)
                VALUES (%s, 'QUOTA', 0, (date_trunc('day', now() AT TIME ZONE %s) + interval '1 day 5 minutes') AT TIME ZONE %s,
                        'daily quota')
                ON CONFLICT (provider) DO UPDATE SET state = 'QUOTA', blocked_until = EXCLUDED.blocked_until,
                    last_error = EXCLUDED.last_error, updated_at = now()""", (provider, zone, zone))
        elif status in ("BLOCKED", "AUTH_REQUIRED"):
            self.conn.execute("""
                INSERT INTO search_provider_state (provider, state, consecutive_blocks, blocked_until, last_error)
                VALUES (%s, %s, 1, now() + make_interval(hours => %s), %s)
                ON CONFLICT (provider) DO UPDATE SET state = EXCLUDED.state,
                    consecutive_blocks = search_provider_state.consecutive_blocks + 1,
                    blocked_until = now() + make_interval(hours => %s * power(2, LEAST(search_provider_state.consecutive_blocks, 4))::int),
                    last_error = EXCLUDED.last_error, updated_at = now()""",
                              (provider, status, cooldown_hours, status, cooldown_hours))

    def missing_facts(self, place_ids, fields):
        """{place_id: 빠진 필드 집합}. 아직 받지 않은 후보 페이지가 있는 장소는 그 페이지를 먼저 읽어야 해 뺀다.
        공식·관광기관·참고 수준의 낡지 않은 값이 있으면 그 필드는 채워진 것으로 본다."""
        rows = self.conn.execute(f"""
            SELECT p.id, array(SELECT DISTINCT c.field FROM place_fact_claims c
                               WHERE c.place_id = p.id AND c.field = ANY(%s) AND c.superseded_at IS NULL
                                 AND c.source_kind IN ('OFFICIAL', 'TOURISM', 'REFERENCE', 'OPEN_DATA')
                                 AND c.value ->> 'stale' IS DISTINCT FROM 'true'
                                 AND c.value ->> 'partial' IS DISTINCT FROM 'true')
            FROM unnest(%s::bigint[]) AS p(id)
            WHERE NOT EXISTS (SELECT 1 FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
                              WHERE s.place_id = p.id AND s.status = 'CANDIDATE' AND w.status = 'NEW'
                                AND s.kind NOT IN ({NO_FETCH_SQL}))""", (list(fields), list(place_ids))).fetchall()
        return {place_id: set(fields) - set(have) for place_id, have in rows}

    def website_claims(self, place_ids):
        """관광기관 원문 등이 알려 준 홈페이지(place_fact_claims website)."""
        return [(p, u, "claim") for p, u in self.conn.execute("""
            SELECT place_id, value ->> 'url' FROM place_fact_claims
            WHERE field = 'website' AND superseded_at IS NULL AND place_id = ANY(%s) AND value ->> 'url' LIKE 'http%%'
            """, (list(place_ids),)).fetchall()]

    def mark_searched(self, place_id, provider, result):
        """검색 시각·공급자만 남긴다. 다음에 맡을 시각은 장소 처리를 마친 뒤 queue.finish가 정한다."""
        self.conn.execute("""
            INSERT INTO place_web_status (place_id, searched_at, search_provider, last_result)
            VALUES (%s, now(), %s, %s)
            ON CONFLICT (place_id) DO UPDATE SET searched_at = now(), search_provider = EXCLUDED.search_provider,
                last_result = EXCLUDED.last_result, updated_at = now()""", (place_id, provider[:16], result))

    def mark_phone_lookup(self, place_id):
        self.conn.execute("""
            INSERT INTO place_web_status (place_id, phone_lookup_at) VALUES (%s, now())
            ON CONFLICT (place_id) DO UPDATE SET phone_lookup_at = now(), updated_at = now()""", (place_id,))

    def phone_lookup_due(self, place_ids, every):
        """전화번호 공개 API에 every 안에 묻지 않은 장소."""
        rows = self.conn.execute("""
            SELECT p.id FROM unnest(%s::bigint[]) AS p(id) LEFT JOIN place_web_status w ON w.place_id = p.id
            WHERE w.phone_lookup_at IS NULL OR w.phone_lookup_at < now() - %s""", (list(place_ids), every)).fetchall()
        return {r[0] for r in rows}

    def place_progress(self, place_ids, fields):
        """{place_id: (얻은 필드 집합, 받을 후보 페이지가 남았는지, 연결 페이지가 모두 일시 실패인지)}.
        image는 보여 줄 수 있는 사진(places.image_url 또는 SERVE로 확인된 후보)이 있으면 얻은 것으로 본다."""
        rows = self.conn.execute(f"""
            SELECT p.id,
                   array(SELECT DISTINCT c.field FROM place_fact_claims c
                         WHERE c.place_id = p.id AND c.field = ANY(%s) AND c.superseded_at IS NULL
                           AND c.source_kind IN ('OFFICIAL', 'TOURISM', 'REFERENCE', 'OPEN_DATA')
                           AND c.value ->> 'stale' IS DISTINCT FROM 'true'
                           AND c.value ->> 'partial' IS DISTINCT FROM 'true'),
                   (pl.image_url IS NOT NULL AND NOT EXISTS (SELECT 1 FROM place_images bad
                         WHERE bad.place_id = p.id AND bad.url = pl.image_url AND bad.status <> 'OK'))
                     OR EXISTS (SELECT 1 FROM place_images i WHERE i.place_id = p.id AND i.status = 'OK'
                                                       AND i.usage = 'SERVE' AND i.license IS NOT NULL),
                   EXISTS (SELECT 1 FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
                           WHERE s.place_id = p.id AND s.status = 'CANDIDATE' AND w.status = 'NEW' AND s.kind NOT IN ({NO_FETCH_SQL})),
                   EXISTS (SELECT 1 FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
                           WHERE s.place_id = p.id AND s.status <> 'REJECTED') AND NOT EXISTS (
                       SELECT 1 FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
                       WHERE s.place_id = p.id AND s.status <> 'REJECTED' AND w.status NOT IN ('FAILED', 'HTTP_ERROR'))
            FROM unnest(%s::bigint[]) AS p(id) JOIN places pl ON pl.id = p.id""", (list(fields), list(place_ids))).fetchall()
        return {pid: (set(have) | ({"image"} if image else set()), left, failed) for pid, have, image, left, failed in rows}
