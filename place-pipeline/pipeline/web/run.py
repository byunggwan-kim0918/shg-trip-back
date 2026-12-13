"""
장소 웹 정보 수집 한 번: 대상 고르기 → 주소 모으기 → (없으면) 검색 → 받기·확인·추출 → 사진 후보 → 요약.
DB 쓰기는 주 스레드 한 곳에서만 하고, 받기·파싱은 작업 스레드가 한다. 중단해도 다음 실행이 next_fetch_at으로 이어 간다.

실행: WEB_DSN=<DSN> .venv/bin/python -m pipeline.web.run --country JP \
        --limit 300 --overture build/country/raw/overture/japan.parquet --fsq build/country/raw/fsq/japan.parquet \
        --osm build/country/raw/osm/japan-pois-v2.parquet --search --images --out build/web/jp-sample.json
"""
from __future__ import annotations

import argparse
import collections
import heapq
import http.client
import itertools
import json
import os
import queue as queue_module
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter
from dataclasses import dataclass, field
from datetime import timedelta

from .. import countries
from . import discover, excerpt, facts, geohint, hours, images, match, naver, pdf, queue, revalidate, search, subject
from .budget import CallBudget
from . import fetch as fetch_module
from .fetch import (BlockedHost, Fetcher, Response, UnknownHost, _NoRedirect, _Redirect, check_public, inflate, pinned_opener,
                    read_limited)
from .hosts import NO_FETCH_KINDS, HostKinds, canonical, host_of
from ..names import bare_key
from .parse import looks_script_rendered, parse

SEARCHABLE_ROLES = ("SIGHT", "ACTIVITY", "MARKET", "SHOPPING", "MEAL", "CAFE", "BAR", "LODGING", "TRANSIT")
TRUSTED_DISCOVERY = ("db", "overture", "fsq", "wikidata", "osm", "claim", "wikivoyage")
# 같은 호스트를 이만큼 많은 장소가 쓰면 체인 본사 사이트다(pipeline/evidence.py SHARED_HOST_MIN_PLACES와 같다).
CHAIN_HOST_PLACES = 5
SEARCH_RESULTS_TO_FETCH = 5
# 검색 결과에서 서로 다른 장소 이만큼에 나온 호스트는 가게마다 페이지를 둔 안내 사이트다(공식 사이트가 아니다).
SHARED_SEARCH_HOST_PLACES = 3
SOURCE_KIND = {"OFFICIAL": "OFFICIAL", "TOURISM": "TOURISM", "REFERENCE": "REFERENCE", "LISTING": "LISTING",
               "WIKI": "LISTING"}
MAX_RENDERS = 200
RENDER_GOTO_MS = 15000
# 스크립트로 그리는 페이지에서 본문이 이만큼 나오면 그린 것으로 보고, 늦게 붙는 목록을 위해 잠깐 더 기다린다.
RENDER_TEXT_CHARS = 200
RENDER_TEXT_WAIT_MS = 8000
RENDER_SETTLE_MS = 800
RENDER_SUBREQUEST_SECONDS = 10
RENDER_PAGE_BUDGET_SECONDS = (RENDER_GOTO_MS + RENDER_TEXT_WAIT_MS) / 1000
# 첫 페이지에 없으면 같은 사이트 안내 페이지를 따라가 찾는 사실(앞에 둔 것부터).
SUBPAGE_FACTS = ("opening_hours", "admission_fee", "menu", "images")
IMAGES_PER_PAGE = 3
# 같은 사진을 실행마다 다시 받지 않는다. 사이트가 사진을 바꾸거나 지우는 주기보다 짧게 둔다.
IMAGE_RECHECK = timedelta(days=30)
# 판정·추출 규칙(match·facts·images)을 바꾸면 올린다. 받은 페이지를 다음 실행에서 새 규칙으로 다시 읽는다.
EXTRACTOR_VERSION = "13"

_TARGET_COLUMNS = ("id, name, name_ko, country, region, latitude, longitude, address, category, place_role, source, "
                   "fsq_place_id, source_url, wikidata_id, coalesce(wikidata_sitelinks, 0) AS sitelinks, "
                   "tourapi_content_id, phone, image_url")


class Laps:
    """단계별 걸린 시간(초)을 stats["time.<단계>"]에 더한다. lap(이름)은 앞 lap 뒤로 흐른 시간을 그 단계에 넣는다."""

    def __init__(self, stats):
        self.stats = stats
        self.last = time.monotonic()

    def __call__(self, name):
        now = time.monotonic()
        self.stats[f"time.{name}"] += now - self.last
        self.last = now

    def add(self, name, seconds):
        self.stats[f"time.{name}"] += seconds


@dataclass
class PageResult:
    page_id: int
    url: str
    response: object
    parsed: object = None
    rendered: bool = False
    needs_render: bool = False
    subpages: list = field(default_factory=list)
    seconds: float = 0.0
    # 작업 스레드가 미리 낸 판정 [(장소 id, 종류, 찾은 경로, 일치 점수, 상태)]. None이면 저장할 때 판정한다(그린 페이지).
    judged: list | None = None
    links: list | None = None
    image_probes: dict = field(default_factory=dict)


def select_targets(conn, args):
    where = ["active", "merged_into_id IS NULL", "country = %(country)s",
             "coalesce(place_role, '') = ANY(%(roles)s)"]
    params = {"country": args.country, "roles": list(args.roles), "limit": args.limit}
    if args.ids:
        with open(args.ids, encoding="utf-8") as f:
            params["ids"] = [int(x) for x in f.read().split() if x.strip().isdigit()]
        where.append("id = ANY(%(ids)s)")
    if args.queue:
        # 증분 수집: 다음 시각이 지난 장소를 대기열 우선순위대로 맡는다.
        return targets_by_ids(conn, queue.select_due(conn, args.country, args.roles, args.limit))
    if getattr(args, "after_id", None) is not None:
        # 끝난 장소도 새 원천 판과 맞춰야 해 대기열 시각을 보지 않는다.
        params["after_id"] = args.after_id
        where.append("id > %(after_id)s")
        cur = conn.execute(f"SELECT {_TARGET_COLUMNS} FROM places WHERE {' AND '.join(where)} ORDER BY id LIMIT %(limit)s", params)
        names = [d.name for d in cur.description]
        return [dict(zip(names, row)) for row in cur.fetchall()]
    if args.regions:
        params["regions"] = args.regions.split(",")
        where.append("region = ANY(%(regions)s)")
    params["seed"] = str(args.seed)
    if args.order == "priority":
        # 운영 순서: 일정이 참조한 장소 → 최근 후보로 나온 장소 → 알려진 장소 → 새로 들어온(승격된) 장소.
        sql = f"""
            SELECT {_TARGET_COLUMNS} FROM places p WHERE {' AND '.join(where)}
            ORDER BY EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id) DESC,
                     last_candidate_at DESC NULLS LAST, coalesce(wikidata_sitelinks, 0) DESC, created_at DESC, id
            LIMIT %(limit)s"""
    else:
        # 역할·지역마다 고르게: 유명한 곳 반, 나머지 반은 무작위(같은 시드면 같은 표본).
        order = ("row_number() OVER (PARTITION BY place_role, region ORDER BY "
                 "CASE WHEN rn_mod THEN -sitelinks ELSE 0 END, md5(id::text || %(seed)s))")
        sql = f"""
            WITH base AS (SELECT {_TARGET_COLUMNS}, (id %% 2 = 0) AS rn_mod FROM places WHERE {' AND '.join(where)}),
            ranked AS (SELECT *, {order} AS rk FROM base)
            SELECT {_TARGET_COLUMNS.replace('coalesce(wikidata_sitelinks, 0) AS sitelinks', 'sitelinks')}
            FROM ranked ORDER BY rk, md5(id::text || %(seed)s) LIMIT %(limit)s"""
    cur = conn.execute(sql, params)
    names = [d.name for d in cur.description]
    return [dict(zip(names, row)) for row in cur.fetchall()]


def targets_by_ids(conn, ids):
    """주어진 순서대로 대상 행."""
    cur = conn.execute(f"SELECT {_TARGET_COLUMNS} FROM places WHERE id = ANY(%s)", (list(ids),))
    names = [d.name for d in cur.description]
    rows = {r[0]: dict(zip(names, r)) for r in cur.fetchall()}
    return [rows[i] for i in ids if i in rows]


def place_names(t):
    return [n for n in (t.get("name"), t.get("name_local"), t.get("name_ko"), t.get("name_en")) if n]


_LATIN_ONLY = re.compile(r"[A-Za-z0-9 .,'&()\-/]+")


def search_name(t):
    """검색어에 쓸 이름. 현지어 라벨이 있으면 그것을 쓴다."""
    return t.get("name_local") or t["name"]


