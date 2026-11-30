"""
장소마다 이미 가진 데이터에서 페이지 주소를 모은다. 검색은 여기서 아무것도 못 찾은 장소에만 한다.
  db         places.source_url(적재 때 FSQ 웹사이트)
  overture   place_source_refs의 Overture 행 websites
  fsq        place_source_refs의 FSQ 행 website
  wikidata   공식 웹사이트(P856)
  osm        같은 Wikidata 항목을 단 OSM 장소의 website. 영업시간·전화 태그는 from_osm_tags가 같은 장소일 때만 공개정보 사실로 남긴다
  wikivoyage 같은 Wikidata 항목 목록의 url
  claim      출처별 사실의 홈페이지(관광공사 detailCommon2 homepage 등, Java TourApiDetailJob이 남긴다)
"""
from __future__ import annotations

import json
import re
import time
import unicodedata
import urllib.parse
import urllib.request

from ..wikidata import ENDPOINT as WDQS_ENDPOINT
from ..wikidata import USER_AGENT
from .hosts import canonical

WIKIDATA_BATCH = 200


def from_db(targets):
    out = []
    for t in targets:
        url = t.get("source_url")
        if url and url.lower().startswith("http") and "wikidata.org" not in url:
            out.append((t["id"], url, "db"))
    return out


def from_snapshots(con, refs, overture_path=None, fsq_path=None):
    """refs: [(place_id, source, source_record_id)]. duckdb 연결로 원천 스냅샷의 웹사이트를 읽는다."""
    out = []
    # 전화번호 읽기(phones_from_snapshots)도 이 표를 쓰므로 이어 둔 행이 없어도 빈 표를 만든다.
    con.execute("CREATE OR REPLACE TEMP TABLE web_refs (place_id BIGINT, source VARCHAR, record VARCHAR)")
    if not refs:
        return out
    con.executemany("INSERT INTO web_refs VALUES (?, ?, ?)", refs)
    if overture_path:
        out += [(p, u, "overture") for p, u in con.execute(f"""
            SELECT r.place_id, w FROM web_refs r JOIN read_parquet('{overture_path}') o
              ON r.source = 'overture' AND o.id = r.record, unnest(o.websites) AS t(w)""").fetchall()]
    if fsq_path:
        out += [(p, u, "fsq") for p, u in con.execute(f"""
            SELECT r.place_id, f.website FROM web_refs r JOIN read_parquet('{fsq_path}') f
              ON r.source = 'fsq' AND f.fsq_place_id = r.record WHERE f.website IS NOT NULL""").fetchall()]
    return out


def from_osm(con, targets, osm_path):
    qids = [(t["id"], t["wikidata_id"]) for t in targets if t.get("wikidata_id")]
    if not qids or not osm_path:
        return []
    con.execute("CREATE OR REPLACE TEMP TABLE web_qids (place_id BIGINT, qid VARCHAR)")
    con.executemany("INSERT INTO web_qids VALUES (?, ?)", qids)
    return [(p, u, "osm") for p, u in con.execute(f"""
        SELECT q.place_id, coalesce(o.website, o."contact:website") FROM web_qids q
        JOIN read_parquet('{osm_path}') o ON o.wikidata = q.qid
        WHERE coalesce(o.website, o."contact:website") IS NOT NULL""").fetchall()]


# 같은 이름이면 이 거리 안을 같은 장소로 본다(osm_link.SAME_NAME_METERS와 같다). 전화도 같으면 더 넓게 본다.
OSM_SAME_NAME_METERS = 50
OSM_NAME_PHONE_METERS = 150
# 흔치 않은 긴 이름(괄호 뗀 키 5글자 이상)은 같은 이름의 다른 지점이 바로 옆에 있을 가능성이 낮아 조금 더 멀리 본다.
OSM_DISTINCT_NAME_METERS = 100
DISTINCT_NAME_CHARS = 5
_BRACKETS = re.compile(r"[（(【\[].*?[）)】\]]")
# 같은 Wikidata 항목을 단 OSM 객체는 넓은 지형(공원·사찰 경내)이라 중심이 멀 수 있다.
OSM_SAME_QID_METERS = 1000
_OSM_BOX_DEG = 0.015


def name_key(text):
    """이름 비교 키. 대소문자·공백·문장부호를 지운다(OSM 쪽 SQL과 같은 규칙)."""
    return "".join(ch for ch in unicodedata.normalize("NFC", text or "").lower() if ch.isalnum())


