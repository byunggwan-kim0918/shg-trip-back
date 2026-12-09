"""
수집 주기의 DB 동작(대기열·상태·잠금·중단 복구·사실 갱신·사진 상태)을 실제 PostgreSQL(V74 스키마)에서 확인한다.
PLACE_TEST_DSN(예: 통합 테스트 DB trip_it_web)이 없으면 건너뛴다. 각 테스트는 트랜잭션 안에서 돌고 되돌린다.
"""
import os
from datetime import timedelta

import pytest

psycopg = pytest.importorskip("psycopg")
DSN = os.environ.get("PLACE_TEST_DSN")
pytestmark = pytest.mark.skipif(not DSN, reason="PLACE_TEST_DSN 없음")

from pipeline import countries, cycle  # noqa: E402
from pipeline.web import facts, images, queue  # noqa: E402
from pipeline.web.store import Store  # noqa: E402

COUNTRY = "ZZ"
ROLES = ("SIGHT",)


@pytest.fixture
def conn():
    c = psycopg.connect(DSN)
    try:
        yield c
    finally:
        c.rollback()
        c.close()


def place(conn, name):
    return conn.execute("""
        INSERT INTO places (name, address, latitude, longitude, category, country, region, place_role, source, active)
        VALUES (%s, 'addr ' || %s, 35.0, 135.0, 'Landmarks and Outdoors', %s, 'ZZ_CYCLE_TEST', 'SIGHT', 'test', true)
        RETURNING id""", (name, name, COUNTRY)).fetchone()[0]


REFRESH = queue.refresh_of(countries.load("JP"))


def test_finished_places_are_not_taken_again_and_new_places_are(conn):
    a, b = place(conn, "cycle-a"), place(conn, "cycle-b")
    assert set(queue.select_due(conn, COUNTRY, ROLES, 10)) == {a, b}
    queue.finish(conn, [queue.decide(a, [], 0, REFRESH), queue.decide(b, ["menu"], 0, REFRESH)])
    assert queue.select_due(conn, COUNTRY, ROLES, 10) == []
    c = place(conn, "cycle-c")
    assert queue.select_due(conn, COUNTRY, ROLES, 10) == [c]


def test_quota_waits_come_before_new_places_once_due(conn):
    old, new = place(conn, "cycle-quota"), place(conn, "cycle-new")
    queue.finish(conn, [queue.Outcome(old, "QUOTA_WAIT", ("opening_hours",), timedelta(0), "search_quota")])
    assert queue.select_due(conn, COUNTRY, ROLES, 10)[0] == old
    assert new in queue.select_due(conn, COUNTRY, ROLES, 10)


def test_repeated_failures_back_off(conn):
    a = place(conn, "cycle-backoff")
    for _ in range(2):
        queue.finish(conn, [queue.decide(a, ["menu"], queue.attempts_of(conn, [a]).get(a, 0), REFRESH)])
    attempts, wait = conn.execute("SELECT attempts, next_attempt_at - now() FROM place_web_status WHERE place_id = %s",
                                  (a,)).fetchone()
    assert attempts == 2 and wait > timedelta(days=29)


def test_changed_page_replaces_the_old_value_without_duplicates(conn):
    a = place(conn, "cycle-hours")
    store = Store(conn)
    url = "https://example.jp/cycle-hours"
    v1 = facts.Claim("opening_hours", {"days": {"mon": [[540, 1020]]}}, "text_rule", "9-17")
    v2 = facts.Claim("opening_hours", {"days": {"mon": [[600, 1080]]}}, "text_rule", "10-18")
    store.replace_rule_claims(a, [v1], "OFFICIAL", url)
    store.replace_rule_claims(a, [v2], "OFFICIAL", url)
    rows = conn.execute("SELECT value, superseded_at FROM place_fact_claims WHERE place_id = %s AND field = 'opening_hours'",
                        (a,)).fetchall()
    assert len(rows) == 1 and rows[0][0]["days"]["mon"] == [[600, 1080]] and rows[0][1] is None
    store.replace_rule_claims(a, [], "OFFICIAL", url)
    assert conn.execute("SELECT superseded_at IS NOT NULL FROM place_fact_claims WHERE place_id = %s", (a,)).fetchone()[0]