def run(args, store, log=print):
    stats = Counter()
    started = time.monotonic()
    lap = Laps(stats)
    store.conn = _TimedConn(store.conn, stats)
    dns_before = dict(fetch_module.DNS_STATS)
    config = countries.get(args.country)
    targets = select_targets(store.conn, args)
    lap("targets")
    by_id = {t["id"]: t for t in targets}
    stats["targets"] = len(targets)
    stats["last_target_id"] = max(by_id, default=0)
    log(f"대상 {len(targets)}곳")
    host_kinds = HostKinds()

    found = discover.from_db(targets) + store.website_claims(list(by_id))
    lap("discover.existing_urls")
    con = _duckdb() if (args.overture or args.fsq or args.osm or args.wikivoyage) else None
    if con is not None:
        refs = store.conn.execute("SELECT place_id, source, source_record_id FROM place_source_refs "
                                  "WHERE place_id = ANY(%s)", (list(by_id),)).fetchall()
        found += discover.from_snapshots(con, refs, args.overture, args.fsq)
        lap("discover.source_refs")
        # 원천 id로 이어 두지 않은 장소는 Overture에서 이름·거리로 같은 장소를 찾는다.
        with_refs = {place_id for place_id, source, _ in refs if source == "overture"}
        unref = [t for t in targets if t["id"] not in with_refs]
        for place_id, ref, website, phone in discover.from_overture_names(con, unref, args.overture) if args.overture else []:
            if website and website.lower().startswith("http"):
                found.append((place_id, website, "overture"))
                stats["overture_name.website"] += 1
            if phone:
                store.add_claims(place_id, [facts.Claim("phone", {"number": phone}, "dataset", "overture phones")],
                                 "OPEN_DATA", ref)
                if not by_id[place_id].get("phone"):
                    by_id[place_id]["phone"] = phone
                stats["overture_name.phone"] += 1
        lap("discover.overture_names")
        for place_id, source, record, phone in discover.phones_from_snapshots(con, args.overture, args.fsq):
            store.add_claims(place_id, [facts.Claim("phone", {"number": phone}, "dataset", f"{source} phones")],
                             "OPEN_DATA", f"{source}:{record}")
            if not by_id[place_id].get("phone"):
                by_id[place_id]["phone"] = phone
            stats["discover.phone"] += 1
        lap("discover.source_phones")
        found += discover.from_osm(con, targets, args.osm)
        for place_id, ref, hours, phone, check_date, basis, website in discover.from_osm_tags(con, targets, args.osm):
            if website and website.lower().startswith("http"):
                found.append((place_id, website, "osm"))
                stats["osm.website"] += 1
            claims = osm_claims(hours, phone, check_date, time.localtime().tm_year)
            if claims:
                store.add_claims(place_id, claims, "REFERENCE", ref)
            stats[f"osm.{basis}"] += 1
            stats["osm.hours"] += any(c.field == "opening_hours" for c in claims)
            if claims and phone and not by_id[place_id].get("phone"):
                by_id[place_id]["phone"] = phone.split(";")[0].strip()
        lap("discover.osm")
        voyage = args.wikivoyage.split(",") if args.wikivoyage else []
        found += discover.from_wikivoyage(con, targets, voyage)
        for place_id, ref, hours_text, price, lastedit in discover.wikivoyage_facts(con, targets, voyage):
            claims = wikivoyage_claims(hours_text, price, lastedit, args.country, time.localtime().tm_year)
            if claims:
                store.add_claims(place_id, claims, "REFERENCE", ref)
                stats["wikivoyage.places"] += 1
                stats["wikivoyage.hours"] += any(c.field == "opening_hours" for c in claims)
        lap("discover.wikivoyage")
    # 전화번호 공개 API는 나라 설정(public_apis)에 있는 나라만 쓴다.
    if args.kakao_local and config and "kakao_local" in config.public_apis:
        _kakao_local(store, targets, by_id, stats, args.kakao_local, log, config.public_apis["kakao_local"]["daily_limit"])
        lap("kakao_local")
    # 원천 다시 맞추기(offline)는 내려받은 스냅샷만 본다. Wikidata 질의는 수집 때 장소별로 한다.
    if not getattr(args, "offline", False):
        found += discover.from_wikidata(targets)
        for place_id, name_en in discover.english_names(targets).items():
            by_id[place_id]["name_en"] = name_en
        # 현지어 검색어: 로마자로만 적힌 이름은 그 나라 첫 언어(설정 languages)의 Wikidata 라벨로 찾는다.
        local_language = config.languages[0] if config and config.languages else None
        if local_language and local_language != "en":
            latin = [t for t in targets if _LATIN_ONLY.fullmatch(t.get("name") or "")]
            for place_id, name_local in discover.wikidata_labels(latin, local_language).items():
                by_id[place_id]["name_local"] = name_local
    lap("discover.wikidata")
    if config and "naver_local" in config.public_apis and not getattr(args, "offline", False):
        found += _naver_local(store, targets, found, config.public_apis["naver_local"], args.country, stats)
        lap("naver_local")
    if args.geonames:
        areas = geohint.AreaNames.load(args.geonames, prefer_hangul=bool(config) and config.raw.get("local_script") == "hangul")
        for t in targets:
            if not match.address_tokens(t.get("address"))[1]:
                t["region_hints"] = areas.near(t.get("latitude"), t.get("longitude"))
                stats["geohint.places"] += bool(t["region_hints"])
        lap("geonames")
    links = discover.normalized(found, host_kinds)
    for by in Counter(by for _, _, _, by in links).items():
        stats[f"discover.{by[0]}"] = by[1]
    host_places = Counter(host_of(url) for _, url, _, _ in {(p, u, k, "") for p, u, k, _ in links})
    chain_hosts = {h for h, n in host_places.items() if n >= CHAIN_HOST_PLACES}
    new_links = set()
    for place_id, url, kind, by in links:
        if store.link(place_id, store.page_id(url, host_of(url)), kind, by):
            new_links.add(place_id)
    stats["places_with_new_url"] = len(new_links)
    linked = {p for p, _, k, _ in links if k in ("OFFICIAL", "TOURISM")}
    stats["places_with_url"] = len({p for p, *_ in links})
    stats["places_with_official_or_tourism_url"] = len(linked)
    lap("link_urls")
    if args.discover_only:
        # 검색·받기를 하지 않았으니 주소 찾기를 마친 것으로 적지 않는다. 새 주소가 생긴 장소는 다음 수집이 먼저 받는다.
        stats["queue.url_found"] = queue.mark_url_found(store.conn, sorted(new_links))
        stats["seconds"] = round(time.monotonic() - started)
        return dict(sorted(stats.items()))
    router = search.Router(store, args.country, interval=args.search_interval) if args.search else None
    if router and router.disallowed:
        log(f"robots.txt가 검색 주소를 금지해 쓰지 않는 공급자: {router.disallowed}")
        stats["search.robots_disallowed"] = len(router.disallowed)
    lap("search.setup")
    quota_skipped = set()
    if router:
        quota_skipped |= _search(store, router, targets, host_kinds, stats, args, log, by_fields=False, config=config)[1]
        lap("search.base")
    stats["link.reclassified"] = store.reclassify(host_kinds, list(by_id))
    stats["link.demoted_shared_search_host"] = store.demote_shared_search_hosts(SHARED_SEARCH_HOST_PLACES)
    lap("link_reclassify")

    fetcher = Fetcher()
    _fetch_round(store, fetcher, by_id, chain_hosts, stats, args, log, lap)
    if router:
        # 기본 검색과 받은 페이지로도 빠진 사실은 그 사실 낱말을 붙여 다시 찾는다.
        linked_more, skipped = _search(store, router, targets, host_kinds, stats, args, log, by_fields=True, config=config)
        quota_skipped |= skipped
        lap("search.fields")
        if linked_more:
            _fetch_round(store, fetcher, by_id, chain_hosts, stats, args, log, lap)
        stats.update({f"search.router.{k}": v for k, v in router.stats.items()})
        stats["search.live_queries"] = router.live_queries

    if args.images and not getattr(args, "offline", False):
        _refresh_images(store, targets, fetcher, stats)
        _commons(store, targets, stats, fetcher)
        lap("images.commons")
        _wikipedia_images(store, targets, config, stats, fetcher)
        lap("images.wikipedia")
        if config and "naver_image" in config.public_apis:
            _naver_images(store, targets, config.public_apis["naver_image"], args.country, stats, fetcher)
            lap("images.naver")
    _finish_places(store, targets, quota_skipped if args.search else set(), config, stats)
    lap("finish_places")

    stats["seconds"] = round(time.monotonic() - started)
    stats.update({f"fetch.{k}": v for k, v in fetcher.stats.items()})
    stats.update(_latency_stats(fetcher.latencies))
    stats.update({f"dns.{k}": fetch_module.DNS_STATS[k] - dns_before[k] for k in dns_before})
    store.conn = store.conn.unwrap()
    return {k: (round(v, 2) if isinstance(v, float) else v) for k, v in sorted(stats.items())}


class _TimedConn:
    """DB 문장 수와 걸린 시간을 stats["db.*"]에 센다. 나머지는 원래 연결에 넘긴다."""

    def __init__(self, conn, stats):
        self._conn, self._stats = conn, stats

    def execute(self, *args, **kwargs):
        started = time.monotonic()
        try:
            return self._conn.execute(*args, **kwargs)
        finally:
            self._stats["db.statements"] += 1
            self._stats["db.seconds"] += time.monotonic() - started

    def unwrap(self):
        return self._conn

    def __getattr__(self, name):
        return getattr(self._conn, name)


def _latency_stats(latencies):
    if not latencies:
        return {}
    ordered = sorted(latencies)
    pick = lambda q: round(ordered[min(len(ordered) - 1, int(q * len(ordered)))], 3)  # noqa: E731
    return {"http.p50": pick(0.5), "http.p95": pick(0.95), "http.p99": pick(0.99), "http.max": round(ordered[-1], 3),
            "http.network_seconds": round(sum(ordered), 1)}


