"""
사이트 단위 수집: 시·구마다 장소 목록을 싣는 사이트에서 이름과 상세 페이지 주소를 모아 카탈로그 장소와 맞춘다.
장소마다 검색하지 않고 목록 페이지 몇 장으로 그 지역 장소 여럿의 상세 주소를 얻는다. 맞춘 주소는 place_web_sources에
site:<이름>으로 남기고, 받기·장소 확인·추출은 일반 수집(run.py)이 한다. 지역 하나를 마칠 때마다 batch_cursors에 남겨 이어서 돈다.

실행: .venv/bin/python -m pipeline.web.sites --site jalan --limit-areas 50   (DSN은 WEB_DSN)
"""
from __future__ import annotations

import argparse
import os
import re
import urllib.parse
from collections import defaultdict
from dataclasses import dataclass

from ..names import bare_key, exact_key
from .fetch import Fetcher
from .geohint import AreaNames
from .hosts import HostKinds, canonical, host_of
from .match import address_tokens
from .parse import parse

_LOC = re.compile(r"<loc>\s*([^<]+?)\s*</loc>")
MAX_AREA_FAILURES = 5


@dataclass(frozen=True)
class ListingSite:
    name: str
    country: str
    area_sitemaps: tuple
    area_url: re.Pattern
    detail_url: re.Pattern
    page_url: str
    area_title: re.Pattern
    roles: tuple
    max_pages: int


SITES = {
    "jalan": ListingSite(
        name="jalan", country="JP",
        area_sitemaps=("https://www.jalan.net/sitemapxml/kankou/pc_kankouguide_cit_001.xml",),
        area_url=re.compile(r"^https://www\.jalan\.net/kankou/cit_\d{9}/$"),
        detail_url=re.compile(r"/kankou/spt_[0-9a-z]+/$"),
        page_url="{area}page_{n}/",
        area_title=re.compile(r"^(?P<area>.+?)の観光スポットランキング"),
        roles=("SIGHT", "ACTIVITY", "MARKET", "SHOPPING"),
        # 순위 페이지는 한 장에 10곳 남짓이다. 이름이 맞을 장소가 남아 있어도 이보다 깊이는 보지 않는다.
        max_pages=40),
}


def name_keys(*names):
    return {k for n in names if n for k in (exact_key(n), bare_key(n)) if k and len(k) >= 2}


def area_places(conn, site, areas=None):
    """{시·구 이름 키: [(장소 id, 이름 키 집합)]}. 주소의 시·구 낱말로 묶고, 주소에 시·구가 없으면 좌표로 붙인 시·구 이름(areas)을 쓴다."""
    rows = conn.execute("""
        SELECT id, name, name_ko, address, latitude, longitude FROM places
        WHERE active AND merged_into_id IS NULL AND country = %s AND place_role = ANY(%s)""",
                        (site.country, list(site.roles))).fetchall()
    out = defaultdict(list)
    for place_id, name, name_ko, address, lat, lon in rows:
        _, regions = address_tokens(address)
        if not regions and areas is not None:
            regions = {exact_key(n) for n in areas.near(lat, lon)}
        for region in regions:
            out[region].append((place_id, name_keys(name, name_ko)))
    return out


def list_links(page, base_url, site):
    """목록 페이지의 (이름, 상세 주소). 같은 상세 주소의 다른 링크(후기 수 등)는 처음 이름만 쓴다."""
    out = {}
    for link in page.links:
        url = urllib.parse.urljoin(base_url, link.href)
        if site.detail_url.search(url) and link.text and not re.fullmatch(r"[\d,件 ]+", link.text):
            out.setdefault(canonical(url), link.text.strip())
    return [(name, url) for url, name in out.items()]


def match_area(spots, places):
    """[(장소 id, 상세 주소)]. 이름 키가 같은 것만 맞춘다. 한 이름이 장소 여럿에 맞으면 모두 남기고 판정은 페이지 확인이 한다."""
    by_key = defaultdict(list)
    for place_id, keys in places:
        for key in keys:
            by_key[key].append(place_id)
    out = []
    for name, url in spots:
        for key in name_keys(name):
            for place_id in by_key.get(key, ()):
                out.append((place_id, url))
    return list(dict.fromkeys(out))