def from_osm_tags(con, targets, osm_path):
    """
    OSM 장소 중 같은 곳(같은 Wikidata 항목, 같은 이름 50m 안(흔치 않은 긴 이름은 100m), 같은 이름·전화 150m 안)의 영업시간·전화·
    홈페이지 태그. [(place_id, "osm:<type>/<id>", opening_hours, phone, check_date, 근거, website)]이고 장소마다 가장 가까운 하나다.
    """
    rows = [(t["id"], float(t["latitude"]), float(t["longitude"]), t.get("wikidata_id"),
             [k for k in {name_key(t.get("name")), name_key(t.get("name_ko")), name_key(_BRACKETS.sub("", t.get("name") or ""))}
              if len(k) >= 2], _digits(t.get("phone")))
            for t in targets if t.get("latitude") is not None and t.get("longitude") is not None]
    if not rows or not osm_path:
        return []
    con.execute("CREATE OR REPLACE TEMP TABLE osm_targets (place_id BIGINT, lat DOUBLE, lon DOUBLE, qid VARCHAR, "
                "keys VARCHAR[], phone VARCHAR)")
    con.executemany("INSERT INTO osm_targets VALUES (?, ?, ?, ?, ?, ?)", rows)
    # 추출 판마다 열이 다르다(홈페이지 태그가 없는 판).
    columns = {c[0] for c in con.execute(f"DESCRIBE SELECT * FROM read_parquet('{osm_path}')").fetchall()}
    sites = [f'"{c}"' for c in ("website", "contact:website") if c in columns]
    website = f"coalesce({', '.join(sites)}, NULL)" if sites else "NULL"
    found = con.execute(f"""
        WITH osm AS (
            SELECT osm_type, osm_id, lat, lon, wikidata, opening_hours,
                   coalesce(phone, "contact:phone") AS phone, {website} AS website,
                   coalesce(tags['check_date:opening_hours'], tags['check_date']) AS check_date,
                   list_transform(list_filter([name, name_ja, name_ko, name_en], lambda x: x IS NOT NULL),
                       lambda x: lower(regexp_replace(nfc_normalize(x), '[^\\p{{L}}\\p{{N}}]', '', 'g'))) AS keys
            FROM read_parquet('{osm_path}')
            WHERE opening_hours IS NOT NULL OR phone IS NOT NULL OR "contact:phone" IS NOT NULL
               OR {website} IS NOT NULL
        ),
        -- 이름 키가 같은 쌍과 같은 Wikidata 항목인 쌍만 고른 뒤 거리를 잰다. 좌표 상자로 먼저 이으면 밀집 지역에서 쌍이 폭증한다.
        pairs AS (
            SELECT t.place_id, o.osm_type, o.osm_id
            FROM (SELECT place_id, lat, lon, unnest(keys) AS k FROM osm_targets) t
            JOIN (SELECT osm_type, osm_id, lat, lon, unnest(keys) AS k FROM osm) o
              ON o.k = t.k AND abs(o.lat - t.lat) <= {_OSM_BOX_DEG} AND abs(o.lon - t.lon) <= {_OSM_BOX_DEG}
            UNION
            SELECT t.place_id, o.osm_type, o.osm_id FROM osm_targets t JOIN osm o
              ON o.wikidata = t.qid AND abs(o.lat - t.lat) <= {_OSM_BOX_DEG} AND abs(o.lon - t.lon) <= {_OSM_BOX_DEG}
        )
        SELECT t.place_id, o.osm_type, o.osm_id, o.opening_hours, o.phone, o.check_date, o.website,
               list_max(list_transform(t.keys, x -> len(x))) AS longest,
               t.qid IS NOT NULL AND o.wikidata = t.qid AS same_qid,
               len(list_intersect(o.keys, t.keys)) > 0 AS same_name,
               t.phone, 6371000 * 2 * asin(sqrt(pow(sin(radians(o.lat - t.lat) / 2), 2)
                   + cos(radians(t.lat)) * cos(radians(o.lat)) * pow(sin(radians(o.lon - t.lon) / 2), 2))) AS meters
        FROM pairs p JOIN osm_targets t ON t.place_id = p.place_id JOIN osm o ON o.osm_type = p.osm_type AND o.osm_id = p.osm_id
    """).fetchall()
    best = {}
    for place_id, osm_type, osm_id, hours, phone, check_date, website, longest, same_qid, same_name, own_phone, meters in found:
        same_phone = bool(own_phone) and _digits(phone) == own_phone
        name_reach = OSM_DISTINCT_NAME_METERS if (longest or 0) >= DISTINCT_NAME_CHARS else OSM_SAME_NAME_METERS
        if same_qid and meters <= OSM_SAME_QID_METERS:
            basis = "osm_wikidata"
        elif same_name and meters <= name_reach:
            basis = "osm_name"
        elif same_name and same_phone and meters <= OSM_NAME_PHONE_METERS:
            basis = "osm_name_phone"
        else:
            continue
        if place_id not in best or meters < best[place_id][-1]:
            best[place_id] = (place_id, f"osm:{osm_type}/{osm_id}", hours, phone, check_date, basis, website, meters)
    return [row[:-1] for row in best.values()]


