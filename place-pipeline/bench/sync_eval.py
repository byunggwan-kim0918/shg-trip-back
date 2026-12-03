"""
카탈로그 → DB 동기화 판정(pipeline.sync)의 독립 검증. LLM·유료 호출 없음.

  sample : 동기화 dry-run의 판정(distinct·hold·linked)별로 카탈로그 행을 층화 추출해, 행마다 주변 RADIUS_METERS 안 DB 장소(이름·한국어
           이름·분류·주소·전화·거리)를 붙인 라벨용 JSONL과 판정 표(별도 파일)를 쓴다. 라벨 파일에는 시스템 판정을 넣지 않는다.
  score  : 사람이 붙인 라벨(same:<장소 id> | part:<장소 id> | new | unsure)과 판정을 견준다.
           중복 적재 방지율 = 실제 같은 장소인 행 가운데 판정이 막은(hold·linked) 비율
           잘못된 제외율   = 실제 새 장소인 행 가운데 판정이 막은(hold·linked) 비율
           잘못된 연결     = linked인데 라벨이 다른 장소·새 장소인 행
           적재 기준       = 위 두 비율을 판정이 아니라 실제 적재 여부(선정 기준·지명도 보류·지역까지 거친 sync.select_new)로 다시 잰 값

실행: python bench/sync_eval.py sample --country KR --per-status 60 --out build/eval/sync-kr
      python bench/sync_eval.py score --dir build/eval/sync-kr
      python bench/sync_eval.py rescore --country KR --dir build/eval/sync-kr   (규칙을 바꾼 뒤 같은 표본·라벨로 다시 채점)
"""
import argparse
import json
import os
import random
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from pipeline import catalog, countries, sync  # noqa: E402

RADIUS_METERS = 300
SEED = 20261130


def _judged(code):
    """지금 규칙으로 dry-run 판정을 만든 DuckDB 연결과 판 폴더."""
    import psycopg
    config = countries.load(code)
    version_dir = catalog.current(code)
    conn = psycopg.connect(os.environ[config.database["dsn_env"]], autocommit=True)
    con = sync._connect(config.raw.get("build"))
    with tempfile.TemporaryDirectory() as tmp:
        sync._load_db(conn, con, code, tmp)
    con.execute(f"CREATE TABLE pool AS SELECT * FROM read_parquet('{version_dir}/pool.parquet')")
    con.execute(f"CREATE TABLE cat AS SELECT * FROM read_parquet('{catalog.catalog_file(version_dir, code)}')")
    sync._link(conn, con, code, dry_run=True)
    sync._classify(con)
    sync.select_new(con, config)
    return con, version_dir


def _decision(con, ref):
    judgment = con.execute("SELECT status, linked_places FROM judged WHERE source_ref = ?", [ref]).fetchone()
    status, linked = judgment or ("not_in_catalog", [])
    loaded = con.execute("SELECT count(*) FROM new_rows WHERE source_ref = ? AND db_region IS NOT NULL", [ref]).fetchone()[0]
    return {"status": status, "linked_place": linked[0] if status == "linked" else None,
            "loaded": bool(loaded)}


def rescore(code, out_dir):
    """같은 표본(source_ref)의 판정을 지금 규칙으로 다시 내고 같은 라벨로 채점한다. 이전 판정은 decisions-<n>.json으로 남긴다."""
    path = os.path.join(out_dir, "decisions.json")
    decisions = _read(path)
    con, _ = _judged(code)
    for d in decisions.values():
        d.update(_decision(con, d["source_ref"]))
    n = len([f for f in os.listdir(out_dir) if f.startswith("decisions-")])
    os.replace(path, os.path.join(out_dir, f"decisions-{n}.json"))
    with open(path, "w", encoding="utf-8") as f:
        json.dump(decisions, f, ensure_ascii=False, indent=1)
    return score(out_dir)


