"""
Hot Pepper Gourmet Webservice(리크루트)로 일본 음식점을 카탈로그 장소에 잇는다.
이용 규약상 받은 정보는 24시간 안에 갱신하거나 지워야 하고, 편집·가공할 수 없으며, 표시할 때 크레딧
("Powered by ホットペッパーグルメ Webサービス", 사진은 "画像提供：ホットペッパー グルメ")을 붙여야 한다. 그래서
  - 장소와 가게 id의 연결만 place_source_refs(source hotpepper)에 남긴다.
  - 가게 정보는 provider_records에 응답 그대로 두고, 나라 설정 cache_hours가 지난 행은 지운다. places·place_fact_claims에는 옮기지 않는다.
  - 상세 페이지(urls.pc)는 Hot Pepper의 안내 페이지이지 가게 공식 홈페이지가 아니라 페이지 수집 대상으로 잇지 않는다.
  - 평균 예산(budget.average)은 저녁 평균 예산 글이라 메뉴 가격이 아니다.
찾기는 좌표 칸 목록 조회(range 5 = 반경 3km, 100곳씩)로 칸 안의 가게를 한꺼번에 받아 카탈로그 음식점과 이름·거리로 맞춘다.
갱신은 이어 둔 가게 id를 20개씩 다시 묻는다. 호출 수는 apis.json(hotpepper)의 분·일 한도를 넘지 않는다.
"""
from __future__ import annotations

import http.client
import json
import math
import os
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter

from ..names import bare_key, exact_key
from .budget import CallBudget
from .fetch import BlockedHost, UnknownHost, pinned_opener

API = "https://webservice.recruit.co.jp/hotpepper/gourmet/v1/"
PROVIDER = "hotpepper"
PAGE_SIZE = 100
IDS_PER_CALL = 20
# 반경 3km(range 5) 원 안에 드는 칸. 칸 대각선 절반이 3km보다 작아야 칸 구석이 빠지지 않는다.
CELL_LAT_DEG = 0.035
CELL_LON_DEG = 0.04
CELL_RANGE = 5
# 칸 하나에 이보다 많으면 쪽을 넘기지 않고 칸을 나눈다.
MAX_CELL_SHOPS = 1000
SUB_RANGES = {5: 4, 4: 3, 3: 2, 2: 1}
TRANSIENT_RETRIES = 2
SAME_NAME_METERS = 100
PREFIX_NAME_METERS = 50
CELL_AGAIN_DAYS = 30
FOOD_ROLES = ("MEAL", "CAFE", "BAR")
KEPT_FIELDS = ("id", "name", "name_kana", "address", "lat", "lng", "genre", "sub_genre", "budget", "open", "close", "photo",
               "urls", "card", "non_smoking", "private_room", "parking", "lunch", "midnight", "english", "child", "capacity",
               "access", "station_name", "logo_image")


class HotPepperError(Exception):
    pass