def _fetch_round(store, fetcher, by_id, chain_hosts, stats, args, log, lap=None):
    lap = lap or Laps(stats)
    due = store.due_pages(list(by_id), EXTRACTOR_VERSION)
    pages, junk, deferred = schedule_pages(due, store.junk_hosts(args.country, JUNK_HOST_MIN_JUDGED, LOW_YIELD_MIN_JUDGED,
                                                                LOW_YIELD_RATE), PAGES_PER_HOST_PER_RUN, HostKinds())
    # 모음·스팸 호스트 페이지 연결은 거둬, 그 장소가 "받을 페이지 남음"으로 매번 다시 잡히지 않게 한다.
    store.reject_pages([row[0] for row in junk])
    skipped_junk = len(junk)
    log(f"받을 페이지 {len(pages)}개(대기 {len(due)}개, 모음·스팸 호스트 {skipped_junk}개·호스트 상한으로 미룸 {deferred}개)")
    stats["pages.due"] += len(due)
    stats["pages.skipped_junk_host"] += skipped_junk
    stats["pages.deferred_host_cap"] += deferred
    links = store.places_of_pages([row[0] for row in pages])
    known_images = store.recent_images([p for rows in links.values() for p, _, _ in rows], IMAGE_RECHECK) if args.images else set()
    plans = {page_id: [(by_id[p], kind, by) for p, kind, by in rows if p in by_id] for page_id, rows in links.items()}
    lap("fetch.schedule")
    renders = []
    persist_seconds = 0.0
    pool_started = time.monotonic()
    work = HostQueue(pages, fetcher.next_slot)
    done = queue_module.SimpleQueue()

    def worker():
        try:
            while (item := work.take()) is not None:
                host, (page_id, url, etag, lm, _) = item
                refused = False
                try:
                    result = _fetch_page(fetcher, page_id, url, etag, lm, plans.get(page_id, []), chain_hosts,
                                         args.images, known_images)
                    result.links = links.get(page_id, [])
                    refused = result.response.status in REFUSAL_STATUSES
                finally:
                    work.done(host, refused)
                done.put(result)
        finally:
            done.put(None)

    threads = [threading.Thread(target=worker, daemon=True) for _ in range(args.workers)]
    for thread in threads:
        thread.start()
    # 그릴 페이지는 받기와 함께 브라우저 스레드 하나가 그린다(Playwright 동기 API는 한 스레드에서만 쓴다).
    render_q, render_thread, rendered = queue_module.SimpleQueue(), None, set()
    fetching, rendering = len(threads), 0
    while fetching or rendering:
        try:
            result = done.get(timeout=RENDER_STALL_SECONDS)
        except queue_module.Empty:
            if fetching:
                continue
            # 받기는 모두 끝났는데 브라우저가 응답하지 않는다(시간 제한 없는 page.content 등). 무인 실행이 끝나지 않는 것보다
            # 남은 그리기를 버리는 편이 낫다. 버린 페이지는 상태를 남기지 않아 다음 실행이 다시 맡는다.
            stats["render.stalled"] += 1
            log(f"그리기 결과가 {RENDER_STALL_SECONDS}초 동안 없어 남은 그리기를 버린다")
            break
        if result is None:
            fetching -= 1
            if not fetching and render_thread is not None:
                render_q.put(None)
            continue
        if result is _RENDER_DONE:
            rendering = 0
            continue
        if result.page_id not in rendered:
            stats["time.fetch.worker_busy"] += result.seconds
            if result.needs_render and len(rendered) < MAX_RENDERS and args.render and (render_thread is None or rendering):
                if render_thread is None:
                    render_thread = threading.Thread(target=_render_worker, args=(render_q, done, fetcher, stats, log),
                                                     daemon=True)
                    render_thread.start()
                    rendering = 1
                rendered.add(result.page_id)
                render_q.put(result)
                continue
        t0 = time.monotonic()
        _persist_safely(store, result, by_id, chain_hosts, fetcher, stats, args, log, known_images)
        persist_seconds += time.monotonic() - t0
    stats["time.fetch.worker_capacity"] += (time.monotonic() - pool_started) * args.workers
    stats["fetch.host_queue_waits"] += work.waits
    stats["pages.skipped_refusing_host"] += work.dropped
    lap("fetch.http_render_and_persist")
    lap.add("fetch.persist_in_main_thread", persist_seconds)


_RENDER_DONE = object()


# 받기가 끝난 뒤 그리기 결과를 기다리는 상한. 페이지 하나의 그리기 기한(goto·글 대기·하위 요청)을 넉넉히 넘는다.
RENDER_STALL_SECONDS = 900


def _render_worker(render_q, done, fetcher, stats, log):
    try:
        _render_stream(iter(render_q.get, None), fetcher, stats, done.put, log)
    finally:
        done.put(_RENDER_DONE)


# 접근을 거부하는 호스트에 남은 페이지를 계속 보내면 거부만 쌓인다. 거부가 이만큼 이어지면 그 실행에서는 멈춘다.
REFUSAL_STATUSES = (403, 429)
HOST_REFUSAL_STREAK = 3


def _hostname(url):
    try:
        return (urllib.parse.urlsplit(url).hostname or "").lower()
    except ValueError:
        return ""


class HostQueue:
    """호스트마다 한 번에 한 페이지만 내주고, 차례(호스트 간격)가 된 호스트 중 남은 페이지가 많은 호스트부터 준다.
    작업 스레드가 다른 스레드가 쓰는 호스트의 차례를 기다리며 묶이지 않고, 페이지가 몰린 호스트를 먼저 시작해 끝이 길어지지 않는다."""

    def __init__(self, pages, next_slot, refusal_streak=None):
        self._refusal_streak = refusal_streak or HOST_REFUSAL_STREAK
        self._refused = collections.Counter()
        self.dropped = 0
        self._pages = {}
        for row in pages:
            # 호스트 간격(Fetcher._wait_turn)과 같은 키(www. 포함 호스트 이름)로 묶는다.
            self._pages.setdefault(_hostname(row[1]), collections.deque()).append(row)
        self._next_slot = next_slot
        self._seq = itertools.count()
        self._waiting = [(next_slot(h), next(self._seq), h) for h in self._pages]
        heapq.heapify(self._waiting)
        self._ready = []
        self._cond = threading.Condition()
        self.waits = 0

    def take(self):
        """(호스트, 페이지 행). 남은 페이지가 없으면 None. 내준 호스트는 done을 부를 때까지 다시 내주지 않는다."""
        with self._cond:
            while True:
                now = time.monotonic()
                while self._waiting and self._waiting[0][0] <= now:
                    _, seq, host = heapq.heappop(self._waiting)
                    heapq.heappush(self._ready, (-len(self._pages[host]), seq, host))
                if self._ready:
                    _, _, host = heapq.heappop(self._ready)
                    return host, self._pages[host].popleft()
                if not self._pages:
                    return None
                self.waits += 1
                self._cond.wait(self._waiting[0][0] - now if self._waiting else None)

    def done(self, host, refused=False):
        """refused: 그 페이지가 접근 거부(403·429)였는지. 연달아 거부한 호스트는 이번 실행에서 남은 페이지를 받지 않는다(다음 실행이 다시 맡는다)."""
        with self._cond:
            self._refused[host] = self._refused[host] + 1 if refused else 0
            if self._refused[host] >= self._refusal_streak:
                self.dropped += len(self._pages[host])
                self._pages[host].clear()
            if self._pages[host]:
                heapq.heappush(self._waiting, (self._next_slot(host), next(self._seq), host))
            else:
                del self._pages[host]
            self._cond.notify_all()


def _finish_places(store, targets, quota_skipped, config, stats):
    """이번 실행에서 맡은 장소마다 다음 상태와 시각을 남긴다. 처리를 마친 장소만 미루므로 도중에 멈추면 다음 실행이 다시 맡는다."""
    refresh = queue.refresh_of(config)
    progress = store.place_progress([t["id"] for t in targets], FACT_FIELDS)
    attempts = queue.attempts_of(store.conn, [t["id"] for t in targets])
    outcomes = []
    for t in targets:
        have, pages_left, temp_failed = progress.get(t["id"], (set(), False, False))
        missing = [f for f in wanted_facts(t.get("place_role")) + ["image"] if f not in have]
        o = queue.decide(t["id"], missing, attempts.get(t["id"], 0), refresh,
                         quota_skipped=t["id"] in quota_skipped and "opening_hours" in missing,
                         pages_left=pages_left, temp_failed=temp_failed)
        outcomes.append(o)
        stats[f"state.{o.state}"] += 1
    queue.finish(store.conn, outcomes)


FACT_FIELDS = ("opening_hours", "menu", "admission_fee")


# 판정한 연결이 이만큼 넘는데 확인이 하나도 없는 호스트는 장소 페이지를 싣지 않는 모음·스팸 사이트로 보고 받지 않는다.
JUNK_HOST_MIN_JUDGED = 20
# 판정이 많이 쌓였는데 확인이 이 비율보다 낮은 호스트(검색에 걸리는 글 모음 블로그)도 받지 않는다. 남은 후보를 모두 받아도 확인이 거의
# 나오지 않아 수집 시간만 쓴다. 관광기관·참고 사이트와 원천이 준 주소는 세지 않는다(Store.junk_hosts).
LOW_YIELD_MIN_JUDGED = 50
LOW_YIELD_RATE = 0.05
# 호스트마다 2초 간격이라 한 호스트에 몰린 페이지는 작업 스레드를 묶는다. 넘는 페이지는 다음 실행으로 미룬다.
PAGES_PER_HOST_PER_RUN = 60
# 관광기관·참고 사이트는 장소마다 상세 페이지를 두는 사이트라 상한을 넓게 두고 먼저 받는다.
TRUSTED_HOST_FACTOR = 5
_TRUSTED_KINDS = ("TOURISM", "REFERENCE")