KAKAO_LOCAL_URL = "https://dapi.kakao.com/v2/local/search/keyword.json"
# 카카오 장소의 같은 이름이 이 거리 안이면 같은 장소다. 지도 좌표와 우리 좌표는 출처가 달라 수십 m 어긋난다.
KAKAO_SAME_NAME_METERS = 100
KAKAO_SEARCH_RADIUS_M = 300


def kakao_local(target, fetch):
    """카카오 로컬 검색에서 같은 이름·100m 안 장소. (전화, 카카오 장소 id) 또는 None."""
    lat, lon = target.get("latitude"), target.get("longitude")
    if lat is None or lon is None or not target.get("name"):
        return None
    params = {"query": target.get("name_ko") or target["name"], "x": float(lon), "y": float(lat),
              "radius": KAKAO_SEARCH_RADIUS_M, "sort": "distance", "size": 5}
    names = [n.strip() for n in (target.get("name"), target.get("name_ko")) if n]
    for d in fetch(KAKAO_LOCAL_URL + "?" + urllib.parse.urlencode(params)).get("documents", []):
        if int(d.get("distance") or 10 ** 6) <= KAKAO_SAME_NAME_METERS and _same_or_branch(d.get("place_name"), names):
            return (d.get("phone") or None), d.get("id")
    return None


def _same_or_branch(kakao_name, names):
    """이름이 같거나, 우리 이름 뒤에 지점 낱말 하나("탄방점"·"본점")만 붙었으면 같은 가게다. 낱말이 더 붙으면 다른 매장·시설이다."""
    kakao_name = (kakao_name or "").strip()
    for name in names:
        if name_key(kakao_name) == name_key(name):
            return True
        rest = kakao_name[len(name):].strip() if kakao_name.startswith(name) else None
        if rest and " " not in rest and rest.endswith("점"):
            return True
    return False


def _digits(phone):
    digits = "".join(ch for ch in phone or "" if ch.isdigit())
    return digits[-9:] if len(digits) >= 9 else None


def from_wikivoyage(con, targets, listing_paths):
    qids = [(t["id"], t["wikidata_id"]) for t in targets if t.get("wikidata_id")]
    if not qids or not listing_paths:
        return []
    con.execute("CREATE OR REPLACE TEMP TABLE web_qids (place_id BIGINT, qid VARCHAR)")
    con.executemany("INSERT INTO web_qids VALUES (?, ?)", qids)
    files = ", ".join(f"'{p}'" for p in listing_paths)
    return [(p, u, "wikivoyage") for p, u in con.execute(f"""
        SELECT q.place_id, l.url FROM web_qids q JOIN read_parquet([{files}]) l ON l.wikidata = q.qid
        WHERE l.url IS NOT NULL AND l.url LIKE 'http%'""").fetchall()]


# 원천 id로 이어 두지 않은 스냅샷(한국 Overture)은 같은 이름이 이 거리 안이면 같은 장소로 본다.
SNAPSHOT_SAME_NAME_METERS = 100