class Client:
    """한도·키 확인을 거친 호출. 키나 한도에 막히면 stopped가 되어 그 실행에서는 더 묻지 않는다."""

    def __init__(self, budget=None, opener=None, interval=2.0):
        self.key = os.environ.get("HOTPEPPER_API_KEY")
        self.budget = budget or CallBudget()
        self.opener = opener or pinned_opener()
        self.interval = interval
        self.calls = 0
        self.stopped = None

    def _take(self):
        """한 번 보낼 몫을 센다. 분당 한도면 다음 분까지 기다리고, 일·월 한도나 카운터 오류면 멈춘다."""
        blocked = self.budget.try_take(PROVIDER)
        while blocked == "minute":
            time.sleep(60 - time.time() % 60 + 0.5)
            blocked = self.budget.try_take(PROVIDER)
        if blocked:
            self.stopped = f"budget_{blocked}"
        return not blocked

    def get(self, params):
        if self.stopped:
            return None
        if not self.key:
            self.stopped = "no_key"
            return None
        query = urllib.parse.urlencode({"key": self.key, "format": "json", **params}, doseq=True)
        for attempt in range(TRANSIENT_RETRIES + 1):
            if not self._take():
                return None
            time.sleep(self.interval * (1 + 4 * attempt))
            self.calls += 1
            try:
                with self.opener.open(urllib.request.Request(API + "?" + query, headers={"User-Agent": "shg-trip-place-pipeline"}),
                                      timeout=30) as r:
                    body = json.loads(r.read(8 * 1024 * 1024))
                break
            except urllib.error.HTTPError as e:
                # 키 오류도 200 본문으로 오므로 4xx는 다시 물어도 같다. 5xx만 다시 묻는다.
                if e.code < 500 or attempt == TRANSIENT_RETRIES:
                    raise HotPepperError(f"HTTP {e.code}") from None
            except ValueError:
                raise HotPepperError("ValueError") from None
            except (urllib.error.URLError, TimeoutError, OSError, http.client.HTTPException, BlockedHost, UnknownHost) as e:
                if attempt == TRANSIENT_RETRIES:
                    raise HotPepperError(type(e).__name__) from None
        results = body.get("results", {})
        # 오류도 HTTP 200으로 오고 본문 results.error에 코드가 있다(2000 키·IP 인증, 3000 인자).
        if results.get("error"):
            code = str(results["error"][0].get("code"))
            if code == "2000":
                self.stopped = "auth"
                return None
            raise HotPepperError(f"api error {code}")
        return results


def kept(shop):
    return {k: shop[k] for k in KEPT_FIELDS if k in shop}


def area_shops(client, lat, lon, half_lat=CELL_LAT_DEG / 2, half_lon=CELL_LON_DEG / 2, range_=CELL_RANGE, stats=None):
    """칸 안 가게 전부. MAX_CELL_SHOPS보다 많으면 칸을 넷으로 나눠 한 단계 작은 반경으로 묻는다(칸이 반으로 줄면 대각선 절반도
    반이라 SUB_RANGES의 반경 안에 든다). 한도·키에 막히면 None."""
    stats = stats if stats is not None else Counter()
    params = {"lat": f"{lat:.6f}", "lng": f"{lon:.6f}", "range": range_, "count": PAGE_SIZE}
    first = client.get({**params, "start": 1})
    if first is None:
        return None
    available = int(first.get("results_available", 0))
    if available > MAX_CELL_SHOPS and range_ in SUB_RANGES:
        stats["cells.split"] += 1
        shops = {}
        for dlat in (-half_lat / 2, half_lat / 2):
            for dlon in (-half_lon / 2, half_lon / 2):
                part = area_shops(client, lat + dlat, lon + dlon, half_lat / 2, half_lon / 2, SUB_RANGES[range_], stats)
                if part is None:
                    return None
                shops.update((s["id"], s) for s in part)
        return list(shops.values())
    shops = list(first.get("shop", []))
    for start in range(1 + PAGE_SIZE, min(available, MAX_CELL_SHOPS) + 1, PAGE_SIZE):
        page = client.get({**params, "start": start})
        if page is None:
            return None
        shops += page.get("shop", [])
    return shops


def match(shops, places):
    """[(place_id, shop, 근거, 거리 m)]. 이름 키가 같고 SAME_NAME_METERS 안, 또는 가게 이름이 우리 이름 + 지점명이고
    PREFIX_NAME_METERS 안인 가장 가까운 장소 하나. 한 장소에는 가장 가까운 가게 하나만 남긴다."""
    by_key = {}
    for p in places:
        for key in {exact_key(p["name"]), bare_key(p["name"])}:
            if len(key) >= 2:
                by_key.setdefault(key, []).append(p)
    best = {}
    for shop in shops:
        try:
            slat, slon = float(shop["lat"]), float(shop["lng"])
        except (KeyError, TypeError, ValueError):
            continue
        name = shop.get("name") or ""
        keys = {exact_key(name), bare_key(name)}
        candidates = [(p, "hotpepper_name", SAME_NAME_METERS) for k in keys for p in by_key.get(k, [])]
        compact = exact_key(name)
        for key, group in by_key.items():
            if len(key) >= 3 and compact.startswith(key) and compact != key:
                candidates += [(p, "hotpepper_name_branch", PREFIX_NAME_METERS) for p in group]
        for p, basis, reach in candidates:
            meters = _meters(slat, slon, p["lat"], p["lon"])
            if meters <= reach and (p["id"] not in best or meters < best[p["id"]][3]):
                best[p["id"]] = (p["id"], shop, basis, round(meters))
    return list(best.values())


