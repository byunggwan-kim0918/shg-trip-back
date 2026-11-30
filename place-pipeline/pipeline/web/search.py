"""
알려진 주소가 없거나 사실이 빠진 장소의 페이지 후보를 검색으로 찾는다. 공급자 하나에 기대지 않고, 상태를 DB(search_provider_state)에
남겨 막힌 공급자는 쉬게 하고 다음 공급자로 넘어간다. 쉬는 시간이 지나면 다음 질의가 시험 질의가 되어 결과가 오면 다시 쓴다.

  kakao_web   카카오 검색 API(웹문서)                       KAKAO_REST_API_KEY가 있을 때만
  kakao_blog  카카오 검색 API(블로그)                       같은 키, 네이버·티스토리 블로그 글
  naver_api   네이버 검색 API(웹문서)                       NAVER_SEARCH_CLIENT_ID·NAVER_SEARCH_CLIENT_SECRET(검색 권한을 켠 앱)
  google_cse  Google Programmable Search JSON API          GOOGLE_CSE_KEY·GOOGLE_CSE_CX가 있을 때만
  brave_api   Brave Search API                             BRAVE_SEARCH_KEY가 있을 때만
  ddg         DuckDuckGo HTML판 결과 페이지                 키 없음, robots.txt가 허용하는 유일한 결과 페이지. 결과 링크는 /l/?uddg= 리다이렉트다
결과 페이지 공급자는 검색 주소를 robots.txt가 허용할 때만 쓴다. 네이버·다음·Bing·Yahoo! JAPAN·Google·Seznam 결과 페이지는 금지라
두지 않는다. 사람 확인·차단은 넘기지 않고 그 공급자를 쉬게 한다.
정직한 User-Agent와 공급자별 간격·일일 상한을 지키고, 결과는 web_search_results에 남겨 같은 질의를 다시 보내지 않는다.
"""
from __future__ import annotations

import html
import json
import os
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from .. import countries
from ..wikidata import USER_AGENT
from .budget import CallBudget
from .fetch import pinned_opener

PROVIDER_INTERVAL_SECONDS = 20.0
MAX_RESULTS = 8
# 차단 응답이 이만큼 이어지면 그 실행에서는 그 공급자에 더 묻지 않는다. 막힌 뒤에도 계속 부르면 더 오래 막힌다.
MAX_CONSECUTIVE_BLOCKS = 3
# 막힌 공급자를 쉬게 하는 시간(시간 단위, 연속으로 막힐수록 두 배).
BLOCK_COOLDOWN_HOURS = 6
_TAG = re.compile(r"<[^>]+>")
_DDG_RESULT = re.compile(r'<a[^>]+class="result__a"[^>]+href="([^"]+)"[^>]*>(.*?)</a>(.*?)(?=<a[^>]+class="result__a"|$)', re.S)
_DDG_SNIPPET = re.compile(r'class="result__snippet"[^>]*>(.*?)</a>', re.S)
# 검색 엔진·지도 자체 페이지와 동영상은 장소 정보 페이지가 아니다.
_NOT_RESULT = re.compile(r"(?:^|\.)(?:youtube\.com|youtu\.be|google\.[a-z.]+|bing\.com|duckduckgo\.com|yahoo\.co\.jp|"
                         r"microsoft\.com|melon\.com)$", re.I)