def from_overture_names(con, targets, overture_path):
    """Overture 스냅샷에서 이름이 같고 SNAPSHOT_SAME_NAME_METERS 안인 장소의 홈페이지·전화.
    [(place_id, "overture:<id>", website, phone)]이고 장소마다 가장 가까운 하나다. place_source_refs로 이어 둔 나라는 from_snapshots가 맡는다."""
    rows = [(t["id"], float(t["latitude"]), float(t["longitude"]),
             [k for k in {name_key(t.get("name")), name_key(t.get("name_ko")), name_key(_BRACKETS.sub("", t.get("name") or ""))}
              if len(k) >= 2])
            for t in targets if t.get("latitude") is not None and t.get("longitude") is not None]
    if not rows or not overture_path:
        return []
    con.execute("CREATE OR REPLACE TEMP TABLE ov_targets (place_id BIGINT, lat DOUBLE, lon DOUBLE, keys VARCHAR[])")
    con.executemany("INSERT INTO ov_targets VALUES (?, ?, ?, ?)", rows)
    found = con.execute(f"""
        WITH ov AS (
            SELECT id, (bbox.ymin + bbox.ymax) / 2 AS lat, (bbox.xmin + bbox.xmax) / 2 AS lon,
                   websites[1] AS website, phones[1] AS phone,
                   lower(regexp_replace(nfc_normalize(names.primary), '[^\\p{{L}}\\p{{N}}]', '', 'g')) AS k
            FROM read_parquet('{overture_path}')
            WHERE (websites IS NOT NULL AND len(websites) > 0) OR (phones IS NOT NULL AND len(phones) > 0)
        )
        SELECT t.place_id, ov.id, ov.website, ov.phone,
               6371000 * 2 * asin(sqrt(pow(sin(radians(ov.lat - t.lat) / 2), 2)
                   + cos(radians(t.lat)) * cos(radians(ov.lat)) * pow(sin(radians(ov.lon - t.lon) / 2), 2))) AS meters
        FROM (SELECT DISTINCT place_id, lat, lon, unnest(keys) AS k FROM ov_targets) t JOIN ov
          ON ov.k = t.k AND abs(ov.lat - t.lat) <= {_OSM_BOX_DEG} AND abs(ov.lon - t.lon) <= {_OSM_BOX_DEG}
    """).fetchall()
    best = {}
    for place_id, record, website, phone, meters in found:
        if meters <= SNAPSHOT_SAME_NAME_METERS and (place_id not in best or meters < best[place_id][-1]):
            best[place_id] = (place_id, f"overture:{record}", website, phone, meters)
    return [row[:-1] for row in best.values()]


def wikipedia_titles(targets, lang, fetch=None):
    """{place_id: lang 위키백과 문서 제목}. 사진 없는 장소의 문서 대표 그림을 찾을 때 쓴다."""
    by_qid = {}
    for t in targets:
        if t.get("wikidata_id"):
            by_qid.setdefault(t["wikidata_id"], []).append(t["id"])
    qids = sorted(by_qid)
    out = {}
    for i in range(0, len(qids), WIKIDATA_BATCH):
        query = ("SELECT ?item ?title WHERE { VALUES ?item { " + " ".join(f"wd:{q}" for q in qids[i:i + WIKIDATA_BATCH]) +
                 f" }} ?a schema:about ?item ; schema:isPartOf <https://{lang}.wikipedia.org/> ; schema:name ?title }}")
        for binding in (fetch or _sparql)(query):
            for place_id in by_qid.get(binding["item"]["value"].rsplit("/", 1)[-1], []):
                out[place_id] = binding["title"]["value"]
    return out


def wikivoyage_facts(con, targets, listing_paths):
    """같은 Wikidata 항목 목록 줄의 영업시간·요금 글. [(place_id, "wikivoyage:<언어판>:<기사>", hours, price, lastedit)].
    공동 편집 여행 안내라 참고 수준이고, 마지막 편집 날짜로 낡은 값을 가린다."""
    qids = [(t["id"], t["wikidata_id"]) for t in targets if t.get("wikidata_id")]
    if not qids or not listing_paths:
        return []
    con.execute("CREATE OR REPLACE TEMP TABLE wv_qids (place_id BIGINT, qid VARCHAR)")
    con.executemany("INSERT INTO wv_qids VALUES (?, ?)", qids)
    files = ", ".join(f"'{p}'" for p in listing_paths)
    columns = {c[0] for c in con.execute(f"DESCRIBE SELECT * FROM read_parquet([{files}], union_by_name = true)").fetchall()}
    if "hours" not in columns:
        return []
    return con.execute(f"""
        SELECT q.place_id, 'wikivoyage:' || l.wiki || ':' || l.page_title, l.hours, l.price, l.lastedit
        FROM wv_qids q JOIN read_parquet([{files}], union_by_name = true) l ON l.wikidata = q.qid
        WHERE l.hours IS NOT NULL OR l.price IS NOT NULL""").fetchall()