def run(store, site, fetcher, limit_areas=None, log=print, area_names=None):
    stats = defaultdict(int)
    cursor_name = f"site:{site.name}"
    row = store.conn.execute("SELECT value FROM batch_cursors WHERE name = %s", (cursor_name,)).fetchone()
    done = int(row[0]) if row else 0
    areas = []
    for sitemap in site.area_sitemaps:
        response = fetcher.fetch_raw(sitemap)
        areas += [u for u in _LOC.findall(response.body.decode("utf-8", "replace")) if site.area_url.match(u)]
    # sitemap을 받지 못했거나(robots·네트워크) 형식이 바뀌어 지역이 하나도 없으면 한 일이 없는 것이라 실패로 남긴다.
    if not areas:
        raise RuntimeError(f"{site.name}: sitemap에서 지역을 읽지 못했다")
    done %= len(areas)
    by_region = area_places(store.conn, site, area_names)
    host_kinds = HostKinds()
    log(f"{site.name}: 지역 {len(areas)}곳, {done}번째부터")
    todo = areas[done:done + limit_areas] if limit_areas else areas[done:]
    failures = 0
    for i, area in enumerate(todo, start=done):
        if not _area(store, site, fetcher, host_kinds, area, by_region, stats):
            failures += 1
            # 지역 페이지가 계속 실패하면(차단·사이트 장애) 커서를 멈추고 실패로 남겨 다음 실행이 그 지역부터 다시 한다.
            if failures >= MAX_AREA_FAILURES:
                raise RuntimeError(f"{site.name}: 지역 페이지 연속 실패 {failures}회 ({area})")
            continue
        failures = 0
        store.conn.execute("""
            INSERT INTO batch_cursors (name, value) VALUES (%s, %s)
            ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, updated_at = now()""",
                           (cursor_name, str((i + 1) % len(areas))))
        stats["areas"] += 1
    return dict(stats)


def _area(store, site, fetcher, host_kinds, area, by_region, stats):
    first = fetcher.fetch(area)
    if first.outcome != "OK" or not first.text:
        stats[f"area.{first.outcome}"] += 1
        return False
    page = parse(first.text)
    m = site.area_title.search(page.title)
    # 政令市 구는 "京都市東山区"처럼 시 이름을 앞에 붙여 적기도 한다. 구 이름(東山区)으로도 찾는다.
    area_name = m.group("area") if m else ""
    candidates = [area_name] + ([area_name.split("市", 1)[1]] if re.search(r"市.+区$", area_name) else [])
    places = next((by_region[k] for k in (exact_key(c) for c in candidates) if k in by_region), [])
    if not places:
        stats["area.no_places"] += 1
        return True
    stats["area.with_places"] += 1
    matched = set()
    for n in range(1, site.max_pages + 1):
        if n > 1:
            response = fetcher.fetch(site.page_url.format(area=area, n=n))
            if response.outcome != "OK" or not response.text:
                break
            page = parse(response.text)
        spots = list_links(page, area, site)
        if not spots:
            break
        stats["spots"] += len(spots)
        for place_id, url in match_area(spots, places):
            store.link(place_id, store.page_id(url, host_of(url)), host_kinds.kind(url), f"site:{site.name}")
            matched.add(place_id)
            stats["links"] += 1
        if len(matched) >= len(places):
            break
    stats["places_matched"] += len(matched)
    return True


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dsn", default=os.environ.get("WEB_DSN"))
    parser.add_argument("--site", choices=sorted(SITES), required=True)
    parser.add_argument("--limit-areas", type=int)
    parser.add_argument("--geonames", help="GeoNames 나라 덤프. 주소에 시·구가 없는 장소를 좌표로 지역에 넣는다")
    args = parser.parse_args()
    from .store import Store
    areas = AreaNames.load(args.geonames) if args.geonames else None
    summary = run(Store.connect(args.dsn), SITES[args.site], Fetcher(), args.limit_areas, area_names=areas)
    print(summary)


if __name__ == "__main__":
    main()
