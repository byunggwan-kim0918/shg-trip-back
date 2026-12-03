#!/usr/bin/env python3
"""Find cross-source identity candidates in completed core-rebuild Parquet files."""
import argparse
import json
from pathlib import Path
import sys

import duckdb


def audit(conn, catalog):
    # Equal provider keys were already reconciled. Exact names, category and distance only nominate reviews.
    return conn.execute("""
        WITH existing AS (
            SELECT source_ref, name_key, category, latitude, longitude
            FROM read_parquet(?) WHERE archive_place_id IS NOT NULL AND length(name_key) >= 3
        ), incoming AS (
            SELECT source_ref, name_key, category, latitude, longitude
            FROM read_parquet(?) WHERE archive_place_id IS NULL AND length(name_key) >= 3
        ), plausible AS (
            SELECT c.source_ref AS incoming_ref, p.source_ref AS existing_ref, c.category,
                   12742000 * asin(sqrt(least(1.0,
                      sin(radians(c.latitude - p.latitude) / 2)^2
                      + cos(radians(c.latitude)) * cos(radians(p.latitude))
                         * sin(radians(c.longitude - p.longitude) / 2)^2))) AS meters
            FROM incoming c JOIN existing p USING (name_key, category)
            WHERE abs(c.latitude - p.latitude) <= 0.00023
        ), neighbors AS (
            SELECT *, count(*) OVER (PARTITION BY incoming_ref) AS incoming_options,
                      count(*) OVER (PARTITION BY existing_ref) AS existing_options
            FROM plausible WHERE meters <= 25
        )
        SELECT category, count(*) FILTER (WHERE incoming_options=1 AND existing_options=1),
               count(*) FILTER (WHERE incoming_options>1 OR existing_options>1)
        FROM neighbors GROUP BY category ORDER BY category
    """, (str(catalog), str(catalog))).fetchall()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("catalog", type=Path, nargs="+")
    args = parser.parse_args()
    with duckdb.connect(config={"threads": 1, "memory_limit": "1GB"}) as conn:
        reports = {}
        for path in args.catalog:
            rows = audit(conn, path)
            reports[path.stem.upper()] = {
                "single_counterpart_pairs": sum(single for _, single, _ in rows),
                "ambiguous_pairs": sum(ambiguous for _, _, ambiguous in rows),
                "categories": dict((category, {"single_counterpart_pairs": single, "ambiguous_pairs": ambiguous})
                                   for category, single, ambiguous in rows),
            }
    json.dump(reports, sys.stdout, ensure_ascii=False, indent=2)
    print()


if __name__ == "__main__":
    main()