def test_removed_image_is_marked_broken_not_deleted(conn):
    a = place(conn, "cycle-image")
    store = Store(conn)
    c = images.ImageCandidate("https://example.jp/a.jpg", "official_site", "PREVIEW", "og_official", "https://example.jp/")
    store.add_image(a, c, "OK", "image/jpeg", 1000)
    store.add_image(a, c, "BROKEN")
    assert conn.execute("SELECT count(*), max(status) FROM place_images WHERE place_id = %s", (a,)).fetchone() == (1, "BROKEN")


def test_country_lock_blocks_a_second_run(conn):
    other = psycopg.connect(DSN, autocommit=True)
    try:
        key = "place-cycle:ZZ"
        assert conn.execute("SELECT pg_try_advisory_lock(hashtext(%s))", (key,)).fetchone()[0]
        assert not other.execute("SELECT pg_try_advisory_lock(hashtext(%s))", (key,)).fetchone()[0]
        conn.execute("SELECT pg_advisory_unlock(hashtext(%s))", (key,))
    finally:
        other.close()


def test_interrupted_task_is_closed_and_runs_again(conn):
    conn.execute("INSERT INTO batch_runs (run_id, stage, status, country, started_at) "
                 "VALUES (gen_random_uuid(), 'cycle:crawl', 'RUNNING', %s, now() - interval '2 hours')", (COUNTRY,))
    conn.execute("INSERT INTO batch_runs (run_id, stage, status) VALUES (gen_random_uuid(), '[4/4] 임베딩', 'RUNNING')")
    assert cycle.close_interrupted(conn, COUNTRY) == 1
    assert cycle.due(conn, COUNTRY, "crawl", timedelta(days=1), False)


def test_rejecting_one_page_keeps_subpages_of_another_confirmed_page_on_the_site(conn):
    a = place(conn, "cycle-subpage")
    store = Store(conn)
    good, bad, sub = (store.page_id(f"https://park.example.kr/{p}", "park.example.kr") for p in ("a", "b", "a/hours"))
    store.link(a, good, "TOURISM", "search:kakao_web", 0.9, "CONFIRMED")
    store.link(a, bad, "TOURISM", "search:kakao_web")
    store.link(a, sub, "TOURISM", "link", 0.9, "CONFIRMED")
    store.add_claims(a, [facts.Claim("opening_hours", {"days": {"mon": [[540, 1080]]}}, "text_rule", "9-18")], "TOURISM",
                     "https://park.example.kr/a/hours")
    store.set_link_status(a, bad, "REJECTED", 0.0)
    assert conn.execute("SELECT status FROM place_web_sources WHERE place_id = %s AND page_id = %s", (a, sub)).fetchone()[0] == "CONFIRMED"
    assert conn.execute("SELECT superseded_at IS NULL FROM place_fact_claims WHERE place_id = %s", (a,)).fetchone()[0]


def test_unrendered_page_keeps_its_text_and_is_fetched_again_in_full(conn):
    from pipeline.web import fetch
    a = place(conn, "cycle-render")
    store = Store(conn)
    page = store.page_id("https://spa.example.jp/", "spa.example.jp")
    store.link(a, page, "OFFICIAL", "search:kakao_web")
    ok = fetch.Response("https://spa.example.jp/", "https://spa.example.jp/", 200, etag='"v1"')
    store.save_fetch(page, ok, title="店", text_excerpt="営業時間 9:00-17:00", structured={"extractor": "x"},
                     render_pending=True)
    text, tries, wait = conn.execute("SELECT text_excerpt, structured ->> 'render_tries', next_fetch_at - now() FROM web_pages "
                                     "WHERE id = %s", (page,)).fetchone()
    assert text and tries == "1" and timedelta(hours=23) < wait <= timedelta(days=1)
    store.save_fetch(page, ok, structured={"extractor": "x"}, render_pending=True)
    assert conn.execute("SELECT next_fetch_at - now() > interval '2 days' FROM web_pages WHERE id = %s", (page,)).fetchone()[0]
    conn.execute("UPDATE web_pages SET next_fetch_at = now() WHERE id = %s", (page,))
    due = store.due_pages([a], "x")
    assert due and due[0][2] is None
    store.save_fetch(page, ok, structured={"extractor": "x"}, rendered=True)
    assert conn.execute("SELECT structured ? 'render_pending' FROM web_pages WHERE id = %s", (page,)).fetchone()[0] is False