def schedule_pages(due, junk_hosts, per_host, host_kinds=None):
    """(받을 페이지, 모음 호스트라 뺀 페이지, 호스트 상한으로 미룬 수). 관광기관·참고 사이트 호스트를 앞에 두고, 호스트를 번갈아
    늘어놓아 스레드가 한 호스트를 기다리지 않게 한다."""
    by_host, trusted, skipped, deferred = {}, set(), [], 0
    for row in due:
        host = host_of(row[1])
        if host in junk_hosts:
            skipped.append(row)
            continue
        if host_kinds is not None and host not in by_host and host_kinds.kind(row[1]) in _TRUSTED_KINDS:
            trusted.add(host)
        bucket = by_host.setdefault(host, [])
        if len(bucket) >= per_host * (TRUSTED_HOST_FACTOR if host in trusted else 1):
            deferred += 1
            continue
        bucket.append(row)
    by_host = dict(sorted(by_host.items(), key=lambda kv: kv[0] not in trusted))
    ordered = []
    while by_host:
        for host in list(by_host):
            ordered.append(by_host[host].pop(0))
            if not by_host[host]:
                del by_host[host]
    return ordered, skipped, deferred


def wanted_facts(role):
    """검색으로 채울 사실. 영업시간은 모두, 메뉴는 먹는 곳, 입장료는 관람하는 곳만 찾는다."""
    out = ["opening_hours"]
    if role in ("MEAL", "CAFE", "BAR"):
        out.append("menu")
    if role in ("SIGHT", "ACTIVITY"):
        out.append("admission_fee")
    return out


def _search(store, router, targets, host_kinds, stats, args, log, by_fields, config=None):
    """by_fields가 거짓이면 영업시간이 없는 장소에 이름+지역(·전화) 질의를, 참이면 아직 빠진 사실마다 낱말을 붙인 질의를 보낸다.
    (새 후보 페이지를 남겼는지, 한도·공급자 없음으로 검색하지 못한 장소 id)."""
    searchable = [t for t in targets if t.get("place_role") in SEARCHABLE_ROLES]
    if not router.providers:
        # 쓸 공급자가 하나도 없으면(키 없음·robots 금지) 검색이 필요한 장소를 "검색했는데 못 찾음"으로 적지 않고 미룬다.
        return False, {t["id"] for t in searchable}
    skipped = set()
    missing = store.missing_facts([t["id"] for t in searchable], ("opening_hours", "menu", "admission_fee"))
    stage = "fields" if by_fields else "base"
    linked_any = False
    for t in searchable:
        try:
            result = _search_place(store, router, t, missing, host_kinds, stats, args, log, by_fields, config, stage, skipped,
                                   searchable)
        except Exception as e:  # noqa: BLE001 - 장소 하나의 잘못된 결과(긴 주소 등)로 나머지 검색을 멈추지 않는다
            stats[f"search.{stage}.place_error"] += 1
            log(f"검색 오류(장소 {t['id']}): {str(e)[:160]}")
            continue
        if result == "stop":
            return linked_any, skipped
        linked_any |= bool(result)
    log(f"검색({stage}) {router.stats}")
    return linked_any, skipped


def _search_place(store, router, t, missing, host_kinds, stats, args, log, by_fields, config, stage, skipped, searchable):
    """장소 하나의 검색. 새 후보 페이지를 남겼으면 True, 쓸 공급자가 없어 멈춰야 하면 "stop"."""
    need = [f for f in wanted_facts(t.get("place_role")) if f in missing.get(t["id"], ())]
    if not need or (not by_fields and "opening_hours" not in need):
        return False
    if router.live_queries >= args.search_limit:
        # 한도로 못 찾은 장소는 QUOTA_WAIT로 남겨 다음 실행이 먼저 맡는다.
        skipped.add(t["id"])
        stats[f"search.{stage}.quota_skipped"] += 1
        return False
    stats[f"search.{stage}.places"] += 1
    region = _region_label(t)
    name = search_name(t)
    english = f"{t['name_en']} {config.raw.get('english_name', '')}".strip() if t.get("name_en") and config else None
    queries = (search.field_queries(name, region, t.get("country"), need[:2]) if by_fields
               else search.queries_for(name, region, t.get("phone"), english))
    kept = 0
    for query in queries:
        provider, results, status = router.search(query, fanout=args.search_fanout)
        stats[f"search.{stage}.{status}"] += 1
        if status == "NO_PROVIDER":
            log("쓸 수 있는 검색 공급자가 없어 남은 장소는 다음 실행으로 미룬다(상태는 search_provider_state)")
            skipped.update(x["id"] for x in searchable[searchable.index(t):])
            stats[f"search.{stage}.no_provider_skipped"] = len(skipped)
            return "stop"
        if status == "ERROR":
            # 모든 공급자가 일시 오류였다. 이 장소만 다음 실행으로 미루고 다음 장소를 묻는다.
            skipped.add(t["id"])
            return False
        store.mark_searched(t["id"], provider.split(",")[0], status)
        for r in results:
            url = canonical(r["url"])
            kind = host_kinds.kind(url) if url else None
            if not url or kind is None or kind in NO_FETCH_KINDS:
                continue
            store.link(t["id"], store.page_id(url, host_of(url)), kind, f"search:{r['provider']}"[:32])
            kept += 1
            if kept >= SEARCH_RESULTS_TO_FETCH:
                break
        # 공식·관광기관·참고 사이트 후보가 나왔으면 다음 질의(전화번호)는 보내지 않는다.
        if not by_fields and any(host_kinds.kind(canonical(r["url"]) or "") in ("OFFICIAL", "TOURISM", "REFERENCE")
                                 for r in results):
            break
    if kept:
        stats[f"search.{stage}.places_with_candidates"] += 1
    return kept > 0


def _region_label(t):
    """검색어에 붙일 지역: 주소의 시·구·町·村(한자 주소)이나 시·군·구(한글 주소), 없으면 좌표로 붙인 시·구, 그다음 여행지 이름.
    나라가 아니라 주소의 글자로 고른다."""
    address = (t.get("address") or "").strip()
    if re.search(r"[一-龥ぁ-んァ-ヶ]", address) and not re.search(r"[가-힣]", address):
        m = re.search(r"(?:東京都|北海道|(?:京都|大阪)府|.{2,3}県)?\s*(.{1,6}?[市区町村郡])", address)
        if m:
            return m.group(1).strip()
    if re.search(r"[가-힣]", address):
        parts = address.split()
        if len(parts) >= 2 and re.search(r"[시군구]$", parts[1]):
            return parts[1]
        if parts and re.search(r"[시도]$", parts[0]):
            return re.sub(r"(특별자치|특별|광역)?[시도]$", "", parts[0])
    hints = t.get("region_hints") or []
    return hints[0] if hints else t.get("region") or ""


def _fetch_page(fetcher, page_id, url, etag, last_modified, plan=None, chain_hosts=frozenset(), want_images=False,
                known_images=frozenset()):
    """작업 스레드 하나의 예외가 실행 전체를 멈추지 않게 실패 응답으로 돌려준다."""
    started = time.monotonic()
    try:
        result = _fetch_page_unsafe(fetcher, page_id, url, etag, last_modified, plan, chain_hosts, want_images,
                                    known_images)
    except Exception as e:  # noqa: BLE001 - 페이지 하나의 파싱·네트워크 오류
        result = PageResult(page_id, url, Response(url, url, 0, error=f"{type(e).__name__}: {e}"[:300], outcome="FAILED"))
    result.seconds = time.monotonic() - started
    return result


def _fetch_page_unsafe(fetcher, page_id, url, etag, last_modified, plan=None, chain_hosts=frozenset(), want_images=False,
                       known_images=frozenset()):
    response = fetcher.fetch(url, etag, last_modified)
    result = PageResult(page_id, url, response)
    if response.outcome != "OK" or response.not_modified:
        return result
    result.parsed = page_of(response)
    if result.parsed is None:
        return result
    if response.text and looks_script_rendered(result.parsed, len(response.text)):
        result.needs_render = True
        return result
    if plan is not None:
        result.judged = _judge(result, plan, chain_hosts)
        # 하위 페이지·사진은 확인된 장소에만 쓰므로, 아무 장소와도 확인되지 않을 페이지는 더 받지 않는다.
        if not any(status == "CONFIRMED" for *_, status in result.judged):
            return result
    # 첫 페이지에 라벨만 있고 값이 없는 경우(메뉴의 "이용안내" 링크)가 많아, 읽어 낸 사실로 빠진 것을 정한다.
    found = {c.field for c in facts.extract(result.parsed)} | ({"images"} if result.parsed.meta.get("og:image") else set())
    missing = [f for f in SUBPAGE_FACTS if f not in found]
    if missing:
        for sub in excerpt.guide_links(result.parsed, response.final_url, missing):
            sub_response = fetcher.fetch(sub)
            sub_page = page_of(sub_response) if sub_response.outcome == "OK" else None
            if sub_page is not None:
                result.subpages.append((sub, sub_response, sub_page))
    if want_images and plan is not None:
        targets = {t["id"]: t for t, _, _ in plan}
        for place_id, kind, _, _, status in result.judged:
            if status == "CONFIRMED":
                for c in _image_candidates(result, kind, targets[place_id], known_images):
                    result.image_probes[(place_id, c.url)] = images.probe(c.url, fetcher=fetcher)
    return result


