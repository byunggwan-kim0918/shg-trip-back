"""
All The Places(CC0) 체인 지점 GeoJSON을 카탈로그 장소와 맞춰 영업시간·전화 사실로 남긴다. 받는 일은 하지 않고 내려받은 판만 읽는다.
같은 브랜드 지점이 몇백 m 간격으로 있어, 장소 이름에 브랜드와 지점명이 함께 있으면 BRANCH_METERS 안, 이름이 브랜드로 시작하면
SAME_POINT_METERS 안이어야 같은 지점이다. 지점 업종과 장소 역할도 맞아야 한다. 영업시간 문법은 OSM opening_hours와 같아 run.osm_claims로 읽는다. 공식 지점 찾기에서 모은 값이라 참고 수준으로 둔다.
"""
from __future__ import annotations

import glob
import json
import math
import os
import time
from collections import Counter

from ..names import exact_key

BRANCH_METERS = 100
SAME_POINT_METERS = 30
# 두 글자 브랜드(CU·松屋)는 다른 이름의 앞머리와 쉽게 겹쳐 지점명까지 맞아야 한다.
SHORT_BRAND_CHARS = 2
_CELL = 200
# 지점 업종(OSM 주 태그) → 맞을 수 있는 장소 역할. 표에 없는 업종은 역할을 보지 않는다.
_ROLES_BY_KIND = {"cafe": ("CAFE", "MEAL"), "restaurant": ("MEAL", "CAFE", "BAR"), "fast_food": ("MEAL", "CAFE"),
                  "ice_cream": ("CAFE", "MEAL"), "bar": ("BAR", "MEAL"), "pub": ("BAR", "MEAL"), "hotel": ("LODGING",),
                  "convenience": ("SHOPPING",), "supermarket": ("SHOPPING", "MARKET"), "department_store": ("SHOPPING",)}

# 여행 일정에 들어가는 체인 업종(OSM 주 태그). tourism은 값과 상관없이 넣는다. 원천 갱신(releases.atp)이 이 업종이 절반 넘는 거미만 받는다.
TRAVEL_KINDS = {"amenity": {"restaurant", "cafe", "fast_food", "ice_cream", "bar", "pub", "food_court", "biergarten", "cinema",
                            "theatre"},
                "shop": {"bakery", "confectionery", "chocolate", "coffee", "tea", "department_store", "mall", "variety_store",
                         "convenience", "supermarket", "wholesale", "gift", "deli", "pastry"},
                "leisure": {"amusement_arcade", "water_park", "bowling_alley", "escape_game", "miniature_golf"}}
TRAVEL_SHARE = 0.5


def travel_share(path):
    """GeoJSON 파일에서 여행 업종 지점의 비율."""
    with open(path, encoding="utf-8") as f:
        feats = json.load(f).get("features", [])
    hits = sum(1 for ft in feats if _travel(ft.get("properties") or {}))
    return hits / len(feats) if feats else 0.0


def _travel(props):
    return bool(props.get("tourism")) or any(props.get(k) in values for k, values in TRAVEL_KINDS.items())


def features(pattern):
    for path in sorted(glob.glob(pattern)):
        with open(path, encoding="utf-8") as f:
            for ft in json.load(f).get("features", []):
                g = ft.get("geometry") or {}
                if g.get("type") == "Point" and ft.get("properties") and None not in (g.get("coordinates") or [None])[:2]:
                    yield os.path.basename(path)[:-8], ft


