"""Compare held-out visit labels, ranking turnover and pgvector query plans without API calls."""
import argparse
from collections import Counter, defaultdict
import json
import os
from pathlib import Path
from statistics import median, quantiles
from time import perf_counter

import psycopg
from psycopg.rows import dict_row


FILTER = """
    WHERE p.country = %s AND p.active AND p.merged_into_id IS NULL AND p.embedding IS NOT NULL
      AND (p.latitude <> 0 OR p.longitude <> 0)
      AND p.place_role IS DISTINCT FROM 'NOT_VISITABLE'
      AND NOT EXISTS (SELECT 1 FROM place_quality_holds h WHERE h.place_id=p.id AND h.scope='vector')
"""
REGION = """ AND (p.region = %s OR p.id = ANY(ARRAY(
                 SELECT place_id FROM place_search_regions WHERE region = %s)))"""


def open_benchmark(dsn):
    conn = psycopg.connect(dsn, row_factory=dict_row)
    conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
    conn.execute("SET LOCAL statement_timeout='45s'")
    conn.execute("SET LOCAL max_parallel_workers_per_gather=0")
    conn.execute("SET LOCAL hnsw.ef_search=200")
    conn.execute("SET LOCAL hnsw.iterative_scan='relaxed_order'")
    conn.execute("SET LOCAL hnsw.max_scan_tuples=100000")
    return conn


def query_cases(conn, itinerary_path, country, limit):
    visits = defaultdict(set)
    for line in itinerary_path.read_text(encoding="utf-8").splitlines():
        steps = json.loads(line)["steps"]
        ids = {item["placeId"] for item in steps if item.get("placeId", 0) and item["placeId"] > 0}
        for place_id in ids:
            visits[place_id].update(ids - {place_id})
    rows = conn.execute("""
        SELECT id,name,region,place_role,embedding::text AS vector FROM places
        WHERE id=ANY(%s) AND country=%s AND active AND merged_into_id IS NULL
          AND embedding IS NOT NULL AND nullif(region,'') IS NOT NULL
          AND place_role IS DISTINCT FROM 'NOT_VISITABLE'
        ORDER BY md5(id::text)
    """, (list(visits), country)).fetchall()
    by_id = {row["id"]: row for row in rows}
    cases = []
    for seed in rows[:limit]:
        # Labels are other visits in a recorded itinerary in the same region and role.
        labels = sorted(other for other in visits[seed["id"]] if other in by_id
                        and by_id[other]["region"] == seed["region"]
                        and seed["place_role"] is not None and by_id[other]["place_role"] == seed["place_role"])
        cases.append((seed, labels))
    return cases


def query(conn, country, cases, repeats, region_scoped):
    plans, timings, answers = Counter(), [], {}
    sizes = {r["region"]: r["n"] for r in conn.execute("""
        SELECT region,count(*) AS n FROM places WHERE active AND embedding IS NOT NULL
        GROUP BY region
    """)}
    for seed, labels in cases:
        exact = region_scoped and 0 < sizes.get(seed["region"], 0) < 30000
        distance = "(p.embedding <=> %s::halfvec)+0" if exact else "p.embedding <=> %s::halfvec"
        stmt = "SELECT p.id,p.name,p.region,p.place_role FROM places p" + FILTER
        params = [country]
        if region_scoped:
            stmt += REGION
            params += [seed["region"], seed["region"]]
        stmt += " AND p.id <> %s ORDER BY " + distance + " LIMIT 5"
        params += [seed["id"], seed["vector"]]
        plan = conn.execute("EXPLAIN (FORMAT JSON) " + stmt, params).fetchone()["QUERY PLAN"][0]["Plan"]
        plans["hnsw" if "idx_places_embedding_hnsw" in json.dumps(plan) else "non_hnsw"] += 1
        conn.execute(stmt, params).fetchall()
        for _ in range(repeats):
            started = perf_counter()
            top = conn.execute(stmt, params).fetchall()
            timings.append((perf_counter() - started) * 1000)
        answers[seed["id"]] = {"query": seed["name"], "region": seed["region"], "labeled_ids": labels, "top": top}
    return {"p50_ms": round(median(timings), 2), "p95_ms": round(quantiles(timings, n=20)[18], 2),
            "plans": dict(plans), "answers": answers}


def metadata(conn):
    return conn.execute("""
        SELECT current_setting('server_version') AS server,
               (SELECT extversion FROM pg_extension WHERE extname='vector') AS pgvector,
               pg_get_indexdef(to_regclass('idx_places_embedding_hnsw')) AS index_ddl,
               pg_relation_size(to_regclass('idx_places_embedding_hnsw')) AS index_bytes
    """).fetchone()


def measure(base, candidate, country, cases, repeats, scoped):
    previous = query(base, country, cases, repeats, scoped)
    new = query(candidate, country, cases, repeats, scoped)
    turnover, recalls, loss = [], defaultdict(list), Counter()
    for query_id, row in previous["answers"].items():
        old_ids = {item["id"] for item in row["top"]}
        new_ids = {item["id"] for item in new["answers"][query_id]["top"]}
        if old_ids:
            turnover.append(len(old_ids & new_ids) / len(old_ids))
        for side, ids in (("baseline", old_ids), ("candidate", new_ids)):
            labels = set(row["labeled_ids"])
            if labels:
                recalls[side].append(len(ids & labels) / len(labels))
        lost_ids = old_ids - new_ids
        state = {r["id"]: r for r in candidate.execute("""
            SELECT id,active,merged_into_id,place_role,embedding IS NOT NULL AS embedded,
                   EXISTS(SELECT 1 FROM place_quality_holds h WHERE h.place_id=p.id AND h.scope='vector') AS held
            FROM places p WHERE id=ANY(%s)
        """, (list(lost_ids),))}
        for item in lost_ids:
            place = state.get(item)
            if place is None:
                loss["archived_outside_database"] += 1
            elif not place["active"]:
                loss["now_inactive"] += 1
            elif place["merged_into_id"] or not place["embedded"] or place["held"] or place["place_role"] == "NOT_VISITABLE":
                loss["not_vector_eligible"] += 1
            else:
                loss["still_eligible_rank_changed"] += 1
    return {"baseline": previous, "candidate": new,
            "overlap_at_5": round(sum(turnover) / len(turnover), 4) if turnover else None,
            "lost_previous_results": dict(loss),
            "itinerary_label_recall_at_5": {side: round(sum(values) / len(values), 4)
            for side, values in recalls.items()},
            "itinerary_labeled_queries": len(recalls["baseline"])}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--itineraries", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--country", default="KR")
    parser.add_argument("--queries", default=24, type=int)
    parser.add_argument("--repeats", default=3, type=int)
    args = parser.parse_args()
    with open_benchmark(os.environ["PLACE_BENCH_BASE_DSN"]) as base, open_benchmark(
            os.environ["PLACE_BENCH_CANDIDATE_DSN"]) as candidate:
        cases = query_cases(base, args.itineraries, args.country, args.queries)
        if not cases:
            raise ValueError("no previously recorded itinerary places have query vectors")
        result = {"queries": len(cases), "baseline": metadata(base), "candidate": metadata(candidate),
                  "regional": measure(base, candidate, args.country, cases, args.repeats, True),
                  "countrywide": measure(base, candidate, args.country, cases, args.repeats, False)}
    args.out.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(args.out)


if __name__ == "__main__":
    main()
