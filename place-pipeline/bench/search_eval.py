"""
일반 검색으로 장소 공식 사이트를 찾는 성공률. 정답은 원천 데이터(Overture·FSQ·Wikidata·OSM)가 준 주소 중 받은 페이지가
이름으로 확인된 공식 사이트(place_web_sources CONFIRMED·OFFICIAL)다. 같은 장소를 이름+지역으로 검색해
  hit@k   : 정답 호스트가 상위 k개 결과에 있는 비율
  first   : 첫 번째 공식 사이트 후보(안내·SNS·위키 제외)가 정답 호스트인 비율
  wrong   : 첫 공식 후보가 정답이 아닌 비율(검색만으로 고르면 틀리는 몫. 실제 파이프라인은 받은 페이지로 다시 확인한다)
을 잰다. 검색 결과는 web_search_results에 남아 다시 돌려도 같은 질의를 보내지 않는다.

실행: .venv/bin/python bench/search_eval.py --dsn postgresql://... --country JP --limit 40 --out build/web/search-eval-jp.json
"""
import argparse
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from pipeline.web import search  # noqa: E402
from pipeline.web.hosts import HostKinds, canonical, host_of  # noqa: E402
from pipeline.web.run import _region_label  # noqa: E402
from pipeline.web.store import Store  # noqa: E402

TRUSTED = ("db", "overture", "fsq", "wikidata", "osm", "tourapi")


def truth(store, country, limit, seed):
    rows = store.conn.execute("""
        SELECT DISTINCT ON (p.id) p.id, p.name, p.address, p.region, p.country, p.place_role, coalesce(w.final_url, w.url)
        FROM place_web_sources s JOIN web_pages w ON w.id = s.page_id JOIN places p ON p.id = s.place_id
        WHERE p.country = %s AND s.status = 'CONFIRMED' AND s.kind = 'OFFICIAL' AND s.discovered_by = ANY(%s)
        ORDER BY p.id, s.match_score DESC""", (country, list(TRUSTED))).fetchall()
    rows.sort(key=lambda r: hash((r[0], seed)))
    return rows[:limit]


def evaluate(store, provider, rows, kinds, k=5):
    out = {"places": 0, "searched": 0, "blocked": 0, "hit@1": 0, f"hit@{k}": 0, "first_official_right": 0,
           "first_official_wrong": 0, "no_official_candidate": 0, "cases": []}
    for place_id, name, address, region, country, role, url in rows:
        query = search.query_for(name, _region_label({"country": country, "address": address, "region": region}))
        cached = store.cached_search(provider.name, query)
        if cached:
            results, status = cached
        else:
            results, status = provider.search(query)
            if status in ("OK", "EMPTY"):
                store.save_search(provider.name, query, results, status)
        out["places"] += 1
        if status not in ("OK", "EMPTY"):
            out["blocked"] += 1
            if provider.tripped:
                break
            continue
        out["searched"] += 1
        want = host_of(url)
        hosts = [host_of(canonical(r["url"]) or "") for r in results]
        if hosts[:1] == [want]:
            out["hit@1"] += 1
        if want in hosts[:k]:
            out[f"hit@{k}"] += 1
        official = [h for h, r in zip(hosts, results) if kinds.kind(canonical(r["url"]) or "") == "OFFICIAL"]
        if not official:
            out["no_official_candidate"] += 1
        elif official[0] == want:
            out["first_official_right"] += 1
        else:
            out["first_official_wrong"] += 1
        out["cases"].append({"id": place_id, "name": name, "role": role, "query": query, "want": want,
                             "got": hosts[:k]})
    return out


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dsn", required=True)
    parser.add_argument("--country", required=True)
    parser.add_argument("--limit", type=int, default=40)
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--interval", type=float, default=search.PROVIDER_INTERVAL_SECONDS)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    store = Store.connect(args.dsn)
    provider = search.PROVIDERS[search.COUNTRY_PROVIDER[args.country]](interval=args.interval)
    result = evaluate(store, provider, truth(store, args.country, args.limit, args.seed), HostKinds())
    result["provider_stats"] = provider.stats
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=1)
    print(json.dumps({k: v for k, v in result.items() if k != "cases"}, ensure_ascii=False))


if __name__ == "__main__":
    main()