def from_wikidata(targets, fetch=None):
    """공식 웹사이트(P856). 항목마다 여러 개면 모두 후보로 둔다."""
    by_qid = {}
    for t in targets:
        if t.get("wikidata_id"):
            by_qid.setdefault(t["wikidata_id"], []).append(t["id"])
    qids = sorted(by_qid)
    out = []
    for i in range(0, len(qids), WIKIDATA_BATCH):
        chunk = qids[i:i + WIKIDATA_BATCH]
        query = ("SELECT ?item ?site WHERE { VALUES ?item { " + " ".join(f"wd:{q}" for q in chunk) +
                 " } ?item wdt:P856 ?site . }")
        for binding in (fetch or _sparql)(query):
            qid = binding["item"]["value"].rsplit("/", 1)[-1]
            for place_id in by_qid.get(qid, []):
                out.append((place_id, binding["site"]["value"], "wikidata"))
    return out


def english_names(targets, fetch=None):
    """Wikidata 영어 라벨. 공용 사진 파일 이름·영어 공식 페이지를 맞출 때 쓴다(Overture 일본 행에는 영어 이름이 없다)."""
    return wikidata_labels([t for t in targets if not t.get("name_en")], "en", fetch)


def wikidata_labels(targets, lang, fetch=None):
    """{place_id: Wikidata lang 라벨}. 일본 장소 이름이 영어로만 적힌 경우 현지어 검색어를 만들 때도 쓴다."""
    by_qid = {}
    for t in targets:
        if t.get("wikidata_id"):
            by_qid.setdefault(t["wikidata_id"], []).append(t["id"])
    qids = sorted(by_qid)
    out = {}
    for i in range(0, len(qids), WIKIDATA_BATCH):
        chunk = qids[i:i + WIKIDATA_BATCH]
        query = ("SELECT ?item ?label WHERE { VALUES ?item { " + " ".join(f"wd:{q}" for q in chunk) +
                 f' }} ?item rdfs:label ?label . FILTER(lang(?label) = "{lang}") }}')
        for binding in (fetch or _sparql)(query):
            qid = binding["item"]["value"].rsplit("/", 1)[-1]
            for place_id in by_qid.get(qid, []):
                out[place_id] = binding["label"]["value"]
    return out


def phones_from_snapshots(con, overture_path=None, fsq_path=None):
    """web_refs(from_snapshots가 만든 표)의 원천 행 전화번호. 검색어와 페이지 확인(전화번호 일치)에 쓴다."""
    out = []
    if overture_path:
        out += [(p, "overture", r, ph) for p, r, ph in con.execute(f"""
            SELECT r.place_id, r.record, o.phones[1] FROM web_refs r JOIN read_parquet('{overture_path}') o
              ON r.source = 'overture' AND o.id = r.record WHERE len(o.phones) > 0""").fetchall()]
    if fsq_path:
        out += [(p, "fsq", r, ph) for p, r, ph in con.execute(f"""
            SELECT r.place_id, r.record, f.tel FROM web_refs r JOIN read_parquet('{fsq_path}') f
              ON r.source = 'fsq' AND f.fsq_place_id = r.record WHERE f.tel IS NOT NULL""").fetchall()]
    seen, unique = set(), []
    for row in out:
        if row[0] not in seen:
            seen.add(row[0])
            unique.append(row)
    return unique


def normalized(found, host_kinds):
    """(place_id, 정규화 주소, 종류, 찾은 곳). 같은 장소·주소는 먼저 찾은 곳 하나만 남긴다."""
    out, seen = [], set()
    for place_id, url, by in found:
        url = canonical(url)
        if not url or (place_id, url) in seen:
            continue
        kind = host_kinds.kind(url)
        if not kind:
            continue
        seen.add((place_id, url))
        out.append((place_id, url, kind, by))
    return out


def _sparql(query):
    body = urllib.parse.urlencode({"query": query, "format": "json"}).encode()
    request = urllib.request.Request(WDQS_ENDPOINT, data=body, headers={
        "User-Agent": USER_AGENT, "Accept": "application/sparql-results+json",
        "Content-Type": "application/x-www-form-urlencoded"})
    for attempt in range(3):
        try:
            with urllib.request.urlopen(request, timeout=60) as r:
                return json.loads(r.read())["results"]["bindings"]
        except Exception:  # noqa: BLE001 - 다음 시도에서 다시 묻는다
            time.sleep(5 * 2 ** attempt)
    return []