class Provider:
    name = ""
    base = ""
    interval = PROVIDER_INTERVAL_SECONDS
    daily_limit = 2000
    # 하루 쿼터가 있는 공식 API. 429를 받으면 그날 쿼터가 끝난 것이다.
    quota_api = False

    def __init__(self, opener=None, interval=None):
        self._opener = opener or pinned_opener()
        self._interval = self.interval if interval is None else interval
        self._lock = threading.Lock()
        self._next = 0.0
        self.stats = {"queries": 0, "errors": 0, "empty": 0, "blocked": 0}
        self._blocks = 0

    def available(self):
        return True

    @property
    def tripped(self):
        return self._blocks >= MAX_CONSECUTIVE_BLOCKS

    def search(self, query):
        """[{url, title}]과 상태(OK·EMPTY·BLOCKED·AUTH_REQUIRED·ERROR·SKIPPED)."""
        if self.tripped:
            return [], "SKIPPED"
        results, status = self._search(query)
        self._blocks = self._blocks + 1 if status in ("BLOCKED", "AUTH_REQUIRED", "QUOTA") else 0
        if status in ("BLOCKED", "AUTH_REQUIRED", "QUOTA"):
            self.stats["blocked"] += 1
        return results, status

    def _search(self, query):
        with self._lock:
            wait = self._next - time.monotonic()
            if wait > 0:
                time.sleep(wait)
            self._next = time.monotonic() + self._interval
        self.stats["queries"] += 1
        try:
            with self._opener.open(self.request(query), timeout=20) as r:
                body = r.read(4 * 1024 * 1024).decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            self.stats["errors"] += 1
            # 공식 API의 429는 하루 쿼터 소진이라 그날은 다시 묻지 않는다(결과 페이지의 429는 일시 차단).
            if e.code == 429 and self.quota_api:
                return [], "QUOTA"
            if e.code == 401 and self.quota_api:
                return [], "AUTH_REQUIRED"
            return [], "BLOCKED" if e.code in (403, 429) else "ERROR"
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError, ValueError):
            self.stats["errors"] += 1
            return [], "ERROR"
        # 정상 결과 페이지도 스크립트에 captcha 같은 낱말을 담아, 결과를 읽지 못했을 때만 차단 안내로 본다.
        results = self.parse(body)
        if results:
            return results, "OK"
        blocked = self.blocked(body)
        if blocked:
            return [], blocked
        self.stats["empty"] += 1
        return [], "EMPTY"

    def request(self, query):
        return urllib.request.Request(self.base + urllib.parse.quote(query), headers={
            "User-Agent": USER_AGENT, "Accept-Language": "ja,ko;q=0.9,en;q=0.5"})

    def blocked(self, body):
        return "BLOCKED" if re.search(r"captcha|unusual traffic|/sorry/", body, re.I) else None

    def parse(self, body):
        raise NotImplementedError





class GoogleCse(Provider):
    """Google 공식 검색 API. 키·검색엔진 id가 환경변수에 있을 때만 쓴다(무료 몫 하루 100건)."""

    name = "google_cse"
    interval = 1.0
    daily_limit = 100
    quota_api = True

    def available(self):
        return bool(os.environ.get("GOOGLE_CSE_KEY") and os.environ.get("GOOGLE_CSE_CX"))

    def request(self, query):
        params = {"key": os.environ.get("GOOGLE_CSE_KEY", ""), "cx": os.environ.get("GOOGLE_CSE_CX", ""), "q": query,
                  "num": MAX_RESULTS}
        return urllib.request.Request("https://www.googleapis.com/customsearch/v1?" + urllib.parse.urlencode(params),
                                      headers={"User-Agent": USER_AGENT})

    def blocked(self, body):
        return None

    def parse(self, body):
        try:
            items = json.loads(body).get("items", [])
        except ValueError:
            return []
        return [{"url": i["link"], "title": i.get("title", "")} for i in items if i.get("link")][:MAX_RESULTS]


class BraveApi(Provider):
    """Brave Search API. 키가 환경변수에 있을 때만 쓴다."""

    name = "brave_api"
    interval = 1.1
    daily_limit = 60
    quota_api = True

    def available(self):
        return bool(os.environ.get("BRAVE_SEARCH_KEY"))

    def request(self, query):
        return urllib.request.Request("https://api.search.brave.com/res/v1/web/search?"
                                      + urllib.parse.urlencode({"q": query, "count": MAX_RESULTS}),
                                      headers={"User-Agent": USER_AGENT, "Accept": "application/json",
                                               "X-Subscription-Token": os.environ.get("BRAVE_SEARCH_KEY", "")})

    def blocked(self, body):
        return None

    def parse(self, body):
        try:
            items = json.loads(body).get("web", {}).get("results", [])
        except ValueError:
            return []
        return [{"url": i["url"], "title": i.get("title", "")} for i in items if i.get("url")][:MAX_RESULTS]


class NaverApi(Provider):
    """네이버 검색 API(웹문서). 앱에 검색 권한이 켜져 있어야 한다."""

    name = "naver_api"
    interval = 0.2
    daily_limit = 20000
    quota_api = True

    def available(self):
        return bool(os.environ.get("NAVER_SEARCH_CLIENT_ID") and os.environ.get("NAVER_SEARCH_CLIENT_SECRET"))

    def request(self, query):
        return urllib.request.Request("https://openapi.naver.com/v1/search/webkr.json?"
                                      + urllib.parse.urlencode({"query": query, "display": MAX_RESULTS}),
                                      headers={"User-Agent": USER_AGENT,
                                               "X-Naver-Client-Id": os.environ.get("NAVER_SEARCH_CLIENT_ID", ""),
                                               "X-Naver-Client-Secret": os.environ.get("NAVER_SEARCH_CLIENT_SECRET", "")})

    def blocked(self, body):
        return None

    def parse(self, body):
        try:
            items = json.loads(body).get("items", [])
        except ValueError:
            return []
        return [{"url": i["link"], "title": _text(i.get("title", ""))} for i in items if i.get("link")][:MAX_RESULTS]