def test_low_yield_search_host_is_skipped_but_counted_per_country(conn):
    store = Store(conn)
    a = place(conn, "cycle-junk")
    for i in range(60):
        page = store.page_id(f"https://farm.example.kr/{i}", "farm.example.kr")
        conn.execute("UPDATE web_pages SET title = repeat('글', 250) WHERE id = %s", (page,))
        store.link(a, page, "LISTING", "search:kakao_web", 0.5, "CONFIRMED" if i < 2 else "REJECTED")
    assert "farm.example.kr" in store.junk_hosts(COUNTRY, 20, 50, 0.05)
    assert "farm.example.kr" not in store.junk_hosts("JP", 20, 50, 0.05)
    assert "farm.example.kr" not in store.junk_hosts(COUNTRY, 20, 50, 0.03)


def test_page_that_could_not_be_rendered_keeps_its_confirmed_link_and_facts(conn):
    from argparse import Namespace
    from collections import Counter
    from pipeline.web import fetch, run
    from pipeline.web.parse import parse
    a = place(conn, "cycle-spa")
    store = Store(conn)
    page = store.page_id("https://spa2.example.jp/", "spa2.example.jp")
    store.link(a, page, "OFFICIAL", "search:kakao_web", 0.9, "CONFIRMED")
    store.add_claims(a, [facts.Claim("opening_hours", {"days": {"mon": [[540, 1020]]}}, "text_rule", "9-17")], "OFFICIAL",
                     "https://spa2.example.jp/")
    shell = '<html><body><div id="app"></div><script>' + "x" * 30000 + "</script></body></html>"
    result = run.PageResult(page, "https://spa2.example.jp/",
                            fetch.Response("https://spa2.example.jp/", "https://spa2.example.jp/", 200, text=shell),
                            parsed=parse(shell), needs_render=True)
    args = Namespace(render=True, images=False)
    run._persist(store, result, {a: {"id": a, "name": "cycle-spa", "address": None, "phone": None}}, set(), None,
                 Counter(), args)
    assert conn.execute("SELECT status FROM place_web_sources WHERE page_id = %s", (page,)).fetchone()[0] == "CONFIRMED"
    assert conn.execute("SELECT count(*) FROM place_fact_claims WHERE place_id = %s AND superseded_at IS NULL",
                        (a,)).fetchone()[0] == 1
    assert conn.execute("SELECT structured ->> 'render_pending' FROM web_pages WHERE id = %s", (page,)).fetchone()[0] == "true"
    assert store.due_pages([a], run.EXTRACTOR_VERSION) == []


def test_new_url_from_a_source_puts_a_finished_place_back_in_front(conn):
    a = place(conn, "cycle-url-found")
    queue.finish(conn, [queue.decide(a, [], 0, REFRESH)])
    store = Store(conn)
    page = store.page_id("https://new.example.kr/", "new.example.kr")
    assert store.link(a, page, "OFFICIAL", "overture") is True
    assert store.link(a, page, "OFFICIAL", "overture") is False
    assert queue.mark_url_found(conn, [a]) == 1
    assert queue.select_due(conn, COUNTRY, ROLES, 10) == [a]