def page_of(response):
    """받은 본문 → Page. HTML은 parse, PDF는 글자 층, 그 밖은 None."""
    if response.text:
        return parse(response.text)
    if response.body and (response.content_type or "").split(";")[0].strip().lower() == fetch_module.PDF_TYPE:
        return pdf.page_of(response.body)
    return None


def _judge(result, plan, chain_hosts):
    """페이지 하나와 연결된 장소마다 (장소 id, 종류, 찾은 경로, 일치 결과, 상태)."""
    response = result.response
    chain = host_of(response.final_url) in chain_hosts or host_of(result.url) in chain_hosts
    out = []
    for t, kind, by in plan:
        m = match.score(result.parsed, place_names(t), kind, t.get("phone"), t.get("address"), chain=chain,
                        region_hints=t.get("region_hints", ()))
        status = link_status(m, by, kind, chain, distinctive_name(place_names(t)))
        status, reason = subject_status(status, result.parsed, t, by)
        if reason:
            m = match.Match(m.score, f"{m.basis}+subject:{reason}")
        out.append((t["id"], kind, by, m, status))
    # 한 페이지가 서로 다른 지역 장소 여럿에 확정되면 제목 주체가 아닌 장소는 거절한다(지역 모음 페이지).
    targets = {t["id"]: t for t, _, _ in plan}
    confirmed = [(pid, place_names(targets[pid]), targets[pid].get("region")) for pid, _, by, _, status in out
                 if status == "CONFIRMED" and by.startswith(("search:", "site:"))]
    outliers = subject.shared_outliers(result.parsed.title, confirmed)
    return [(pid, kind, by, match.Match(m.score, f"{m.basis}+subject:shared_other_region"), "REJECTED") if pid in outliers
            else (pid, kind, by, m, status) for pid, kind, by, m, status in out]


def subject_status(status, page, t, by):
    """(상태, 거절 사유). 검색·사이트 목록으로 확정한 연결도 페이지 주체가 다른 대상이면 거절하고, 여러 장소를 묶은 글이면 사실을
    쓰지 않는 후보로 둔다. 원천이 준 주소·공식 사이트 링크는 장소 자체 주소라 보지 않는다."""
    if status != "CONFIRMED" or not by.startswith(("search:", "site:")):
        return status, None
    verdict, why = subject.check(page, t, place_names(t))
    if verdict == "OK":
        return status, None
    return ("CANDIDATE" if verdict == "MULTI" else "REJECTED"), why


def _own_pages(result, kind):
    """확인된 장소의 사실을 읽을 페이지: 공식·관광기관은 첫 페이지와 하위 페이지, 안내·참고 사이트는 같은 가게 경로 아래만."""
    pages = [(result.response.final_url, result.parsed)] + [(u, p) for u, _, p in result.subpages]
    if kind in ("OFFICIAL", "TOURISM"):
        return pages
    # 안내·참고 사이트의 하위 링크는 다른 가게 페이지인 경우가 많아, 같은 가게 경로(/strJ…/food/) 아래만 이 장소 페이지로 본다.
    return [(u, p) for u, p in pages if under_path(result.response.final_url, u)]


def _image_candidates(result, kind, t, known_images):
    """확인할 사진 후보. 최근에 확인한 사진(known_images)은 다시 받지 않는다."""
    seen, out = set(), []
    for url, parsed in _own_pages(result, kind):
        for c in images.from_page(parsed, url, kind, place_names(t))[:IMAGES_PER_PAGE]:
            if c.url not in seen and (t["id"], c.url) not in known_images:
                seen.add(c.url)
                out.append(c)
    return out


def _render_stream(items, fetcher, stats, emit, log=print):
    """items에서 오는 페이지를 차례로 그려 emit으로 넘긴다. 그리지 못해도(브라우저 없음·실행 시간 초과) 실행을 멈추지 않고, 그 페이지는
    처음 받은 내용으로 넘겨 저장하고 그리기 재시도로 남긴다."""
    items = iter(items)
    try:
        _render_pages(items, fetcher, stats, emit)
    except Exception as e:  # noqa: BLE001 - 브라우저 실행 실패는 렌더링만 건너뛴다
        log(f"렌더링을 건너뛴다({type(e).__name__}: {str(e)[:120]})")
        stats["render.browser_unavailable"] += 1
        for result in items:
            result.response.error = result.response.error or "render: browser unavailable"
            emit(result)


def _render_pages(items, fetcher, stats, emit):
    try:
        from playwright.sync_api import sync_playwright
    except ImportError:
        for result in items:
            emit(result)
        return
    global _RENDER_FETCHER
    _RENDER_FETCHER = fetcher
    launch_started = time.monotonic()
    with sync_playwright() as p:
        # Chrome이 스스로 이름을 풀지 못하게 막는다. 모든 HTTP 요청은 route가 공인 주소 고정 연결로 대신 받으므로 그대로 동작하고,
        # route를 지나지 않는 연결(WebSocket·미리 연결·WebRTC)은 사설망에 닿지 못한다.
        browser = p.chromium.launch(channel="chrome", headless=True,
                                    args=["--host-resolver-rules=MAP * ~NOTFOUND",
                                          "--force-webrtc-ip-handling-policy=disable_non_proxied_udp"])
        # 서비스 워커를 거친 요청은 route를 지나지 않는다.
        context = browser.new_context(service_workers="block")
        context.route_web_socket("**/*", lambda ws: ws.close())
        # 그리는 동안 페이지가 부르는 하위 요청도 공인 주소·robots.txt를 확인하고, 리다이렉트는 직접 받아 대상 주소를 다시 확인한다.
        # page.route는 window.open 팝업의 요청을 거치지 않아 컨텍스트에 건다.
        context.route("**/*", _public_only)
        page = context.new_page()
        stats["render.launches"] += 1
        stats["time.render.launch"] += time.monotonic() - launch_started
        try:
            for result in items:
                _render_one(page, result, fetcher, stats)
                emit(result)
        finally:
            browser.close()


def _render_one(page, result, fetcher, stats):
    started = time.monotonic()
    host = _hostname(result.response.final_url)
    try:
        if not fetcher.allowed(result.response.final_url):
            result.response.error = "render: robots.txt"
            return
        if fetcher.next_slot(host) - time.monotonic() > fetch_module.MAX_INLINE_WAIT_SECONDS:
            # 접근을 거부해 요청을 늦춘 호스트는 이번에 그리지 않고 다음 그리기 재시도로 넘긴다.
            result.response.error = "render: host backing off"
            stats["render.host_backing_off"] += 1
            return
        fetcher._wait_turn(host)
        # route 처리기가 하위 요청을 받는 동안에는 goto 시간 제한이 돌지 않아, 페이지마다 하위 요청 기한을 따로 둔다.
        _RENDER_DEADLINE[0] = time.monotonic() + RENDER_PAGE_BUDGET_SECONDS
        # 분석·광고 스크립트가 계속 요청을 보내 networkidle까지 기다리면 시간 제한을 채우는 페이지가 많다. 본문이 그려지면 읽는다.
        page.goto(result.response.final_url, wait_until="domcontentloaded", timeout=RENDER_GOTO_MS)
        try:
            page.wait_for_function(f"() => document.body && document.body.innerText.length >= {RENDER_TEXT_CHARS}",
                                   timeout=RENDER_TEXT_WAIT_MS)
            page.wait_for_timeout(RENDER_SETTLE_MS)
        except Exception:  # noqa: BLE001 - 글이 적은 페이지도 그때까지 그린 내용으로 읽는다
            stats["render.short_text"] += 1
        result.parsed = parse(page.content())
        result.rendered = True
        stats["render.ok"] += 1
    except Exception as e:  # noqa: BLE001 - 그리지 못한 페이지는 처음 받은 내용으로 둔다
        result.response.error = f"render: {str(e)[:120]}"
        stats[f"render.{'timeout' if 'Timeout' in type(e).__name__ else 'error'}"] += 1
    finally:
        _RENDER_DEADLINE[0] = float("inf")
        seconds = time.monotonic() - started
        stats["time.render.pages"] += seconds
        stats["render.max_seconds"] = max(stats["render.max_seconds"], round(seconds, 1))


_HOP_HEADERS = {"host", "content-length", "transfer-encoding", "connection"}
# 그린 결과에서 읽는 것은 글뿐이라 문서·스크립트·데이터 요청만 받는다. 그림·글꼴·영상·스타일까지 받으면 페이지마다 수십 번 공인 주소
# 확인·연결을 한다.
_RENDER_KEEP_TYPES = {"document", "script", "xhr", "fetch"}
_RENDER_DEADLINE = [float("inf")]
# 광고·접속 분석 요청은 본문을 그리지 않는데, route가 하위 요청을 한 줄로 대신 받아 이들이 그리기를 늦춘다.
_TRACKER_HOSTS = ("googletagmanager.com", "google-analytics.com", "doubleclick.net", "googlesyndication.com",
                  "googleadservices.com", "adservice.google.com", "connect.facebook.net", "clarity.ms", "hotjar.com",
                  "criteo.com", "criteo.net", "analytics.tiktok.com", "ads-twitter.com", "wcs.naver.net",
                  "t1.daumcdn.net/kas", "yjtag.jp", "ad.ad-stir.com", "amazon-adsystem.com")


def _is_tracker(url):
    lowered = url.lower()
    host = host_of(url)
    return any(host == t or host.endswith("." + t) or (("/" in t) and t in lowered) for t in _TRACKER_HOSTS)