class KakaoWeb(Provider):
    """카카오 검색 API(웹문서)."""

    name = "kakao_web"
    interval = 0.2
    daily_limit = 20000
    quota_api = True

    def available(self):
        return bool(os.environ.get("KAKAO_REST_API_KEY"))

    def request(self, query):
        return urllib.request.Request("https://dapi.kakao.com/v2/search/web?"
                                      + urllib.parse.urlencode({"query": query, "size": MAX_RESULTS}),
                                      headers={"User-Agent": USER_AGENT,
                                               "Authorization": "KakaoAK " + os.environ.get("KAKAO_REST_API_KEY", "")})

    def blocked(self, body):
        return None

    def parse(self, body):
        try:
            items = json.loads(body).get("documents", [])
        except ValueError:
            return []
        return [{"url": d["url"], "title": _text(d.get("title", ""))} for d in items if d.get("url")][:MAX_RESULTS]


class KakaoBlog(KakaoWeb):
    """카카오 검색 API(블로그). 같은 키로 쓰고, 네이버·티스토리 블로그 글이 많이 나온다."""

    name = "kakao_blog"

    def request(self, query):
        return urllib.request.Request("https://dapi.kakao.com/v2/search/blog?"
                                      + urllib.parse.urlencode({"query": query, "size": MAX_RESULTS}),
                                      headers={"User-Agent": USER_AGENT,
                                               "Authorization": "KakaoAK " + os.environ.get("KAKAO_REST_API_KEY", "")})


class DuckDuckGo(Provider):
    """HTML판 결과 페이지. 결과 링크는 /l/?uddg=<원래 주소> 리다이렉트다."""

    name = "ddg"
    base = "https://html.duckduckgo.com/html/?q="
    interval = 8.0
    daily_limit = 3000

    def blocked(self, body):
        return "BLOCKED" if re.search(r"anomaly|captcha|Unfortunately, bots", body, re.I) else None

    def parse(self, body):
        out = []
        for href, title, rest in _DDG_RESULT.findall(body):
            url = unwrap(html.unescape(href))
            snippet = _DDG_SNIPPET.search(rest)
            _add(out, url, title, snippet.group(1) if snippet else "")
            if len(out) >= MAX_RESULTS:
                break
        return out





def unwrap(url):
    """검색 엔진 리다이렉트 링크에서 원래 주소를 꺼낸다. 리다이렉트가 아니면 그대로."""
    if url.startswith("//"):
        url = "https:" + url
    try:
        parts = urllib.parse.urlsplit(url)
    except ValueError:
        return url
    query = urllib.parse.parse_qs(parts.query)
    host = (parts.hostname or "").lower()
    if host.endswith("duckduckgo.com") and query.get("uddg"):
        return query["uddg"][0]
    return url


def _add(out, url, title, snippet):
    host = (urllib.parse.urlsplit(url).hostname or "").lower() if url.startswith("http") else ""
    if not host or _NOT_RESULT.search(host) or any(r["url"] == url for r in out):
        return
    text = _text(title)
    if text:
        out.append({"url": url, "title": text, "snippet": _text(snippet)[:300]})


PROVIDERS = {p.name: p for p in (GoogleCse, BraveApi, NaverApi, KakaoWeb, KakaoBlog, DuckDuckGo)}