def run(store, config, client=None, log=print, cell_limit=None):
    """칸 목록 조회로 새 가게를 잇고, 이어 둔 가게 정보를 갱신하고, 캐시 기한이 지난 원문을 지운다."""
    conf = config.raw.get("hotpepper", {})
    cache_hours = conf.get("cache_hours", 24)
    client = client or Client()
    stats = Counter()
    conn = store.conn
    stats["purged_before"] = purge(conn, cache_hours)
    _refresh(conn, config, client, conf, stats)

    places = [{"id": r[0], "name": r[1], "lat": float(r[2]), "lon": float(r[3])} for r in conn.execute("""
        SELECT p.id, p.name, p.latitude, p.longitude FROM places p
        WHERE p.active AND p.merged_into_id IS NULL AND p.country = %s AND p.place_role = ANY(%s)
          AND NOT EXISTS (SELECT 1 FROM place_source_refs r WHERE r.place_id = p.id AND r.source = %s)
        ORDER BY EXISTS (SELECT 1 FROM itinerary_steps s WHERE s.place_id = p.id) DESC, p.id""",
                                                                               (config.code, list(FOOD_ROLES), PROVIDER)).fetchall()]
    by_cell = {}
    for p in places:
        by_cell.setdefault((math.floor(p["lat"] / CELL_LAT_DEG), math.floor(p["lon"] / CELL_LON_DEG)), []).append(p)
    asked = {r[0] for r in conn.execute("SELECT query FROM web_search_results WHERE provider = 'hotpepper_cell' "
                                        "AND searched_at > now() - %s::interval", (f"{CELL_AGAIN_DAYS} days",)).fetchall()}
    order = [c for c in sorted(by_cell, key=lambda c: -len(by_cell[c])) if f"{config.code}:{c[0]}:{c[1]}" not in asked]
    stats["cells.cached"] = len(by_cell) - len(order)
    for (ci, cj) in order[:cell_limit] if cell_limit else order:
        name = f"{config.code}:{ci}:{cj}"
        lat, lon = (ci + 0.5) * CELL_LAT_DEG, (cj + 0.5) * CELL_LON_DEG
        try:
            shops = area_shops(client, lat, lon, stats=stats)
        except HotPepperError:
            stats["cells.errors"] += 1
            continue
        if shops is None:
            break
        neighbours = [p for di in (-1, 0, 1) for dj in (-1, 0, 1) for p in by_cell.get((ci + di, cj + dj), [])]
        matched = match(shops, neighbours)
        for place_id, shop, basis, meters in matched:
            if not _link(conn, place_id, shop["id"]):
                continue
            _save(conn, shop, place_id, basis, meters)
            stats[f"matched.{basis}"] += 1
        stats["cells"] += 1
        stats["cells.shops"] += len(shops)
        store.save_search("hotpepper_cell", name, [len(shops), len(matched)], "OK" if shops else "EMPTY")
    stats["purged_after"] = purge(conn, cache_hours)
    stats["calls"] = client.calls
    if client.stopped:
        stats[f"stopped.{client.stopped}"] = 1
    log(f"Hot Pepper {dict(stats)}")
    return dict(stats)