def match(feats, places):
    """[(장소, 지점 속성, 거리 m)]. places: [{id, name, latitude, longitude}]. 장소마다 가장 가까운 지점 하나."""
    grid = {}
    for p in places:
        grid.setdefault((int(p["latitude"] * _CELL), int(p["longitude"] * _CELL)), []).append(p)
    best = {}
    for spider, ft in feats:
        props = ft["properties"]
        lon, lat = ft["geometry"]["coordinates"][:2]
        # 지점 이름("江坂店")이 name 자리에 오는 스파이더가 있어 브랜드 필드만 본다.
        brands = {k for k in (exact_key(props.get(x)) for x in ("brand", "brand:ko", "brand:ja", "brand:en")) if len(k) >= 2}
        branch = exact_key(props.get("branch") or props.get("branch:ja") or props.get("branch:ko"))
        kinds = next((_ROLES_BY_KIND[props[k]] for k in ("amenity", "tourism", "shop") if props.get(k) in _ROLES_BY_KIND), ())
        gi, gj = int(lat * _CELL), int(lon * _CELL)
        for di in (-1, 0, 1):
            for dj in (-1, 0, 1):
                for p in grid.get((gi + di, gj + dj), []):
                    key = exact_key(p["name"])
                    if kinds and p.get("place_role") and p["place_role"] not in kinds:
                        continue
                    # 지점 이름은 브랜드 뒤에 지점명이 온다(롯데리아 강릉내곡점). 브랜드 매장 안에 든 다른 가게
                    # ("からあげや 松山ドンキホーテ店")는 그 매장 지점명이 브랜드 앞에 있다.
                    branch_hit = bool(branch) and any(b in key and key.rfind(branch) >= key.find(b) + len(b) for b in brands)
                    if not branch_hit and not any(key.startswith(b) and len(b) > SHORT_BRAND_CHARS for b in brands):
                        continue
                    meters = _meters(lat, lon, float(p["latitude"]), float(p["longitude"]))
                    reach = BRANCH_METERS if branch_hit else SAME_POINT_METERS
                    if meters <= reach and (p["id"] not in best or meters < best[p["id"]][2]):
                        best[p["id"]] = (p, dict(props, _spider=spider, _id=ft.get("id")), meters)
    return list(best.values())


def load(store, country, pattern, log=print):
    """pattern의 GeoJSON을 그 나라 장소와 맞춰 사실로 남긴다. 반환은 요약."""
    from .run import osm_claims
    stats = Counter()
    files = glob.glob(pattern)
    if not files:
        raise FileNotFoundError(f"All The Places 판 파일이 없다: {pattern}")
    places = [{"id": r[0], "name": r[1], "latitude": r[2], "longitude": r[3], "place_role": r[4]} for r in store.conn.execute(
        "SELECT id, name, latitude, longitude, place_role FROM places WHERE active AND merged_into_id IS NULL AND country = %s "
        "AND latitude IS NOT NULL AND longitude IS NOT NULL", (country,)).fetchall()]
    year = time.localtime().tm_year
    kept = set()
    for place, props, meters in match(features(pattern), places):
        claims = osm_claims(props.get("opening_hours"), props.get("phone"), None, year)
        stats["matched"] += 1
        if claims:
            ref = f"atp:{props['_spider']}/{props.get('ref') or props['_id']}"
            store.add_claims(place["id"], claims, "REFERENCE", ref)
            kept.add((place["id"], ref))
            stats["places_with_claims"] += 1
            stats["hours"] += any(c.field == "opening_hours" for c in claims)
    # 이번 판에서 맞지 않은 지점(폐점·다른 장소로 다시 맞음)의 예전 사실은 대체됨으로 둔다.
    for place_id, ref in store.conn.execute("""
            SELECT DISTINCT c.place_id, c.source_ref FROM place_fact_claims c JOIN places p ON p.id = c.place_id AND p.country = %s
            WHERE starts_with(c.source_ref, 'atp:') AND c.superseded_at IS NULL""", (country,)).fetchall():
        if (place_id, ref) not in kept:
            store.conn.execute("UPDATE place_fact_claims SET superseded_at = now() WHERE place_id = %s AND source_ref = %s "
                               "AND superseded_at IS NULL", (place_id, ref))
            stats["retired"] += 1
    log(f"All The Places {dict(stats)}")
    return dict(stats)


def _meters(lat1, lon1, lat2, lon2):
    dlat, dlon = math.radians(lat2 - lat1), math.radians(lon2 - lon1)
    a = math.sin(dlat / 2) ** 2 + math.cos(math.radians(lat1)) * math.cos(math.radians(lat2)) * math.sin(dlon / 2) ** 2
    return 6371000 * 2 * math.asin(math.sqrt(a))
