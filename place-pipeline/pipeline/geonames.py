"""
GeoNames 국가 덤프(CC.txt) → 여행지 후보 CSV. 인구로 거르지 않고 작은 마을·섬·공원·산·호수·해안도 넣는다.
후보는 데이터를 확보·검증하기 전까지 CANDIDATE로만 들어가고, 일정 생성에는 쓰지 않는다.
덤프 형식: https://download.geonames.org/export/dump/readme.txt (탭 구분 19열)
"""
import csv
import re

# GeoNames feature code → 여행지 종류. 개별 장소(사찰·성)는 여행지가 아니라 장소 데이터라 넣지 않는다.
KIND_BY_CODE = {
    **{c: "town" for c in ("PPL", "PPLA", "PPLA2", "PPLA3", "PPLA4", "PPLA5", "PPLC", "PPLCD", "PPLG", "PPLL",
                          "PPLF", "PPLR", "PPLS")},
    "ISL": "island", "ISLS": "island", "ATOL": "island",
    "PRK": "park", "RESN": "park", "RES": "park", "RESF": "park", "RESW": "park",
    "CST": "coast", "BAY": "coast", "BAYS": "coast", "CAPE": "coast", "PEN": "coast",
    "MT": "mountain", "MTS": "mountain", "VLC": "mountain", "PK": "mountain",
    "VAL": "valley", "GRGE": "valley",
    "LK": "lake", "LKS": "lake", "LKC": "lake", "LKSC": "lake",
    "SPNT": "hot_spring",
}

_HANGUL = re.compile(r"[가-힣]")
MAX_ALIASES = 20

COLUMNS = ("destination_key", "country", "kind", "name", "name_ko", "aliases", "latitude", "longitude",
           "population", "admin1", "source", "source_id")


def parse_line(line):
    """덤프 한 줄 → 후보 dict, 여행지 종류가 아니면 None."""
    f = line.rstrip("\n").split("\t")
    if len(f) < 19:
        return None
    kind = KIND_BY_CODE.get(f[7])
    if kind is None:
        return None
    alternates = [a for a in f[3].split(",") if a] if f[3] else []
    hangul = [a for a in alternates if _HANGUL.search(a)]
    aliases = [a for a in alternates if a != f[1]][:MAX_ALIASES]
    return {
        "destination_key": f"{f[8]}:gn:{f[0]}",
        "country": f[8],
        "kind": kind,
        "name": f[1],
        "name_ko": hangul[0] if hangul else "",
        "aliases": "|".join(a.replace("|", " ") for a in aliases),
        "latitude": f[4],
        "longitude": f[5],
        "population": f[14] or "0",
        "admin1": f[10],
        "source": "geonames",
        "source_id": f[0],
    }


def convert(dump_paths, out_path):
    """@return 종류별 행 수"""
    counts = {}
    with open(out_path, "w", encoding="utf-8", newline="") as out:
        w = csv.DictWriter(out, fieldnames=COLUMNS)
        w.writeheader()
        for path in dump_paths:
            with open(path, encoding="utf-8") as f:
                for line in f:
                    row = parse_line(line)
                    if row is None:
                        continue
                    w.writerow(row)
                    counts[row["kind"]] = counts.get(row["kind"], 0) + 1
    return counts


ADMIN1_GRID_DEGREES = 0.1


def admin1_regions(con, rows, dump_paths, table="admin1_regions", key="rid"):
    """rows(key, lat, lon, country)의 광역(일본 도도부현·한국 시도). 좌표에서 가장 가까운 GeoNames 거주지·행정 지점의
    광역 코드다(0.1도 칸과 이웃 칸만 본다, 먼 바다 위 행은 결과에 없다). 결과: key, admin1, admin1_name, admin1_key(CC:adm1:코드)."""
    files = ", ".join(f"'{p}'" for p in dump_paths)
    con.execute(f"""
        CREATE OR REPLACE TEMP TABLE gn_points AS
        SELECT column08 AS country, column10 AS admin1, column06 AS cls, column07 AS code, column02 AS name,
               CAST(column04 AS DOUBLE) AS lat, CAST(column05 AS DOUBLE) AS lon, TRY_CAST(column14 AS BIGINT) AS pop
        FROM read_csv([{files}], delim='\\t', header=false, quote='', all_varchar=true, null_padding=true)""")
    con.execute("""
        CREATE OR REPLACE TEMP TABLE gn_admin1 AS
        SELECT country, admin1, arg_max(name, coalesce(pop, 0)) AS admin1_name FROM gn_points WHERE code = 'ADM1'
        GROUP BY 1, 2""")
    g = ADMIN1_GRID_DEGREES
    con.execute(f"""
        CREATE OR REPLACE TEMP TABLE gn_anchors AS
        SELECT country, admin1, lat, lon, CAST(floor(lat / {g}) AS INT) AS gy, CAST(floor(lon / {g}) AS INT) AS gx
        FROM gn_points WHERE cls IN ('P', 'A') AND admin1 IS NOT NULL AND admin1 NOT IN ('', '00')""")
    con.execute(f"""
        CREATE OR REPLACE TEMP TABLE {table} AS
        WITH p AS (SELECT {key}, country, lat, lon, CAST(floor(lat / {g}) AS INT) AS gy,
                          CAST(floor(lon / {g}) AS INT) AS gx FROM {rows}),
        cells AS (
            SELECT p.*, p.gy+dy AS match_y, p.gx+dx AS match_x
            FROM p CROSS JOIN (VALUES (-1), (0), (1)) y(dy) CROSS JOIN (VALUES (-1), (0), (1)) x(dx)
        ),
        near AS (
            SELECT p.{key}, p.country, arg_min(a.admin1, struct_pack(
                distance := (a.lat - p.lat) ^ 2 + ((a.lon - p.lon) * cos(radians(p.lat))) ^ 2,
                admin := a.admin1)) AS admin1
            FROM cells p JOIN gn_anchors a ON a.country = p.country AND a.gy = p.match_y AND a.gx = p.match_x
            GROUP BY 1, 2)
        SELECT n.{key}, n.admin1, m.admin1_name, n.country || ':adm1:' || n.admin1 AS admin1_key
        FROM near n LEFT JOIN gn_admin1 m USING (country, admin1)""")
    return table