_RENDER_OPENER = None
_RENDER_FETCHER = None


def _public_only(route):
    """브라우저 요청을 수집기의 IP 고정 연결로 대신 받아 돌려준다. 리다이렉트는 3xx로만 넘겨 새 주소도 이 경로로 다시 확인한다."""
    global _RENDER_OPENER
    if _RENDER_OPENER is None:
        _RENDER_OPENER = pinned_opener(_NoRedirect())
    req = route.request
    remaining = _RENDER_DEADLINE[0] - time.monotonic()
    if getattr(req, "resource_type", None) not in _RENDER_KEEP_TYPES or _is_tracker(req.url) or remaining <= 0:
        route.abort()
        return
    if _RENDER_FETCHER is not None and not _RENDER_FETCHER.allowed(req.url):
        route.abort()
        return
    headers = {k: v for k, v in req.headers.items() if k.lower() not in _HOP_HEADERS}
    # 받은 본문을 직접 풀어 넘긴다. br·zstd는 풀 수 없어 요청하지 않는다.
    headers = {k: v for k, v in headers.items() if k.lower() != "accept-encoding"}
    headers["Accept-Encoding"] = "gzip, deflate"
    try:
        check_public(req.url)
        request = urllib.request.Request(req.url, data=req.post_data_buffer, headers=headers, method=req.method)
        timeout = min(RENDER_SUBREQUEST_SECONDS, remaining)
        with _RENDER_OPENER.open(request, timeout=timeout) as r:
            body, outcome = read_limited(r, 3 * 1024 * 1024, time.monotonic() + timeout)
            if outcome != "OK":
                route.abort()
                return
            body = inflate(body, (r.headers.get("Content-Encoding") or "").lower(), 3 * 1024 * 1024)
            if body is None:
                route.abort()
                return
            route.fulfill(status=r.status, body=body, headers={k: v for k, v in r.headers.items()
                                                               if k.lower() not in _HOP_HEADERS | {"content-encoding"}})
    except _Redirect as redirect:
        route.fulfill(status=302, headers={"location": redirect.location}, body=b"")
    except urllib.error.HTTPError as e:
        route.fulfill(status=e.code, body=b"")
    except Exception:  # noqa: BLE001 - 사설망·이름 풀이 실패·연결 오류는 그 요청만 막는다
        route.abort()


def _persist_safely(store, result, by_id, chain_hosts, fetcher, stats, args, log, known_images=frozenset()):
    """한 페이지의 저장 오류로 실행 전체가 멈추지 않게 그 페이지만 실패로 남긴다."""
    try:
        _persist(store, result, by_id, chain_hosts, fetcher, stats, args, known_images)
    except Exception as e:  # noqa: BLE001 - 페이지 하나의 데이터 오류
        stats["page.persist_error"] += 1
        log(f"페이지 저장 실패 {result.url}: {str(e)[:160]}")
        result.response.outcome, result.response.error = "FAILED", f"persist: {str(e)[:200]}"
        try:
            store.save_fetch(result.page_id, result.response)
        except Exception:  # noqa: BLE001 - 실패 기록도 못 하면 다음 실행이 다시 받는다
            pass


def _persist(store, result, by_id, chain_hosts, fetcher, stats, args, known_images=frozenset()):
    response = result.response
    stats[f"page.{response.outcome}{'.304' if response.not_modified else ''}"] += 1
    if response.outcome != "OK" or response.not_modified or result.parsed is None:
        store.save_fetch(result.page_id, response)
        if response.outcome == "OK" and not response.not_modified and result.parsed is None:
            # 본문 글이 없는 페이지(PDF 등)는 판정할 것이 없다고 표시해야 매번 다시 받지 않는다.
            for place_id, _, _ in (result.links if result.links is not None else store.places_of_page(result.page_id)):
                store.set_link_status(place_id, result.page_id, "CANDIDATE", 0.0)
        return
    if result.needs_render and not result.rendered and args.render:
        # 그리지 못한 페이지의 스크립트 껍데기로 판정하면 이전에 그려 확인한 연결이 거절되고 사실이 거둬진다. 연결·사실은 두고 그리기만 다시 한다.
        stats["page.render_pending"] += 1
        store.save_fetch(result.page_id, response, title=result.parsed.title,
                         structured={"extractor": EXTRACTOR_VERSION}, render_pending=True)
        return
    if result.rendered:
        stats["page.rendered"] += 1
    pages = [(response.final_url, result.parsed)] + [(u, p) for u, _, p in result.subpages]
    has_facts = any(excerpt.has_facts_text(p) for _, p in pages)
    structured = {"json_ld_types": sorted({str(x.get("@type")) for x in result.parsed.json_ld if isinstance(x, dict)}),
                  "og_image": result.parsed.meta.get("og:image"), "lang": result.parsed.lang,
                  "extractor": EXTRACTOR_VERSION}
    best_excerpt = next((excerpt.excerpt(p) for _, p in pages if excerpt.has_facts_text(p)), None)
    store.save_fetch(result.page_id, response, title=result.parsed.title, text_excerpt=best_excerpt,
                     structured=structured, rendered=result.rendered, has_facts=has_facts)
    for sub_url, sub_response, _ in result.subpages:
        stats["page.subpage"] += 1
        sub_id = store.page_id(sub_url, host_of(sub_url))
        sub_parsed = next(p for u, r, p in result.subpages if u == sub_url)
        store.save_fetch(sub_id, sub_response, title=sub_parsed.title,
                         text_excerpt=excerpt.excerpt(sub_parsed) if excerpt.has_facts_text(sub_parsed) else None,
                         has_facts=excerpt.has_facts_text(sub_parsed))
    if result.judged is None:
        rows = result.links if result.links is not None else store.places_of_page(result.page_id)
        t0 = time.monotonic()
        result.judged = _judge(result, [(by_id[p], kind, by) for p, kind, by in rows if p in by_id], chain_hosts)
        stats["time.persist.match"] += time.monotonic() - t0
    for place_id, kind, by, m, status in result.judged:
        t = by_id[place_id]
        store.set_link_status(place_id, result.page_id, status, m.score)
        if "+subject:" in m.basis:
            store.mark_rejection(place_id, result.page_id, "subject:" + m.basis.split("+subject:", 1)[1], revalidate.fingerprint())
        stats[f"link.{status}"] += 1
        stats[f"link.{status}.{by.split(':')[0]}"] += 1
        if status != "CONFIRMED":
            continue
        source_kind = SOURCE_KIND.get(kind, "LISTING")
        place_claims = 0
        for url, parsed in _own_pages(result, kind):
            t0 = time.monotonic()
            claims = facts.extract(parsed, t.get("country"), t.get("place_role"),
                                   today_year=time.localtime().tm_year, category=t.get("category"))
            stats["time.persist.extract"] += time.monotonic() - t0
            if claims and url != response.final_url:
                store.link(place_id, store.page_id(url, host_of(url)), kind, "link", m.score, "CONFIRMED")
            store.replace_rule_claims(place_id, claims, source_kind, url)
            place_claims += len(claims)
            for c in claims:
                stats[f"claim.{c.field}.{c.method}"] += 1
        if place_claims:
            stats["places_with_claims"] += 1
        if args.images:
            for c in _image_candidates(result, kind, t, frozenset()):
                if (place_id, c.url) in known_images:
                    store.update_image_meta(place_id, c)
                    stats["image.recent_skipped"] += 1
                    continue
                probed = result.image_probes.get((place_id, c.url))
                if probed is None:
                    t0 = time.monotonic()
                    probed = images.probe(c.url, fetcher=fetcher)
                    stats["time.persist.image_probe"] += time.monotonic() - t0
                status_, content_type, w, h, size, _ = probed
                stats["image.probes"] += 1
                c.width, c.height = w or c.width, h or c.height
                store.add_image(place_id, c, status_, content_type, size)
                stats[f"image.{c.source}.{c.usage}.{status_}"] += 1


DISTINCTIVE_NAME_CHARS = 5


def under_path(base_url, url):
    """url이 첫 페이지와 같은 가게 경로 아래인지. 폴더 주소(/strJ1/)는 그 폴더 아래, 파일 주소(/kr/a-shop.html)는 같은 이름
    아래(/kr/a-shop/…)만 본다. 사이트 첫 화면(/)의 하위 링크는 다른 가게일 수 있어 첫 페이지 자신만 True다."""
    if url == base_url:
        return True
    base, other = urllib.parse.urlsplit(base_url), urllib.parse.urlsplit(url)
    path = base.path or "/"
    prefix = path if path.endswith("/") else path.rsplit(".", 1)[0] + "/"
    return base.hostname == other.hostname and prefix != "/" and other.path.startswith(prefix)


def link_status(m, by, kind, chain, distinctive=False):
    """검색·사이트 목록으로 찾은 페이지는 이름이 제목에 있는 것만으로 확정하지 않는다. 같은 이름의 다른 지점·다른 지역 가게가 흔해서,
    주소(도로명·동·町名)·전화·우편번호가 본문에 맞거나, 장소 고유 사이트·관광기관이면 시·구 이름이라도 맞아야 한다."""
    if by.startswith(("search:", "site:")):
        identified = any(k in m.basis for k in ("+phone", "+postal", "+address"))
        # 사이트 목록은 이미 같은 시·구 목록에서 이름을 맞춘 것이라 시·구 이름이 맞으면 위치 근거가 된다.
        located = (kind in ("OFFICIAL", "TOURISM") or by.startswith("site:")) and "+region" in m.basis
        # 장소 고유 사이트·관광기관 페이지 제목에 흔치 않은 긴 이름이 있으면 다른 지역 같은 이름일 가능성이 낮다.
        own_page = kind in ("OFFICIAL", "TOURISM") and m.basis.startswith("name_heading") and distinctive
        return "CONFIRMED" if m.confirmed and not chain and (identified or located or own_page) else "REJECTED"
    if m.confirmed or (by in TRUSTED_DISCOVERY and not chain and m.score >= 0.4):
        return "CONFIRMED"
    return "REJECTED" if chain else "CANDIDATE"