def _refresh(conn, config, client, conf, stats):
    """이어 둔 활성 장소의 가게를 refresh_hours마다 다시 받는다. 응답에 없는 가게(폐업·게재 종료)는 연결과 원문을 지운다.
    한 실행에 refresh_calls_per_run번까지만 써서 새 가게 찾기 몫을 남긴다."""
    linked = [r[0] for r in conn.execute("""
        SELECT r.source_record_id FROM place_source_refs r JOIN places p ON p.id = r.place_id
        WHERE r.source = %s AND p.country = %s AND p.active AND p.merged_into_id IS NULL
          AND NOT EXISTS (SELECT 1 FROM provider_records x WHERE x.provider = r.source AND x.record_id = r.source_record_id
                          AND x.fetched_at > now() - %s::interval)
        ORDER BY r.source_record_id""", (PROVIDER, config.code, f"{conf.get('refresh_hours', 12)} hours")).fetchall()]
    budget = conf.get("refresh_calls_per_run", 1000)
    for i in range(0, len(linked), IDS_PER_CALL):
        if stats["refresh.calls"] >= budget:
            stats["refresh.deferred"] = len(linked) - i
            break
        chunk = linked[i:i + IDS_PER_CALL]
        try:
            result = client.get({"id": ",".join(chunk), "count": IDS_PER_CALL})
        except HotPepperError:
            stats["refresh.errors"] += 1
            continue
        if result is None:
            break
        stats["refresh.calls"] += 1
        returned = set()
        for shop in result.get("shop", []):
            _save(conn, shop)
            returned.add(shop["id"])
        gone = [x for x in chunk if x not in returned]
        if gone:
            conn.execute("DELETE FROM provider_records WHERE provider = %s AND record_id = ANY(%s)", (PROVIDER, gone))
            conn.execute("DELETE FROM place_source_refs WHERE source = %s AND source_record_id = ANY(%s)", (PROVIDER, gone))
            stats["refresh.gone"] += len(gone)
        stats["refresh.updated"] += len(returned)


def lookup_place(client, place):
    """장소 하나를 이름 + 좌표 반경 300m로 묻는다(칸 목록 조회와 호출 수·일치율을 견주는 데 쓴다)."""
    result = client.get({"keyword": place["name"], "lat": f"{place['lat']:.6f}", "lng": f"{place['lon']:.6f}", "range": 1,
                         "count": 10})
    if result is None:
        return None
    found = match(result.get("shop", []), [place])
    return found[0] if found else ()


def _link(conn, place_id, record_id):
    """한 가게는 한 장소에만 잇는다. 이미 다른 장소에 이어진 가게면 False."""
    row = conn.execute("""
        INSERT INTO place_source_refs (source, source_record_id, place_id) VALUES (%s, %s, %s)
        ON CONFLICT (source, source_record_id) DO NOTHING RETURNING place_id""", (PROVIDER, record_id, place_id)).fetchone()
    return row is not None


def _save(conn, shop, place_id=None, basis=None, meters=None):
    conn.execute("""
        INSERT INTO provider_records (provider, record_id, place_id, match_basis, match_meters, payload, fetched_at)
        VALUES (%s, %s, %s, %s, %s, %s::jsonb, now())
        ON CONFLICT (provider, record_id) DO UPDATE SET payload = EXCLUDED.payload, fetched_at = now(),
            place_id = coalesce(EXCLUDED.place_id, provider_records.place_id),
            match_basis = coalesce(EXCLUDED.match_basis, provider_records.match_basis),
            match_meters = coalesce(EXCLUDED.match_meters, provider_records.match_meters)""",
                 (PROVIDER, shop["id"], place_id or _place_of(conn, shop["id"]), basis, meters,
                  json.dumps(kept(shop), ensure_ascii=False)))


def _place_of(conn, record_id):
    row = conn.execute("SELECT place_id FROM place_source_refs WHERE source = %s AND source_record_id = %s",
                       (PROVIDER, record_id)).fetchone()
    return row[0] if row else None


def purge(conn, cache_hours=24):
    """캐시 기한이 지난 원문을 지운다. 키·설정·작업 주기와 상관없이 수집 주기가 나라마다 먼저 부른다."""
    return conn.execute("DELETE FROM provider_records WHERE provider = %s AND fetched_at < now() - %s::interval",
                        (PROVIDER, f"{cache_hours} hours")).rowcount


def _meters(lat1, lon1, lat2, lon2):
    dlat, dlon = math.radians(lat2 - lat1), math.radians(lon2 - lon1)
    a = math.sin(dlat / 2) ** 2 + math.cos(math.radians(lat1)) * math.cos(math.radians(lat2)) * math.sin(dlon / 2) ** 2
    return 6371000 * 2 * math.asin(math.sqrt(a))