class Router:
    """공급자 순서대로 쓸 수 있는 곳에 묻는다. 막히면 상태를 남기고 다음 공급자로 넘어간다.
    결과 페이지 공급자는 그 검색 주소를 robots.txt가 허용할 때만 쓴다(공식 API는 robots 대상이 아니다)."""

    def __init__(self, store, country, providers=None, interval=None, robots=None, budget=None):
        self.store = store
        self.country = country
        # 나라마다 먼저 묻는 순서는 나라 설정(search.providers)에 있다. 키가 필요한 API는 키가 있을 때만 쓴다.
        config = countries.get(country)
        names = config.search.get("providers", ()) if config else ()
        chosen = providers if providers is not None else [PROVIDERS[n](interval=interval) for n in names]
        # 같은 키를 여러 나라가 나눠 쓰면 나라 설정(search.daily_limits)이 그 나라 몫을 정한다.
        for p in chosen:
            limit = (config.search.get("daily_limits", {}) if config else {}).get(p.name)
            if limit is not None:
                p.daily_limit = limit
        allowed = robots or _robots_allowed
        self.disallowed = [p.name for p in chosen if p.base and not allowed(p.base + "q")]
        self.providers = [p for p in chosen if p.name not in self.disallowed]
        self.stats = {}
        self.live_queries = 0
        # 같은 키를 쓰는 나라·프로세스·경로 엔진이 함께 세는 한도(countries/apis.json, Valkey).
        self.budget = budget if budget is not None else CallBudget()

    def search(self, query, fanout=1):
        """(공급자 이름들, 결과, 상태). 결과가 나온 공급자 fanout곳의 결과를 합치고 같은 주소는 한 번만 둔다.
        저장된 결과를 먼저 쓰고, 쓸 수 있는 공급자가 없으면 (None, [], 'NO_PROVIDER')."""
        merged, used, statuses = [], [], []
        attempted_error = False
        for p in self.providers:
            cached = self.store.cached_search(p.name, query)
            if cached and len(used) < fanout:
                self._count(p.name, "cached")
                self._merge(merged, cached[0], p.name)
                used.append(p.name)
                statuses.append(cached[1])
        for p in self.providers:
            if len([x for x in statuses if x == "OK"]) >= fanout or p.name in used:
                continue
            zone = self.budget.apis.get(p.name, {}).get("zone", "UTC") if hasattr(self.budget, "apis") else "UTC"
            share = f"{self.country}:{p.name}"
            if not p.available() or p.tripped or not self.store.provider_usable(p.name, p.daily_limit, share, zone):
                continue
            if not self.budget.take(p.name):
                self._count(p.name, "budget_exhausted")
                continue
            started = time.monotonic()
            results, status = p.search(query)
            self.stats[f"{p.name}.seconds"] = round(self.stats.get(f"{p.name}.seconds", 0) + time.monotonic() - started, 2)
            self.live_queries += 1
            attempted_error = attempted_error or status == "ERROR"
            self._count(p.name, status)
            self.store.record_provider(p.name, status, BLOCK_COOLDOWN_HOURS, share, zone)
            if status in ("OK", "EMPTY"):
                self.store.save_search(p.name, query, results, status)
                self._merge(merged, results, p.name)
                used.append(p.name)
                statuses.append(status)
        if not used:
            # 물어본 공급자가 모두 일시 오류(네트워크·5xx)면 그 질의만 실패다. 막힘·한도 소진으로 쓸 곳이 없을 때만 NO_PROVIDER다.
            return None, [], "ERROR" if attempted_error else "NO_PROVIDER"
        return ",".join(used), merged, "OK" if merged else "EMPTY"

    @staticmethod
    def _merge(merged, results, provider):
        seen = {r["url"] for r in merged}
        merged.extend({**r, "provider": r.get("provider") or provider} for r in results if r["url"] not in seen)

    def _count(self, name, status):
        key = f"{name}.{status}"
        self.stats[key] = self.stats.get(key, 0) + 1


def _robots_allowed(url):
    from .fetch import Fetcher
    return Fetcher().allowed(url)


def query_for(name, region_label=None):
    """현지어 이름 + 지역 이름. 따옴표·괄호 병기는 떼어 검색 엔진이 다른 표기로 넓히게 둔다."""
    base = re.sub(r"[（(【\[].*?[）)】\]]", " ", name or "").strip()
    return " ".join(x for x in (base, region_label or "") if x).strip()


def queries_for(name, region_label=None, phone=None, english=None):
    """이름+지역, 전화번호, 영어 이름+나라 순. 전화번호는 그 가게 페이지만 나오는 경우가 많고, 영어 질의는 영어 안내 페이지를 찾는다."""
    out = [query_for(name, region_label)]
    digits = re.sub(r"\D", "", phone or "")
    if 9 <= len(digits) <= 12:
        out.append(f'"{phone.strip()}"')
    if english:
        out.append(english)
    return [q for q in dict.fromkeys(out) if q]


def _text(fragment):
    return re.sub(r"\s+", " ", html.unescape(_TAG.sub(" ", fragment))).strip()


def field_queries(name, region_label, country, fields):
    """빠진 사실(fields)마다 이름+지역+낱말 질의(낱말은 나라 설정 search.field_words). 같은 낱말은 한 번만 묻는다."""
    config = countries.get(country)
    words = config.search.get("field_words", {}) if config else {}
    base = query_for(name, region_label)
    return list(dict.fromkeys(f"{base} {words[f]}" for f in fields if f in words))