def distinctive_name(names):
    """괄호 설명을 뗀 이름 키가 DISTINCTIVE_NAME_CHARS 글자 이상이면 True(展望台·なぎさ 같은 흔한 이름은 아니다)."""
    return any(len(bare_key(n)) >= DISTINCTIVE_NAME_CHARS for n in names[:1])


COMMONS_CACHE = "commons_geo"


def _refresh_images(store, targets, fetcher, stats):
    """이번 증분 대상의 대표·상세 사진만 제한적으로 재확인한다. 일시적인 네트워크 장애는 만료 근거가 아니다."""
    ids = [t["id"] for t in targets]
    # 대표 URL만 있었던 이전 데이터도 같은 검증 주기에 넣는다. 출처가 없는 URL은 재사용 후보로 승격하지 않는다.
    store.conn.execute("""
        INSERT INTO place_images(place_id,url,source,usage,license,credit,page_url,match_basis,status)
        SELECT id,image_url,'legacy','CANDIDATE',left(image_license,64),image_credit,image_source_url,
               'legacy_cover','UNCHECKED' FROM places
        WHERE id=ANY(%s) AND image_url LIKE 'https://%%' AND image_url <> ''
        ON CONFLICT(place_id,url) DO NOTHING""", (ids,))
    rows = store.conn.execute("""
        SELECT i.id, i.url FROM place_images i JOIN places p ON p.id = i.place_id
        WHERE i.place_id = ANY(%s) AND (i.usage IN ('SERVE', 'PREVIEW') OR i.url=p.image_url)
          AND (i.checked_at IS NULL OR i.checked_at < now() - %s)
        ORDER BY (i.url IS NOT DISTINCT FROM p.image_url) DESC, i.checked_at NULLS FIRST, i.id LIMIT 20
        """, (ids, IMAGE_RECHECK)).fetchall()
    for image_id, url in rows:
        status, mime, w, h, size, error = images.probe(url, fetcher=fetcher)
        if images.transient(status, error):
            stats["image.retry"] += 1
            continue
        store.conn.execute("""
            UPDATE place_images SET status=%s, checked_at=now(), content_type=%s, width=coalesce(%s,width),
                height=coalesce(%s,height), bytes=coalesce(%s,bytes)
            WHERE id=%s AND url=%s""", (status, (mime or "")[:60], w, h,
                                        size if size and size < 2**31 else None, image_id, url))
        stats["image.rechecked." + status] += 1
    counts = store.conn.execute("""
        SELECT p.id, count(i.id) FILTER (WHERE i.status='OK' AND i.usage='SERVE'
                       AND i.url IS DISTINCT FROM p.image_url),
               bool_or(i.url=p.image_url AND i.status <> 'OK')
        FROM places p LEFT JOIN place_images i ON i.place_id=p.id
        WHERE p.id=ANY(%s) GROUP BY p.id""", (ids,)).fetchall()
    by_id = {t["id"]: t for t in targets}
    for pid, extra, bad in counts:
        t = by_id[pid]
        if bad:
            t["image_url"] = None
        t["photo_count"] = extra + int(bool(t.get("image_url")))


def _save_photo(store, pid, c, fetcher, stats):
    status, mime, w, h, size, error = images.probe(c.url, fetcher=fetcher)
    if images.transient(status, error):
        stats["image.retry"] += 1
        return False
    c.width, c.height = w, h
    store.add_image(pid, c, status, mime, size)
    return status == "OK" and c.usage == "SERVE"


def _commons(store, targets, stats, fetcher):
    # 대표 누락을 먼저 찾고 추가 사진은 청크당 최대 열 곳만 조회한다.
    supplements = 0
    attempts = 0
    for t in sorted(targets, key=lambda t: t.get("photo_count", 0)):
        count = t.get("photo_count", 0)
        if count >= 3 or (count and supplements >= 10):
            continue
        if t.get("place_role") in ("MEAL", "CAFE", "BAR", "LODGING", "TRANSIT") and not t.get("wikidata_id"):
            continue
        # 사진을 못 찾은 장소를 실행마다 다시 묻지 않는다. 검색 결과와 같은 기간(SEARCH_AGAIN_AFTER) 동안 답을 쓴다.
        qid = t.get("wikidata_id")
        key = f"place:{t['id']}:{qid or 'geo'}:{bare_key(t['name'])[:80]}"
        if store.cached_search(COMMONS_CACHE, key):
            stats["image.commons.cached"] += 1
            continue
        if attempts >= 40:
            break
        attempts += 1
        supplements += int(count > 0)
        try:
            found = images.commons_depicts(qid, place_names(t)) if qid else images.commons_nearby(
                float(t["latitude"]), float(t["longitude"]), place_names(t))
        except Exception:  # noqa: BLE001 - 공용 API 오류는 다음 실행이 다시 묻는다
            stats["image.commons.error"] += 1
            if stats["image.commons.error"] >= 3:
                break
            time.sleep(1)
            continue
        seen = {images.photo_key(t["image_url"])} if t.get("image_url") else set()
        if found:
            seen.update(images.photo_key(url) for url, in store.conn.execute(
                "SELECT url FROM place_images WHERE place_id=%s AND status='OK'", (t["id"],)).fetchall())
        retries = stats["image.retry"]
        for c in found:
            photo = images.photo_key(c.url)
            if photo in seen or count >= 5 or c.usage != "SERVE":
                continue
            seen.add(photo)
            if _save_photo(store, t["id"], c, fetcher, stats):
                count += 1
                stats["image.commons.SERVE"] += 1
        t["photo_count"] = count
        if retries == stats["image.retry"]:
            store.save_search(COMMONS_CACHE, key, [c.url for c in found], "OK" if found else "EMPTY")
        if found:
            stats["image.commons.places"] += 1
        time.sleep(0.5)


def _wikipedia_images(store, targets, config, stats, fetcher):
    """Wikidata 항목은 있는데 사진이 없는 장소에 현지어 위키백과 문서의 자유 라이선스 대표 그림을 붙인다."""
    lang = config.languages[0].split("-")[0] if config and config.languages else None
    wanted = [t for t in targets if t.get("wikidata_id") and not t.get("image_url") and not t.get("photo_count")][:50]
    if not lang or not wanted:
        return
    try:
        found = images.wikipedia_lead_images(discover.wikipedia_titles(wanted, lang), lang)
    except Exception:  # noqa: BLE001 - 위키 API 오류는 다음 실행이 다시 묻는다
        stats["image.wikipedia.error"] += 1
        return
    for place_id, c in found.items():
        _save_photo(store, place_id, c, fetcher, stats)
    stats["image.wikipedia.places"] += len(found)


def _naver_local(store, targets, found, api, country, stats):
    """찾은 주소도 이어 둔 페이지도 없는 장소를 NAVER API HUB 지역 검색으로 찾는다. [(place_id, 홈페이지, "naver_local")]."""
    have = {p for p, *_ in found} | {r[0] for r in store.conn.execute(
        "SELECT DISTINCT place_id FROM place_web_sources WHERE place_id = ANY(%s) AND status <> 'REJECTED'",
        ([t["id"] for t in targets],)).fetchall()}
    call = naver.HubCall(store, "naver_local", country, api.get("daily_limit", 0), CallBudget(), pinned_opener())
    out = []
    for t in [t for t in targets if t["id"] not in have][:api.get("per_chunk", 1000)]:
        q = naver.query(t["name"], _region_label(t))
        items, status = call.get("local", {"query": q, "display": 5}, q)
        stats[f"naver_local.{status}"] += 1
        if call.stopped and items is None:
            break
        hit = naver.local_match(t, items)
        if hit:
            stats["naver_local.matched"] += 1
            if hit[0]:
                out.append((t["id"], hit[0], "naver_local"))
                stats["naver_local.website"] += 1
    return out


def _naver_images(store, targets, api, country, stats, fetcher):
    """확인된 공식 페이지가 있고 사진이 없는 장소에 그 사이트의 그림을 NAVER API HUB 이미지 검색으로 찾는다."""
    rows = store.conn.execute("""
        SELECT s.place_id, array_agg(w.host), array_agg(coalesce(w.final_url, w.url))
        FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id
        WHERE s.place_id = ANY(%s) AND s.status = 'CONFIRMED' AND s.kind = 'OFFICIAL'
          AND NOT EXISTS (SELECT 1 FROM place_images i WHERE i.place_id = s.place_id AND i.status = 'OK')
        GROUP BY 1""", ([t["id"] for t in targets if not t.get("image_url")],)).fetchall()
    by_id = {t["id"]: t for t in targets}
    call = naver.HubCall(store, "naver_image", country, api.get("daily_limit", 0), CallBudget(), pinned_opener())
    for place_id, hosts, pages in rows[:api.get("per_chunk", 500)]:
        q = naver.query(by_id[place_id]["name"], _region_label(by_id[place_id]))
        items, status = call.get("image", {"query": q, "display": naver.IMAGE_RESULTS, "filter": "large"}, q)
        stats[f"naver_image.{status}"] += 1
        if call.stopped and items is None:
            break
        for c in naver.image_candidates(items, {h.removeprefix("www."): page for h, page in zip(hosts, pages)}):
            status_, content_type, w, h, size, _ = images.probe(c.url, fetcher=fetcher)
            c.width, c.height = w or c.width, h or c.height
            store.add_image(place_id, c, status_, content_type, size)
            stats[f"naver_image.{status_}"] += 1