def test_hotpepper_payload_past_cache_hours_is_deleted_and_never_becomes_a_fact(conn):
    from types import SimpleNamespace
    from pipeline.web import hotpepper
    a = conn.execute("""
        INSERT INTO places (name, address, latitude, longitude, category, country, region, place_role, source, active)
        VALUES ('鳥貴族', 'addr', 35.0, 135.0, 'Restaurant', %s, 'ZZ_CYCLE_TEST', 'MEAL', 'test', true) RETURNING id""",
                     (COUNTRY,)).fetchone()[0]
    conn.execute("INSERT INTO provider_records (provider, record_id, payload, fetched_at) VALUES ('hotpepper', 'J-old', '{}', "
                 "now() - interval '25 hours')")

    class Client:
        calls, stopped = 0, None

        def get(self, params):
            self.calls += 1
            return {"results_available": 1, "shop": [{"id": "J-new", "name": "鳥貴族 本店", "lat": 35.0001, "lng": 135.0,
                                                      "open": "17:00～23:00", "budget": {"average": "3000円"}}]}
    config = SimpleNamespace(code=COUNTRY, raw={"hotpepper": {"cache_hours": 24}})
    stats = hotpepper.run(Store(conn), config, client=Client(), log=lambda m: None)
    assert stats["purged_before"] >= 1 and stats["matched.hotpepper_name_branch"] == 1
    assert conn.execute("SELECT place_id FROM place_source_refs WHERE source = 'hotpepper' AND source_record_id = 'J-new'"
                        ).fetchone()[0] == a
    assert conn.execute("SELECT payload ->> 'open' FROM provider_records WHERE record_id = 'J-new'").fetchone()[0] == "17:00～23:00"
    assert conn.execute("SELECT count(*) FROM place_fact_claims WHERE place_id = %s", (a,)).fetchone()[0] == 0


def test_opendata_resumes_from_the_file_where_the_catalog_refused(conn, monkeypatch):
    import json as _json
    from types import SimpleNamespace
    from pipeline.web import opendata
    monkeypatch.setattr(opendata.time, "sleep", lambda s: None)
    urls = [f"https://zz.example/{i}_table.csv" for i in range(6)]
    asked = []

    def fetch(url, refuse_from):
        if "package_search" in url:
            return _json.dumps({"result": {"count": 6, "results": [{"resources": [{"format": "CSV", "url": u}]} for u in urls]}})
        asked.append(url)
        if urls.index(url) >= refuse_from:
            raise opendata.Refused("403")
        return "名称,緯度,経度\nzz-none,0,0\n".encode()
    config = SimpleNamespace(code=COUNTRY, raw={"opendata": {"catalogs": ["https://zz.example"], "titles": ["t"]}})
    with pytest.raises(RuntimeError):
        opendata.run(Store(conn), config, fetch=lambda u: fetch(u, 2), log=lambda m: None)
    asked.clear()
    opendata.run(Store(conn), config, fetch=lambda u: fetch(u, 99), log=lambda m: None)
    assert asked == urls[2:]


def test_revalidation_rejects_other_subject_pages_and_keeps_independent_facts(conn):
    from pipeline.web import revalidate
    a = place(conn, "동래시장")
    store = Store(conn)
    parking = store.page_id("https://jucha.example.kr/dongnae", "jucha.example.kr")
    official = store.page_id("https://market.example.kr/", "market.example.kr")
    conn.execute("UPDATE web_pages SET title = '동래시장공영주차장 주차요금·운영시간', status = 'OK' WHERE id = %s", (parking,))
    conn.execute("UPDATE web_pages SET title = '동래시장 공식 홈페이지', status = 'OK' WHERE id = %s", (official,))
    store.link(a, parking, "LISTING", "search:naver_api", 0.7, "CONFIRMED")
    store.link(a, official, "OFFICIAL", "db", 0.9, "CONFIRMED")
    hours = facts.Claim("opening_hours", {"days": {"mon": [[0, 1440]]}}, "text_rule", "24시간")
    store.add_claims(a, [hours], "LISTING", "https://jucha.example.kr/dongnae")
    store.add_claims(a, [facts.Claim("phone", {"number": "051-000-0000"}, "text_rule", "전화")], "OFFICIAL", "https://market.example.kr/")
    assert revalidate.run(store, COUNTRY, dry_run=True, log=lambda m: None)["verdict.OTHER:annex"] == 1
    assert conn.execute("SELECT status FROM place_web_sources WHERE page_id = %s", (parking,)).fetchone()[0] == "CONFIRMED"
    revalidate.run(store, COUNTRY, log=lambda m: None)
    assert conn.execute("SELECT status FROM place_web_sources WHERE page_id = %s", (parking,)).fetchone()[0] == "REJECTED"
    assert conn.execute("SELECT reject_reason, rules_version FROM place_web_sources WHERE page_id = %s", (parking,)).fetchone() \
        == ("subject:annex:공영주차장", revalidate.fingerprint())
    active = dict(conn.execute("SELECT field, superseded_at IS NULL FROM place_fact_claims WHERE place_id = %s", (a,)).fetchall())
    assert active == {"opening_hours": False, "phone": True}


