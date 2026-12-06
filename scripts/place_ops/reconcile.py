"""생산 측 선정 목록, 전체 카탈로그, 격리 재적재 결과를 독립적으로 대조한다."""

import json
import re
import sys
import time
from pathlib import Path

import duckdb
from isolated import reader, report_bundle

LINKS = {
    "itinerary_steps": "place_id",
    "alternative_options": "place_id",
    "itineraries": "cover_place_id",
    "user_place_wishlists": "place_id",
}


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def inspect(root):
    start = time.monotonic()
    raw = (root / "manifest.json").read_bytes()
    m = json.loads(raw)
    code = m["country"]
    require(
        re.fullmatch("[A-Z]{2}", code)
        and code.lower() == root.name.removesuffix("-final")
        and m["mode"] == "isolated"
        and m["schema"] == 1,
        "격리 산출물 필요",
    )
    for part in [m["selection"], m["catalog"], *m["recovery"]]:
        name = part["name"]
        require(
            Path(name).name == name and report_bundle.checksum(root / name) == part["sha256"],
            "파일 해시 불일치",
        )
    require(
        m["selection"]["name"] == "selection.csv" and m["catalog"]["name"] == code.lower() + ".parquet",
        "국가 파일 불일치",
    )
    tick = time.monotonic()
    with duckdb.connect(config={"threads": 1, "memory_limit": "768MB"}) as con:
        con.execute(
            "CREATE TABLE plan AS SELECT id,selected,valid,enriched,embedded FROM read_csv_auto(?)",
            [str(root / "selection.csv")],
        )
        con.execute(
            "CREATE TABLE cat AS SELECT archive_place_id id,in_postgres_core core,country,source_ref,"
            "length(trim(name))>0 searchable FROM read_parquet(?)",
            [str(root / m["catalog"]["name"])],
        )
        rows, archived, refs, countries = con.execute(
            "SELECT count(*),count(id),count(distinct source_ref),count(*) FILTER(WHERE country IS DISTINCT FROM ?) FROM cat",
            [code],
        ).fetchone()
        require(
            rows == m["catalog"]["rows"] and archived == m["catalog"]["archived"] and countries == 0,
            "카탈로그 범위 불일치",
        )
        require(
            con.execute("""SELECT count(*) FROM (SELECT id,selected FROM plan WHERE valid) p
          FULL JOIN (SELECT id,core FROM cat WHERE id IS NOT NULL) c USING(id)
          WHERE p.id IS NULL OR c.id IS NULL OR selected IS DISTINCT FROM core""").fetchone()[0]
            == 0,
            "유효 장소 또는 선정 표시 불일치",
        )
        require(con.execute("SELECT count(distinct id) FROM cat").fetchone()[0] == archived, "중복 대표 ID")
        expect = con.execute("SELECT id,enriched,embedded FROM plan WHERE selected ORDER BY id").fetchall()
        read_s = time.monotonic() - tick
        tick = time.monotonic()
        with reader(m["database"]) as db:
            data = db.execute(f"""SELECT id,enriched_at IS NOT NULL,coalesce(vector_dims(embedding)=768 AND l2_norm(embedding)>0,false)
                   FROM places WHERE active AND merged_into_id IS NULL AND country='{code}' ORDER BY id""")
            actual = [(int(i), e == "t", v == "t") for i, e, v in (r.split("|") for r in data)]
            missing = db.execute(f"SELECT id FROM places WHERE country='{code}'")
            sizes = db.execute(
                "SELECT pg_table_size('places'),pg_indexes_size('places'),pg_database_size(current_database())"
            )[0]
            flyway = db.execute(
                "SELECT max(version::int),count(*),count(*) filter(where not success) FROM flyway_schema_history"
            )[0]
            orphans = {}
            for table, col in LINKS.items():
                if db.execute(f"SELECT to_regclass('{table}') IS NOT NULL") == ["f"]:
                    require(table not in m["user_refs"], "참조 테이블 누락")
                    continue
                count, bad, checksum = db.execute(f"""SELECT count(*), count(*) filter(where p.id is null),
                    md5(string_agg(r.id::text||':'||r.{col}::text, ',' order by r.id))
                    FROM {table} r LEFT JOIN places p ON p.id=r.{col} WHERE r.{col} IS NOT NULL""")[
                    0
                ].split("|")
                require(
                    m["user_refs"].get(table)
                    == dict(references=int(count), orphans=int(bad), checksum=checksum or None),
                    "사용자 참조 불일치",
                )
                orphans[table] = int(bad)
        db_s = time.monotonic() - tick
        require(
            len(expect) == m["selected"] == len(actual) and expect == actual,
            "선정 ID 또는 보강·임베딩 불일치",
        )
        require(
            sum(r[1] for r in actual) == m["selected_enriched"]
            and sum(r[2] for r in actual) == m["selected_embedded"],
            "집계 불일치",
        )
        count = con.execute(
            """SELECT count(*) FROM cat WHERE searchable AND NOT core AND id IS NOT NULL
                          AND id NOT IN (SELECT unnest(?::BIGINT[]))""",
            [[int(x) for x in missing]],
        ).fetchone()[0]
        require((root / "manifest.json").read_bytes() == raw, "실행 중 판 변경")
        return dict(
            country=code,
            scope=m["catalog_scope"],
            selected=len(actual),
            target=m["target"],
            archived=archived,
            duplicate_excess=rows - refs,
            rows=rows,
            absent_searchable=count,
            enriched=m["selected_enriched"],
            embedded=m["selected_embedded"],
            orphans=orphans,
            bytes=m["catalog"]["bytes"],
            table_index_db=sizes,
            flyway=flyway,
            read_s=read_s,
            db_s=db_s,
            elapsed=time.monotonic() - start,
            policy=m["policy_sha256"],
            catalog=m["catalog"]["sha256"],
            selection=m["selection"]["sha256"],
            source=m.get("input_catalog_sha256"),
            cutover=False,
        )


if __name__ == "__main__":
    for item in sorted(Path(sys.argv[1]).glob("??/manifest.json")):
        try:
            print(json.dumps(inspect(item.parent)), flush=True)
        except Exception as e:
            print(
                item.parent.name,
                type(e).__name__,
                str(e) if type(e) == ValueError else "대조 오류",
                file=sys.stderr,
            )
            raise SystemExit(1)