# 못 찾은 장소를 다시 묻는 간격. 가게 등록은 자주 바뀌지 않는다.
PHONE_LOOKUP_AGAIN = timedelta(days=90)
KAKAO_LOCAL_INTERVAL_SECONDS = 0.1


def _kakao_local(store, targets, by_id, stats, budget, log, daily_limit):
    """전화번호가 없는 국내 장소를 카카오 로컬 검색으로 찾아 공개정보 전화 사실로 남긴다. 키가 없으면 건너뛴다."""
    key = os.environ.get("KAKAO_REST_API_KEY")
    if not key:
        log("KAKAO_REST_API_KEY가 없어 카카오 로컬 검색을 건너뛴다")
        return
    opener = pinned_opener()

    def fetch(url):
        request = urllib.request.Request(url, headers={"Authorization": "KakaoAK " + key, "User-Agent": search.USER_AGENT})
        with opener.open(request, timeout=20) as r:
            return json.loads(r.read(1024 * 1024))

    due = store.phone_lookup_due([t["id"] for t in targets if not t.get("phone")], PHONE_LOOKUP_AGAIN)
    shared = CallBudget()
    for t in [t for t in targets if t["id"] in due][:budget]:
        if not store.provider_usable("kakao_local", daily_limit, f"{t.get('country')}:kakao_local", "Asia/Seoul") \
                or not shared.take("kakao_local"):
            log("카카오 로컬 검색 오늘 상한(이 나라 몫 또는 같은 키 전체 한도)에 닿아 멈춘다")
            stats["kakao_local.budget_exhausted"] += 1
            break
        time.sleep(KAKAO_LOCAL_INTERVAL_SECONDS)
        try:
            hit = discover.kakao_local(t, fetch)
            status = "OK" if hit else "EMPTY"
        except urllib.error.HTTPError as e:
            hit, status = None, "QUOTA" if e.code == 429 else "BLOCKED" if e.code in (401, 403) else "ERROR"
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError, ValueError, http.client.HTTPException,
                UnknownHost, BlockedHost):
            hit, status = None, "ERROR"
        store.record_provider("kakao_local", status, search.BLOCK_COOLDOWN_HOURS, f"{t.get('country')}:kakao_local", "Asia/Seoul")
        if status in ("OK", "EMPTY"):
            store.mark_phone_lookup(t["id"])
        stats[f"kakao_local.{status}"] += 1
        if status in ("BLOCKED", "QUOTA"):
            break
        if hit and hit[0]:
            store.add_claims(t["id"], [facts.Claim("phone", {"number": hit[0]}, "dataset", "kakao local")],
                             "REFERENCE", f"kakao:place/{hit[1]}")
            by_id[t["id"]]["phone"] = hit[0]
            stats["kakao_local.phone"] += 1


def lookup_phones(store, country, budget, log=print, daily_limit=0):
    """전화번호가 없고 PHONE_LOOKUP_AGAIN 안에 묻지 않은 장소를 우선순위 순으로 budget곳 공개 API에 묻는다(수집 주기 phones 작업)."""
    stats = Counter()
    ids = [r[0] for r in store.conn.execute("""
        SELECT p.id FROM places p LEFT JOIN place_web_status w ON w.place_id = p.id
        WHERE p.active AND p.merged_into_id IS NULL AND p.country = %s AND p.phone IS NULL
          AND coalesce(p.place_role, '') = ANY(%s) AND (w.phone_lookup_at IS NULL OR w.phone_lookup_at < now() - %s)
        ORDER BY EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id) DESC,
                 coalesce(p.wikidata_sitelinks, 0) DESC, p.id
        LIMIT %s""", (country, list(SEARCHABLE_ROLES), PHONE_LOOKUP_AGAIN, budget)).fetchall()]
    targets = targets_by_ids(store.conn, ids)
    _kakao_local(store, targets, {t["id"]: t for t in targets}, stats, budget, log, daily_limit)
    stats["targets"] = len(targets)
    return dict(stats)


def wikivoyage_claims(hours_text, price, lastedit, country, today_year):
    """위키보야주 목록 줄의 영업시간·요금 글을 사실로. 마지막 편집이 오래됐으면 stale을 단다."""
    out = []
    days = hours.parse(hours_text) if hours_text else None
    if days and any(days.values()):
        out.append(facts.Claim("opening_hours", {"days": days, "seasonal": bool(facts._SEASONAL.search(hours_text))},
                               "dataset", f"hours={hours_text}"[:facts.MAX_EVIDENCE]))
    fee = facts.listing_fee(price, country) if price else None
    if fee:
        out.append(facts.Claim("admission_fee", fee, "dataset", f"price={price}"[:facts.MAX_EVIDENCE]))
    year = int(lastedit[:4]) if lastedit and lastedit[:4].isdigit() else None
    if year and year < today_year - facts.STALE_AFTER_YEARS + 1:
        for c in out:
            c.value["stale"] = True
    return out


def osm_claims(hours, phone, check_date, today_year):
    """OSM 태그의 사실. 확인 날짜가 오래된 영업시간은 stale을 달아 생성기가 쓰지 않게 한다."""
    out = []
    value = facts.osm_hours(hours)
    if value:
        year = int(check_date[:4]) if check_date and check_date[:4].isdigit() else None
        if year and year < today_year - facts.STALE_AFTER_YEARS + 1:
            value["stale"] = True
        out.append(facts.Claim("opening_hours", value, "dataset", f"opening_hours={hours}"[:facts.MAX_EVIDENCE]))
    number = (phone or "").split(";")[0].strip()
    if number:
        out.append(facts.Claim("phone", {"number": number}, "dataset", "phone"))
    return out


def _duckdb():
    import duckdb
    return duckdb.connect(config={"memory_limit": "2GB", "threads": 2})


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dsn", default=os.environ.get("WEB_DSN"), required=False)
    parser.add_argument("--country", required=True)
    parser.add_argument("--roles", default=",".join(SEARCHABLE_ROLES))
    parser.add_argument("--regions")
    parser.add_argument("--ids", help="장소 id 목록 파일(공백·줄 구분)")
    parser.add_argument("--limit", type=int, default=200)
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--order", choices=["sample", "priority"], default="sample",
                        help="sample: 역할·지역별 표본(측정), priority: 운영 순서(일정 참조·최근 후보·유명도·새 장소)")
    parser.add_argument("--queue", action="store_true",
                        help="증분 수집: 다음 시각이 지난 장소를 우선순위대로 --limit곳 맡는다(place_web_status)")
    parser.add_argument("--overture")
    parser.add_argument("--fsq")
    parser.add_argument("--osm")
    parser.add_argument("--wikivoyage", help="쉼표로 나눈 목록 Parquet")
    parser.add_argument("--search", action="store_true")
    parser.add_argument("--search-limit", type=int, default=300, help="이번 실행에서 공급자에 실제로 보낼 질의 수 상한")
    parser.add_argument("--search-fanout", type=int, default=2, help="질의마다 결과를 합칠 공급자 수")
    parser.add_argument("--search-interval", type=float,
                        help="모든 공급처 요청 간격(초). 없으면 공급처마다 정한 간격을 쓴다")
    parser.add_argument("--discover-only", action="store_true",
                        help="원천 스냅샷·OSM·Wikidata 대조로 사실과 주소만 남기고 검색·페이지 받기는 하지 않는다")
    parser.add_argument("--kakao-local", type=int, default=0,
                        help="전화번호 없는 국내 장소를 카카오 로컬 검색으로 찾을 최대 건수(KAKAO_REST_API_KEY)")
    parser.add_argument("--geonames", help="GeoNames 나라 덤프(JP.txt). 주소에 시·구가 없는 장소에 좌표로 시·구 이름을 붙인다")
    parser.add_argument("--images", action="store_true")
    parser.add_argument("--render", action="store_true")
    parser.add_argument("--workers", type=int, default=6)
    parser.add_argument("--out")
    parser.add_argument("--reviewed-facts-only", action="store_true",
                        help="이미 검증된 관측과 대표 장소의 연결만 확인. 외부 요청 없음")
    parser.add_argument("--apply-reviewed-facts", action="store_true",
                        help="검증된 장소 사실을 반영. --reviewed-facts-only 필요")
    args = parser.parse_args()
    args.roles = tuple(args.roles.split(","))
    from .store import Store
    store = Store.connect(args.dsn)
    if args.apply_reviewed_facts and not args.reviewed_facts_only:
        parser.error("--apply-reviewed-facts requires --reviewed-facts-only")
    if args.reviewed_facts_only:
        from . import reviewed
        summary = reviewed.run(store, countries.get(args.country).code, args.apply_reviewed_facts)
    else:
        summary = run(args, store)
    text = json.dumps(summary, ensure_ascii=False, indent=1)
    print(text)
    if args.out:
        os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
        with open(args.out, "w", encoding="utf-8") as f:
            f.write(text)


if __name__ == "__main__":
    main()
