"""
NAVER API HUB 지역·이미지 검색. 웹문서·블로그 검색은 search.Router가 맡고, 여기 둘은 장소 하나에 답이 하나인 조회라 따로 둔다.
  지역   이름 + 지역으로 묻고 이름이 같고 LOCAL_SAME_NAME_METERS 안인 업체의 홈페이지(link)를 후보 주소로 남긴다.
         HUB 지역 검색은 전화번호를 빈 값으로 준다.
  이미지 확인된 공식 페이지가 있고 사진이 없는 장소만 묻고, 그 사이트 호스트에 있는 그림만 후보로 둔다.
         검색 결과 그림은 누가 올렸는지 알 수 없어, 장소 자체 사이트의 그림만 공식 사이트 미리보기와 같은 조건으로 쓴다.
         관광기관 사이트는 여러 장소의 사진을 함께 실어 호스트가 같아도 그 장소 사진이 아닐 수 있다.
같은 질의는 web_search_results에 남겨 다시 묻지 않고, 하루 한도는 search.Router와 같은 Valkey 카운터(apis.json)로 센다.
"""
from __future__ import annotations

import http.client
import json
import math
import re
import time
import urllib.error

from .discover import _same_or_branch, name_key
from .fetch import BlockedHost, UnknownHost
from .hosts import host_of
from .images import _LOGO, PREVIEW_LICENSE, ImageCandidate
from .search import BLOCK_COOLDOWN_HOURS, naver_hub_ready, naver_hub_request, _text

LOCAL_SAME_NAME_METERS = 100
# 웹문서 검색(search.NaverApi)과 같은 간격. 초당 한도에 걸린 429도 그날 공급자를 멈추게 한다.
CALL_INTERVAL_SECONDS = 0.2
IMAGE_RESULTS = 20
# HUB 지역 검색 좌표는 WGS84 경위도에 10^7을 곱한 정수다.
_COORD_SCALE = 1e7


class HubCall:
    """공급자 하나의 조회. 캐시 → 쉬는 상태·나라 몫 → 공용 한도 순으로 확인하고, 429·401이면 그날은 멈춘다."""

    def __init__(self, store, name, country, daily_limit, budget, opener, interval=CALL_INTERVAL_SECONDS):
        self.store, self.name, self.share = store, name, f"{country}:{name}"
        self.daily_limit, self.budget, self.opener = daily_limit, budget, opener
        self.interval, self._next = interval, 0.0
        self.stopped = not naver_hub_ready()

    def get(self, kind, params, cache_key):
        cached = self.store.cached_search(self.name, cache_key)
        if cached:
            return cached[0], "cached"
        if self.stopped:
            return None, "unavailable"
        if not self.store.provider_usable(self.name, self.daily_limit, self.share, "Asia/Seoul") or not self.budget.take(self.name):
            self.stopped = True
            return None, "budget_exhausted"
        wait = self._next - time.monotonic()
        if wait > 0:
            time.sleep(wait)
        self._next = time.monotonic() + self.interval
        try:
            with self.opener.open(naver_hub_request(kind, params), timeout=20) as r:
                items = json.loads(r.read(2 * 1024 * 1024)).get("items", [])
            status = "OK" if items else "EMPTY"
        except urllib.error.HTTPError as e:
            items, status = None, "QUOTA" if e.code == 429 else "AUTH_REQUIRED" if e.code in (401, 403) else "ERROR"
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError, ValueError, http.client.HTTPException,
                UnknownHost, BlockedHost):
            items, status = None, "ERROR"
        self.store.record_provider(self.name, status, BLOCK_COOLDOWN_HOURS, self.share, "Asia/Seoul")
        if status in ("QUOTA", "AUTH_REQUIRED"):
            self.stopped = True
        if items is not None:
            self.store.save_search(self.name, cache_key, items, status)
        return items, status


def local_match(target, items):
    """지역 검색 결과 중 같은 장소 하나. (홈페이지 또는 None, 업종, 거리 m) 또는 None."""
    names = [n for n in (target.get("name"), target.get("name_ko")) if n and name_key(n)]
    lat, lon = target.get("latitude"), target.get("longitude")
    if not names or lat is None or lon is None:
        return None
    best = None
    for item in items or []:
        title = _text(item.get("title", ""))
        if not _same_or_branch(title, names):
            continue
        try:
            ilat, ilon = int(item["mapy"]) / _COORD_SCALE, int(item["mapx"]) / _COORD_SCALE
        except (KeyError, TypeError, ValueError):
            continue
        meters = _meters(float(lat), float(lon), ilat, ilon)
        if meters <= LOCAL_SAME_NAME_METERS and (best is None or meters < best[2]):
            link = item.get("link") or None
            best = (link if link and link.startswith("http") else None, item.get("category") or "", round(meters))
    return best


def image_candidates(items, site_pages):
    """이미지 결과 중 장소 공식 사이트(site_pages: {호스트: 확인된 페이지 주소}, 하위 도메인 포함)에 있는 그림.
    출처 표시는 그 사이트 이름과 확인된 페이지다."""
    out = []
    for item in items or []:
        url = item.get("link") or ""
        host = host_of(url) if url.startswith("http") else ""
        site = next((h for h in site_pages if host == h or host.endswith("." + h)), None)
        if not site or _LOGO.search(url):
            continue
        try:
            width, height = int(item.get("sizewidth") or 0), int(item.get("sizeheight") or 0)
        except ValueError:
            width = height = 0
        out.append(ImageCandidate(url, "official_site", "PREVIEW", "naver_image_official", site_pages[site],
                                  license=PREVIEW_LICENSE, credit=site, width=width or None, height=height or None))
    return out


def query(name, region_label=None):
    base = re.sub(r"[（(【\[].*?[）)】\]]", " ", name or "").strip()
    return " ".join(x for x in (base, region_label or "") if x).strip()


def _meters(lat1, lon1, lat2, lon2):
    dlat, dlon = math.radians(lat2 - lat1), math.radians(lon2 - lon1)
    a = math.sin(dlat / 2) ** 2 + math.cos(math.radians(lat1)) * math.cos(math.radians(lat2)) * math.sin(dlon / 2) ** 2
    return 6371000 * 2 * math.asin(math.sqrt(a))
