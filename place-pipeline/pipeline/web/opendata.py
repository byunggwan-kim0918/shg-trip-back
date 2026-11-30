"""
지자체 오픈데이터(CKAN 카탈로그)의 시설 목록 CSV를 장소 사실로. 일본 「観光施設一覧」은 자치단체 표준 오픈데이터 세트라 열 이름이
정해져 있다(名称·緯度·経度·利用可能曜日·開始時間·終了時間·利用可能日時特記事項·料金（基本）·連絡先電話番号·URL).
지자체가 낸 원문이라 OPEN_DATA(공식 수준)로 남긴다. 이름 키가 같고 OPENDATA_SAME_NAME_METERS 안인 장소에만 붙인다.

실행: .venv/bin/python -m pipeline.web.opendata --country JP   (DSN은 나라 설정 database.dsn_env)
"""
from __future__ import annotations

import argparse
import csv
import io
import json
import math
import os
import re
import time
import urllib.parse

from ..names import bare_key, exact_key
from . import facts, hours
from .fetch import Fetcher

OPENDATA_SAME_NAME_METERS = 1000
MAX_CSV_BYTES = 20 * 1024 * 1024
_DAYS = "月火水木金土日"


def available_days(text):
    """利用可能曜日 → 요일 번호 목록. "月火水木金"·"水以外"·"土日祝"·"毎日". 읽지 못하면 None."""
    text = hours.normalize(text or "")
    if not text:
        return None
    if re.search(r"毎日|全日|年中無休", text):
        return list(range(7))
    listed = [i for i, d in enumerate(_DAYS) if d in text]
    if not listed:
        return None
    return [i for i in range(7) if i not in listed] if "以外" in text or "除く" in text else listed


def row_claims(row, currency_country):
    """표준 열 한 줄 → 사실 목록."""
    out = []
    start, end = (row.get("開始時間") or "").strip(), (row.get("終了時間") or "").strip()
    days = available_days(row.get("利用可能曜日"))
    if start and end:
        window = hours.parse(f"{start}~{end}")
        if window:
            first = next(iter(window.values()))
            value = {d: first for i, d in enumerate(hours.DAYS) if days is None or i in days}
            if days is not None:
                value.update({d: [] for i, d in enumerate(hours.DAYS) if i not in days})
            note = row.get("利用可能日時特記事項") or ""
            out.append(facts.Claim("opening_hours", {"days": value, "seasonal": bool(facts._SEASONAL.search(note))},
                                   "dataset", f"{row.get('利用可能曜日', '')} {start}-{end}"[:facts.MAX_EVIDENCE]))
    fee = facts.listing_fee(row.get("料金（基本）") or row.get("料金(基本)") or "", currency_country)
    if fee:
        out.append(facts.Claim("admission_fee", fee, "dataset", "料金（基本）"))
    phone = (row.get("連絡先電話番号") or "").strip()
    if len(re.sub(r"\D", "", phone)) >= 9:
        out.append(facts.Claim("phone", {"number": phone}, "dataset", "連絡先電話番号"))
    return out


def catalog_resources(catalog, titles, fetch_json):
    """CKAN package_search로 제목이 맞는 데이터 세트의 CSV 주소."""
    out = []
    for title in titles:
        start = 0
        while True:
            query = urllib.parse.urlencode({"q": f'title:"{title}"', "rows": 500, "start": start})
            result = fetch_json(f"{catalog}/api/3/action/package_search?{query}")["result"]
            for package in result["results"]:
                for res in package.get("resources", []):
                    if (res.get("format") or "").upper() == "CSV" and res.get("url"):
                        out.append(res["url"])
            start += 500
            if start >= result["count"]:
                break
    return list(dict.fromkeys(out))


def read_csv(body):
    for encoding in ("utf-8-sig", "cp932"):
        try:
            text = body.decode(encoding)
            break
        except UnicodeDecodeError:
            continue
    else:
        return []
    return [{(k or "").strip(): (v or "") for k, v in r.items()} for r in csv.DictReader(io.StringIO(text))]


def match(rows, places):
    """[(place_id, row)]. places: [(id, 이름들, 위도, 경도)]. 이름 키가 같고 가장 가까운 장소 하나."""
    index = {}
    for place_id, names, lat, lon in places:
        for name in names:
            for key in {exact_key(name), bare_key(name)}:
                if key and len(key) >= 2:
                    index.setdefault(key, []).append((place_id, lat, lon))
    out = []
    for row in rows:
        name = row.get("名称") or ""
        try:
            lat, lon = float(row.get("緯度")), float(row.get("経度"))
        except (TypeError, ValueError):
            continue
        best = None
        for key in {exact_key(name), bare_key(name)}:
            for place_id, plat, plon in index.get(key, []):
                d = _meters(lat, lon, plat, plon)
                if d <= OPENDATA_SAME_NAME_METERS and (best is None or d < best[1]):
                    best = (place_id, d)
        if best:
            out.append((best[0], row))
    return out