def test_rejection_from_an_older_rule_is_reread_when_the_rule_no_longer_rejects(conn):
    from pipeline.web import revalidate
    a = place(conn, "경포호")
    store = Store(conn)
    page = store.page_id("https://blog.example.kr/gyeongpo", "blog.example.kr")
    conn.execute("UPDATE web_pages SET title = '경포호 산책 안내' WHERE id = %s", (page,))
    store.link(a, page, "LISTING", "search:naver_api", 0.0, "REJECTED")
    store.mark_rejection(a, page, "subject:event:ライブ", "old-rules")
    stats = revalidate.run(store, COUNTRY, log=lambda m: None)
    assert stats["verdict.RESTORE:subject"] == 1
    assert conn.execute("SELECT status, match_score, reject_reason FROM place_web_sources WHERE page_id = %s", (page,)).fetchone() \
        == ("CANDIDATE", None, None)


def test_stored_excerpt_without_the_name_is_reread_instead_of_rejected(conn):
    from pipeline.web import revalidate
    a = place(conn, "해동용궁사")
    store = Store(conn)
    page = store.page_id("https://access.example.kr/1", "access.example.kr")
    conn.execute("UPDATE web_pages SET title = '관광지·명소(상세) | 무장애 관광정보' WHERE id = %s", (page,))
    store.link(a, page, "TOURISM", "search:naver_api", 0.9, "CONFIRMED")
    revalidate.run(store, COUNTRY, log=lambda m: None)
    assert conn.execute("SELECT status, match_score FROM place_web_sources WHERE page_id = %s", (page,)).fetchone() == ("CONFIRMED", None)


def test_nul_from_json_ld_is_dropped_instead_of_failing_the_page(conn):
    a = place(conn, "cycle-nul")
    store = Store(conn)
    page_id = store.page_id("https://example.jp/menu-nul", "example.jp")
    menu = facts.Claim("menu", {"items": [{"name": "\x00", "price": 3960}, {"name": "オイル\x00", "price": 500}]}, "json_ld", "menu\x00")
    store.add_claims(a, [menu], "OFFICIAL", "https://example.jp/menu-nul")
    store.save_search("ddg", "nul-query", [{"title": "a\x00b"}], "OK")
    value = conn.execute("SELECT value FROM place_fact_claims WHERE place_id = %s", (a,)).fetchone()[0]
    assert value["items"][1]["name"] == "オイル" and page_id


def test_photo_recheck_timeout_and_recovery(conn, monkeypatch):
    from collections import Counter
    from pipeline.web.run import _refresh_images
    pid = place(conn, "photo-recheck")
    url = "https://example.org/cover.jpg"
    conn.execute("UPDATE places SET image_url=%s WHERE id=%s", (url, pid))
    store = Store(conn)
    targets = [{"id": pid, "image_url": url}]
    stats = Counter()
    for msg in ("timeout", "HTTP Error 404: Not Found"):
        monkeypatch.setattr(images, "probe", lambda *args, **kwargs: ("BROKEN", None, None, None, None, msg))
        _refresh_images(store, targets, None, stats)
        assert conn.execute("SELECT count(*) FROM place_images WHERE place_id=%s", (pid,)).fetchone() == (1,)
    assert stats["image.retry"] == 1 and stats["image.rechecked.BROKEN"] == 1
    assert not targets[0]["image_url"] and not targets[0]["photo_count"]
    assert "image" not in store.place_progress([pid], [])[pid][0]


def test_unverified_candidate_cannot_overwrite_licensed_image(conn):
    pid = place(conn, "photo-rights")
    store = Store(conn)
    url = "https://example.org/photo.jpg"
    store.add_image(pid, images.ImageCandidate(url, "commons", "SERVE", "depicts:Q1", license="CC0"), "OK")
    store.add_image(pid, images.ImageCandidate(url, "official_site", "PREVIEW", "og_official"), "BROKEN")
    assert conn.execute("SELECT status,license,source FROM place_images WHERE place_id=%s",
                        (pid,)).fetchone() == ("OK", "CC0", "commons")