def _read(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def _nearby(con, ref, lat, lon):
    # 연결된 장소가 표본 반경 밖이거나 사람이 많은 지역의 열세 번째 후보여도 라벨러가 대조할 수 있어야 한다.
    return con.execute("""
        WITH linked AS (SELECT unnest(linked_places) AS id FROM judged WHERE source_ref = ?),
             candidates AS (
                 SELECT id, name, nullif(name_ko, '') AS name_ko, category, nullif(address, '') AS address,
                        nullif(phone, '') AS phone, id IN (SELECT id FROM linked) AS linked,
                        2 * 6371000 * asin(sqrt(pow(sin(radians(latitude - ?) / 2), 2) + cos(radians(?))
                          * cos(radians(latitude)) * pow(sin(radians(longitude - ?) / 2), 2))) AS meters
                 FROM db WHERE (NOT merged AND abs(latitude - ?) <= ?) OR id IN (SELECT id FROM linked))
        SELECT id, name, name_ko, category, address, phone, round(meters)::INT
        FROM candidates WHERE meters <= ? OR linked
        QUALIFY row_number() OVER (ORDER BY meters, id) <= 12 OR linked
        ORDER BY meters, id""", [ref, lat, lat, lon, lat, RADIUS_METERS / 111_000, RADIUS_METERS]).fetchall()


def sample(code, per_status, out_dir):
    con, version_dir = _judged(code)
    rows = []
    for status in ("distinct", "hold", "linked"):
        picked = con.execute(f"""
            SELECT j.source_ref, j.status, c.name, c.name_ko, c.category, c.address, c.latitude, c.longitude, c.role, c.outcome
            FROM judged j JOIN cat c USING (source_ref) WHERE j.status = '{status}' AND c.outcome = 'recommend'
            ORDER BY hash(source_ref || '{SEED}') LIMIT {per_status}""").fetchall()
        rows += picked
    random.Random(SEED).shuffle(rows)
    os.makedirs(out_dir, exist_ok=True)
    with open(os.path.join(out_dir, "items.jsonl"), "w", encoding="utf-8") as items, \
            open(os.path.join(out_dir, "decisions.json"), "w", encoding="utf-8") as decisions:
        truth = {}
        for i, (ref, status, name, name_ko, category, address, lat, lon, role, outcome) in enumerate(rows):
            near = _nearby(con, ref, lat, lon)
            item = {"id": i, "candidate": {"name": name, "name_ko": name_ko, "category": category, "address": address,
                                           "role": role},
                    "nearby_db_places": [{"place_id": p, "name": n, "name_ko": k, "category": c, "address": a, "phone": ph,
                                          "meters": m} for p, n, k, c, a, ph, m in near]}
            items.write(json.dumps(item, ensure_ascii=False) + "\n")
            truth[i] = {"source_ref": ref, **_decision(con, ref)}
        json.dump(truth, decisions, ensure_ascii=False, indent=1)
    return {"items": len(rows), "version": os.path.basename(version_dir)}


def score(out_dir):
    """labels.json: {id: "same:<place_id>" | "part:<place_id>" | "new" | "unsure"}. part(한쪽이 다른 쪽의 일부)는 두 비율 밖에서 따로 센다."""
    decisions = _read(os.path.join(out_dir, "decisions.json"))
    labels = _read(os.path.join(out_dir, "labels.json"))
    counts, loaded = {}, {}
    wrong_links = []
    for key, decided in decisions.items():
        label = labels.get(key)
        if not label or label == "unsure" or label.startswith("part"):
            kind = "part" if label and label.startswith("part") else "unsure"
            counts[kind] = counts.get(kind, 0) + 1
            continue
        truth = "same" if label.startswith("same") else "new"
        blocked = decided["status"] != "distinct"
        counts[f"{truth}:{'blocked' if blocked else 'loaded'}"] = counts.get(f"{truth}:{'blocked' if blocked else 'loaded'}", 0) + 1
        if "loaded" in decided:
            key_ = f"{truth}:{'loaded' if decided['loaded'] else 'not_loaded'}"
            loaded[key_] = loaded.get(key_, 0) + 1
        if decided["status"] == "linked" and (truth == "new" or label.split(":")[-1] != str(decided["linked_place"])):
            wrong_links.append({"id": key, "label": label, "linked_place": decided["linked_place"]})
    same = counts.get("same:blocked", 0) + counts.get("same:loaded", 0)
    new = counts.get("new:blocked", 0) + counts.get("new:loaded", 0)
    return {"counts": counts,
            "duplicate_prevention": round(counts.get("same:blocked", 0) / same, 3) if same else None,
            "false_exclusion": round(counts.get("new:blocked", 0) / new, 3) if new else None,
            "loaded_counts": loaded,
            "duplicate_loaded": loaded.get("same:loaded", 0) if loaded else None,
            "new_loaded_share": round(loaded.get("new:loaded", 0) / new, 3) if new and loaded else None,
            "wrong_links": len(wrong_links), "wrong_link_examples": wrong_links[:10]}


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    s = sub.add_parser("sample")
    s.add_argument("--country", required=True)
    s.add_argument("--per-status", type=int, default=60)
    s.add_argument("--out", required=True)
    c = sub.add_parser("score")
    c.add_argument("--dir", required=True)
    r = sub.add_parser("rescore")
    r.add_argument("--country", required=True)
    r.add_argument("--dir", required=True)
    args = parser.parse_args()
    if args.command == "sample":
        result = sample(args.country, args.per_status, args.out)
    elif args.command == "rescore":
        result = rescore(args.country, args.dir)
    else:
        result = score(args.dir)
    print(json.dumps(result, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
