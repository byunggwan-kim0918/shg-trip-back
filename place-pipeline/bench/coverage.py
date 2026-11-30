"""
나라·광역(일본 도도부현, 한국 시도)·역할별 장소 수. 좌표를 가장 가까운 GeoNames 거주지의 광역 코드로 판정한다(0.1도 칸과 이웃 칸).
DB 장소(psql로 읽음)와 Parquet 카탈로그를 같은 기준으로 센다. 운영 DB에는 쓰지 않는다.

실행: .venv/bin/python bench/coverage.py --geonames build/geonames/JP.txt build/geonames/KR.txt \
        --db trip_prod1123 --catalog build/identity/catalog-v7/jp.parquet --out build/web/coverage.tsv
"""
import argparse
import os
import subprocess
import sys

import duckdb

ROLES = ("SIGHT", "ACTIVITY", "MARKET", "SHOPPING", "MEAL", "CAFE", "BAR", "LODGING", "TRANSIT", "NOT_VISITABLE")
# 카탈로그에는 역할이 없어 FSQ 대분류로 나눈다.
CATALOG_GROUPS = {
    "Landmarks and Outdoors": "SIGHT", "Arts and Entertainment": "SIGHT", "Dining and Drinking": "FOOD",
    "Travel and Transportation": "TRAVEL", "Retail": "SHOPPING", "Sports and Recreation": "ACTIVITY",
}


def load_geonames(con, paths):
    files = ", ".join(f"'{p}'" for p in paths)
    con.execute(f"""
        CREATE OR REPLACE TABLE gn AS
        SELECT column08 AS country, column10 AS admin1, column06 AS cls, column07 AS code, column01 AS name,
               CAST(column04 AS DOUBLE) AS lat, CAST(column05 AS DOUBLE) AS lon, TRY_CAST(column14 AS BIGINT) AS pop
        FROM read_csv([{files}], delim='\\t', header=false, quote='', all_varchar=true, null_padding=true)""")
    con.execute("""
        CREATE OR REPLACE TABLE admin1 AS
        SELECT country, admin1, arg_max(name, coalesce(pop, 0)) AS admin1_name FROM gn WHERE code = 'ADM1' GROUP BY 1, 2""")
    con.execute("""
        CREATE OR REPLACE TABLE anchors AS
        SELECT country, admin1, lat, lon, CAST(floor(lat * 10) AS INT) AS gy, CAST(floor(lon * 10) AS INT) AS gx
        FROM gn WHERE cls IN ('P', 'A') AND admin1 IS NOT NULL AND admin1 <> '00'""")


def assign(con, table):
    """table(id, country, lat, lon, ...) → table_admin(id, admin1_name)."""
    con.execute(f"""
        CREATE OR REPLACE TABLE {table}_admin AS
        WITH p AS (SELECT id, country, lat, lon, CAST(floor(lat * 10) AS INT) AS gy, CAST(floor(lon * 10) AS INT) AS gx
                   FROM {table}),
        near AS (
            SELECT p.id, a.admin1, (a.lat - p.lat) ^ 2 + ((a.lon - p.lon) * cos(radians(p.lat))) ^ 2 AS d
            FROM p JOIN anchors a ON a.country = p.country AND a.gy BETWEEN p.gy - 1 AND p.gy + 1
                                 AND a.gx BETWEEN p.gx - 1 AND p.gx + 1)
        SELECT p.id, p.country, coalesce(m.admin1_name, '(판정 못 함)') AS admin1
        FROM p LEFT JOIN (SELECT id, arg_min(admin1, d) AS admin1 FROM near GROUP BY 1) n USING (id)
        LEFT JOIN admin1 m ON m.country = p.country AND m.admin1 = n.admin1""")


def load_db(con, database, container="shg-trip-postgres"):
    sql = ("COPY (SELECT id, country, latitude, longitude, coalesce(place_role, '?') FROM places "
           "WHERE active AND merged_into_id IS NULL AND country IN ('JP', 'KR')) TO STDOUT WITH CSV")
    out = subprocess.run(["docker", "exec", container, "psql", "-U", "weShg", "-d", database, "-Atc", sql],
                         check=True, capture_output=True, text=True).stdout
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "build", "web", f"{database}-places.csv")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(out)
    con.execute(f"""CREATE OR REPLACE TABLE dbp AS SELECT column0 AS id, column1 AS country, column2 AS lat,
                    column3 AS lon, column4 AS role FROM read_csv('{path}', header=false)""")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--geonames", nargs="+", required=True)
    parser.add_argument("--db")
    parser.add_argument("--catalog")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    con = duckdb.connect(config={"memory_limit": "3GB", "threads": 2})
    load_geonames(con, args.geonames)
    rows = []
    if args.db:
        load_db(con, args.db)
        assign(con, "dbp")
        roles = ", ".join(f"count(*) FILTER (WHERE p.role = '{r}') AS {r.lower()}" for r in ROLES)
        rows += con.execute(f"""
            SELECT 'db' AS src, a.country, a.admin1, count(*) AS total, {roles}
            FROM dbp p JOIN dbp_admin a USING (id) GROUP BY 1, 2, 3 ORDER BY 2, 4 DESC""").fetchall()
    if args.catalog:
        con.execute(f"""CREATE OR REPLACE TABLE cat AS SELECT row_number() OVER () AS id, coalesce(country, 'JP') AS country,
                        latitude AS lat, longitude AS lon, split_part(category, ' > ', 1) AS top
                        FROM read_parquet('{args.catalog}')""")
        assign(con, "cat")
        cases = " ".join(f"WHEN '{k}' THEN '{v}'" for k, v in CATALOG_GROUPS.items())
        groups = ("SIGHT", "FOOD", "TRAVEL", "SHOPPING", "ACTIVITY")
        cols = ", ".join(f"count(*) FILTER (WHERE g = '{g}') AS {g.lower()}" for g in groups)
        rows += [r + (None,) * (len(ROLES) - len(groups)) for r in con.execute(f"""
            SELECT 'catalog', a.country, a.admin1, count(*), {cols}
            FROM (SELECT *, CASE top {cases} ELSE 'OTHER' END AS g FROM cat) c JOIN cat_admin a USING (id)
            GROUP BY 1, 2, 3 ORDER BY 2, 4 DESC""").fetchall()]
    header = ["src", "country", "admin1", "total"] + [r.lower() for r in ROLES]
    with open(args.out, "w", encoding="utf-8") as f:
        f.write("\t".join(header) + "\n")
        for r in rows:
            f.write("\t".join("" if v is None else str(v) for v in r) + "\n")
    summary = con.execute("""SELECT 'db', country, count(DISTINCT admin1) FILTER (WHERE admin1 <> '(판정 못 함)')
                             FROM dbp_admin GROUP BY 1, 2""").fetchall() if args.db else []
    print(summary, file=sys.stderr)


if __name__ == "__main__":
    main()