def run(store, config, fetch=None, log=print):
    """나라 설정 opendata.catalogs의 표준 세트를 받아 장소 사실로 남긴다. 반환은 요약. 카탈로그를 하나도 읽지 못하면 실패다
    (주기 기록이 FAILED라 다음 실행이 다시 돈다)."""
    fetch = fetch or _fetch
    conf = config.raw.get("opendata", {})
    stats = {"resources": 0, "rows": 0, "matched": 0, "claims": 0, "failed": 0}
    rows, read_ok = [], []
    for catalog in conf.get("catalogs", []):
        try:
            urls = catalog_resources(catalog, conf.get("titles", []), lambda u: json.loads(fetch(u)))
        except Exception:  # noqa: BLE001 - 카탈로그 하나의 오류로 다른 카탈로그를 멈추지 않는다
            stats["failed"] += 1
            continue
        for url in urls:
            try:
                rows += [dict(r, _source=url) for r in read_csv(fetch(url))]
                stats["resources"] += 1
                read_ok.append(url)
            except Exception:  # noqa: BLE001 - 파일 하나가 깨져도 나머지는 읽는다
                stats["failed"] += 1
            time.sleep(0.3)
    stats["rows"] = len(rows)
    if conf.get("catalogs") and stats["resources"] == 0:
        raise RuntimeError(f"오픈데이터 카탈로그를 읽지 못했다 {stats}")
    places = [(pid, [n for n in (name, name_ko) if n], float(lat), float(lon)) for pid, name, name_ko, lat, lon in
              store.conn.execute("SELECT id, name, name_ko, latitude, longitude FROM places WHERE active AND merged_into_id IS NULL "
                                 "AND country = %s", (config.code,)).fetchall()]
    seen = set()
    for place_id, row in match(rows, places):
        claims = row_claims(row, config.code)
        ref = f"opendata:{row['_source']}#{row.get('名称', '')}"[:2000]
        if claims:
            store.replace_rule_claims(place_id, claims, "OPEN_DATA", ref)
            stats["claims"] += len(claims)
            seen.add((place_id, ref))
        stats["matched"] += 1
    stats["retired"] = retire_missing(store, read_ok, seen)
    log(f"오픈데이터 {stats}")
    return stats


def retire_missing(store, read_urls, seen):
    """이번에 읽은 파일에서 더는 나오지 않는 시설(폐관·행 삭제)의 사실을 대체됨으로 둔다. 받지 못한 파일의 사실은 건드리지 않는다."""
    retired = 0
    for url in read_urls:
        rows = store.conn.execute("""
            SELECT DISTINCT place_id, source_ref FROM place_fact_claims
            WHERE starts_with(source_ref, %s) AND superseded_at IS NULL""", (f"opendata:{url}#",)).fetchall()
        for place_id, ref in rows:
            if (place_id, ref) not in seen:
                store.conn.execute("UPDATE place_fact_claims SET superseded_at = now() WHERE place_id = %s AND source_ref = %s "
                                   "AND superseded_at IS NULL", (place_id, ref))
                retired += 1
    return retired


def _meters(lat1, lon1, lat2, lon2):
    dlat, dlon = math.radians(lat2 - lat1), math.radians(lon2 - lon1)
    a = math.sin(dlat / 2) ** 2 + math.cos(math.radians(lat1)) * math.cos(math.radians(lat2)) * math.sin(dlon / 2) ** 2
    return 6371000 * 2 * math.asin(math.sqrt(a))


_FETCHER = None


def _fetch(url):
    """수집기와 같은 받기(공인 주소 고정 연결·robots.txt·크기 상한). 카탈로그가 준 파일 주소도 외부 입력이라 같은 검사를 거친다."""
    global _FETCHER
    if _FETCHER is None:
        _FETCHER = Fetcher(host_interval=1.0)
    response = _FETCHER.fetch_raw(url, MAX_CSV_BYTES)
    # 크기 초과·기한 초과도 HTTP 200으로 끝나 본문만 비어 온다. 빈 파일을 성공으로 세지 않는다.
    if response.status != 200 or response.outcome not in ("OK", "NOT_HTML") or not response.body:
        raise OSError(f"{response.outcome} {response.status} {url[:80]}")
    return response.body


def main():
    from .. import countries
    from .store import Store
    parser = argparse.ArgumentParser()
    parser.add_argument("--country", required=True)
    args = parser.parse_args()
    config = countries.load(args.country)
    print(run(Store.connect(os.environ[config.database["dsn_env"]]), config))


if __name__ == "__main__":
    main()
