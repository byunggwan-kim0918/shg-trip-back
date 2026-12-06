"""
카탈로그 → 장소 DB 동기화(pipeline.sync)를 실제 PostgreSQL(V76)에서 확인한다. PLACE_TEST_DSN이 없으면 건너뛴다.
테스트마다 트랜잭션 안에서 돌고 되돌린다. 카탈로그 판은 임시 폴더에 작은 Parquet으로 만든다.
"""
import os
from types import SimpleNamespace

import pytest

psycopg = pytest.importorskip("psycopg")
duckdb = pytest.importorskip("duckdb")
DSN = os.environ.get("PLACE_TEST_DSN")
pytestmark = pytest.mark.skipif(not DSN, reason="PLACE_TEST_DSN 없음")

from pipeline import catalog, sync  # noqa: E402
from pipeline.names import exact_key  # noqa: E402

CODE = "ZZ"
CONFIG = SimpleNamespace(code=CODE, raw={"build": {"max_new_per_run": 10, "db_outcomes": ["recommend"]}})
FOOD = "Dining and Drinking > Restaurant"
CAFE = "Dining and Drinking > Cafe, Coffee, and Tea House > Café"
SIGHT = "Arts and Entertainment > Museum"


@pytest.fixture
def conn():
    c = psycopg.connect(DSN)
    try:
        yield c
    finally:
        c.rollback()
        c.close()


def place(conn, name, lat, lon, source="foursquare", fsq=None, category=FOOD, region="ZZ_SYNC", phone=None):
    return conn.execute("""
        INSERT INTO places (name, address, latitude, longitude, category, country, region, source, fsq_place_id, phone, active)
        VALUES (%s, '', %s, %s, %s, %s, %s, %s, %s, %s, true) RETURNING id""",
                        (name, lat, lon, category, CODE, region, source, fsq, phone)).fetchone()[0]


def row(ref, name, lat, lon, outcome="recommend", category=FOOD, role="food", members=(), fsq_ids=(), phones=(), name_ko=None):
    return dict(ref=ref, name=name, lat=lat, lon=lon, outcome=outcome, category=category, role=role, members=list(members),
                fsq_ids=list(fsq_ids), phones=list(phones), name_ko=name_ko)


def version(tmp_path, monkeypatch, cat_rows, pool_rows=None, changes=(), code=CODE):
    """cat_rows는 카탈로그에 담긴 행, pool_rows는 담기지 않은 원천 행(없으면 카탈로그 행만)."""
    monkeypatch.setattr(catalog, "ROOT", str(tmp_path))
    out = tmp_path / code / "v1"
    out.mkdir(parents=True)
    con = duckdb.connect()
    con.execute("""CREATE TABLE cat (name VARCHAR, name_key VARCHAR, name_ko VARCHAR, address VARCHAR, latitude DOUBLE,
                   longitude DOUBLE, category VARCHAR, source VARCHAR, fsq_place_id VARCHAR, wikidata_id VARCHAR,
                   wikidata_sitelinks INTEGER, source_ref VARCHAR, member_refs VARCHAR[], role VARCHAR, outcome VARCHAR,
                   db_selected BOOLEAN, wikidata_checked BOOLEAN)""")
    for r in cat_rows:
        con.execute("INSERT INTO cat VALUES (?, ?, ?, '', ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)",
                    [r["name"], exact_key(r["name"]), r["name_ko"], r["lat"], r["lon"], r["category"], r["ref"].split(":")[0],
                     r.get("qid"), r.get("sitelinks"), r["ref"], r["members"], r["role"], r["outcome"], r.get("db_selected"),
                     r.get("wikidata_checked")])
    (out / "catalog").mkdir()
    con.execute(f"COPY cat TO '{catalog.catalog_file(str(out), code)}' (FORMAT parquet)")
    con.execute("""CREATE TABLE pool (source_ref VARCHAR, source VARCHAR, source_id VARCHAR, name_key VARCHAR, lat DOUBLE,
                   lon DOUBLE, fsq_ids VARCHAR[], in_pool BOOLEAN, pool_basis VARCHAR, pool_category VARCHAR,
                   name VARCHAR, names STRUCT(value VARCHAR, lang VARCHAR, kind VARCHAR)[], country VARCHAR, phones VARCHAR[],
                   address_key VARCHAR, own_host VARCHAR, wd_qid VARCHAR, wd_meters DOUBLE, role VARCHAR, large_feature BOOLEAN,
                   container BOOLEAN, info_rank INTEGER)""")
    for r in list(cat_rows) + list(pool_rows or []):
        source, source_id = r["ref"].split(":", 1)
        con.execute("""INSERT INTO pool VALUES (?, ?, ?, ?, ?, ?, ?, true, 'overture', ?, ?,
                       [struct_pack(value := ?, lang := 'und', kind := 'primary')], ?, ?, NULL, NULL, NULL, NULL, ?, false,
                       false, 0)""",
                    [r["ref"], source, source_id, exact_key(r["name"]), r["lat"], r["lon"], r["fsq_ids"], r["category"],
                     r["name"], r["name"], code, r["phones"], r["role"]])
    con.execute(f"COPY pool TO '{out}/pool.parquet' (FORMAT parquet)")
    con.execute("CREATE TABLE ch (source_ref VARCHAR, change VARCHAR, fields VARCHAR[])")
    for ref, change, fields in changes:
        con.execute("INSERT INTO ch VALUES (?, ?, ?)", [ref, change, fields])
    con.execute(f"COPY ch TO '{out}/changes.parquet' (FORMAT parquet)")
    os.symlink("v1", tmp_path / code / "current")
    con.close()
    return out


def refs_of(conn, place_id):
    return {r[0] for r in conn.execute("SELECT source || ':' || source_record_id FROM place_source_refs WHERE place_id = %s",
                                        (place_id,)).fetchall()}


def run(conn):
    return sync.run(conn, CONFIG, log=lambda m: None, dry_run=False)


def test_existing_places_are_linked_by_source_id_or_same_place_judgment_and_ambiguous_ones_are_held(conn, tmp_path, monkeypatch):
    by_id = place(conn, "카페 하나", 37.50, 127.00, fsq="fsq-1", category=CAFE)
    by_name = place(conn, "국밥집 둘", 37.51, 127.01)
    place(conn, "분식 셋", 37.52, 127.02)
    place(conn, "분식 셋", 37.52005, 127.02005)
    version(tmp_path, monkeypatch, [row("overture:c", "분식 셋", 37.52002, 127.02002)],
            pool_rows=[row("overture:a", "Cafe Hana", 37.5001, 127.0001, category=CAFE, fsq_ids=["fsq-1"]),
                       row("overture:b", "국밥집 둘", 37.51001, 127.01001)])
    report = run(conn)
    assert report["linked"] == {"source_id": 1, "same:name_near": 1}
    assert refs_of(conn, by_id) == {"overture:a"} and refs_of(conn, by_name) == {"overture:b"}
    assert report["judged"]["hold"] == 1 and report["new"]["inserted"] == 0


def test_new_place_is_loaded_once_including_english_names_and_others_stay_in_the_catalog(conn, tmp_path, monkeypatch):
    place(conn, "기존 식당", 37.60, 127.10)
    version(tmp_path, monkeypatch, [row("overture:new", "새 식당", 37.601, 127.101, members=["fsq:m1"]),
                                    row("overture:en", "Blue Bottle Coffee", 37.603, 127.103, category=CAFE),
                                    row("overture:sit", "상황 식당", 37.602, 127.102, outcome="situational"),
                                    row("overture:far", "먼 식당", 30.0, 120.0)])
    first = run(conn)["new"]
    assert first["inserted"] == 2 and first["no_region"] == 1 and first["catalog_only"] == 1
    new_id = conn.execute("SELECT id FROM places WHERE name = '새 식당' AND country = %s", (CODE,)).fetchone()[0]
    assert refs_of(conn, new_id) == {"overture:new", "fsq:m1"}
    assert conn.execute("SELECT region, enriched_at, embedding IS NULL, place_role FROM places WHERE id = %s",
                        (new_id,)).fetchone() == ("ZZ_SYNC", None, True, None)
    assert run(conn)["new"]["inserted"] == 0
    assert conn.execute("SELECT count(*) FROM places WHERE name IN ('새 식당', 'Blue Bottle Coffee') AND country = %s",
                        (CODE,)).fetchone()[0] == 2


def test_apply_can_enqueue_new_places_once_without_enqueuing_in_report(conn, tmp_path, monkeypatch):
    place(conn, "기존 지역 한식당", 37.60, 127.10)
    config = SimpleNamespace(code=CODE, raw={"build": {
        "max_new_per_run": 10, "db_outcomes": ["recommend"], "enqueue_promoted": True}})
    version(tmp_path, monkeypatch, [row("overture:enrich-queue", "새 보강 대기 식당", 37.601, 127.101)])
    assert sync.run(conn, config, dry_run=True)["new"]["inserted"] == 0
    assert sync.run(conn, config, dry_run=False)["new"]["inserted"] == 1
    assert sync.run(conn, config, dry_run=False)["new"]["inserted"] == 0
    assert conn.execute("""
        SELECT count(*) FROM place_enrich_requests e JOIN places p ON p.id=e.place_id
        WHERE p.country=%s AND p.name='새 보강 대기 식당'
    """, (CODE,)).fetchone()[0] == 1


def test_db_names_with_quotes_and_commas_are_read_intact(conn, tmp_path, monkeypatch):
    toys = place(conn, 'Toys"R"Us 첨단, 롯데마트점', 35.2167, 126.8517)
    version(tmp_path, monkeypatch, [row("overture:t", 'Toys"R"Us 첨단, 롯데마트점', 35.21671, 126.85171)])
    report = run(conn)
    assert report["linked"] == {"same:name_near": 1} and refs_of(conn, toys) == {"overture:t"}


def test_differently_written_existing_place_is_held_not_loaded(conn, tmp_path, monkeypatch):
    museum = place(conn, "제주 돌문화공원 (Jeju Stone Park)", 33.45, 126.66, category=SIGHT)
    version(tmp_path, monkeypatch, [row("overture:stone", "제주돌문화공원", 33.4503, 126.6603, category=SIGHT, role="destination")])
    report = run(conn)
    assert report["judged"].get("hold") == 1 and report["new"]["inserted"] == 0
    assert refs_of(conn, museum) == set()


def test_source_changes_update_only_places_whose_primary_source_changed(conn, tmp_path, monkeypatch):
    own = place(conn, "옛 이름", 37.70, 127.20, source="overture")
    other = place(conn, "관광공사 이름", 37.71, 127.21, source="tourapi")
    conn.execute("INSERT INTO place_source_refs (source, source_record_id, place_id) VALUES ('overture', 'o1', %s), "
                 "('overture', 'o2', %s)", (own, other))
    version(tmp_path, monkeypatch, [row("overture:o1", "새 이름", 37.7005, 127.2005), row("overture:o2", "바뀐 이름", 37.71, 127.21)],
            changes=[("overture:o1", "changed", ["name", "location"]), ("overture:o2", "changed", ["name"])])
    report = run(conn)["changed"]
    assert report["db_updated"] == 1 and report["recorded_only"] == 1 and report["source_changes"] == {"changed": 2}
    assert report["fields"] == {"name": 1, "address": 0, "category": 0, "location": 1}
    assert conn.execute("SELECT name, latitude::float FROM places WHERE id = %s", (own,)).fetchone() == ("새 이름", 37.7005)
    assert conn.execute("SELECT name FROM places WHERE id = %s", (other,)).fetchone()[0] == "관광공사 이름"


def test_place_whose_source_row_disappeared_is_recorded_but_stays_active(conn, tmp_path, monkeypatch):
    gone = place(conn, "사라진 가게", 37.80, 127.30, source="overture")
    conn.execute("INSERT INTO place_source_refs (source, source_record_id, place_id) VALUES ('overture', 'gone', %s)", (gone,))
    version(tmp_path, monkeypatch, [], pool_rows=[row("overture:other", "다른 가게", 37.0, 127.0)])
    report = run(conn)["missing"]
    assert report["source_gone"] == 1 and report["no_other_source"] == 1
    assert conn.execute("SELECT active FROM places WHERE id = %s", (gone,)).fetchone()[0] is True


def test_romanized_source_row_is_linked_through_its_wikidata_korean_name(conn, tmp_path, monkeypatch):
    mountain = place(conn, "설악산", 38.119, 128.465, category="Landmarks and Outdoors > Mountain")
    version(tmp_path, monkeypatch, [row("overture:sorak", "Seoraksan", 38.1195, 128.4655, category="Landmarks and Outdoors > Mountain",
                                        role="destination", name_ko="설악산")])
    report = run(conn)
    assert report["new"]["inserted"] == 0 and refs_of(conn, mountain) == {"overture:sorak"}


def test_famous_row_without_an_existing_match_is_held_not_loaded(conn, tmp_path, monkeypatch):
    place(conn, "기존 식당", 37.60, 127.10)
    famous = dict(row("overture:plant", "Nuclear Power Plant", 37.601, 127.101, category=SIGHT, role="destination"), sitelinks=20)
    version(tmp_path, monkeypatch, [famous, row("overture:cafe", "작은 카페", 37.602, 127.102, category=CAFE)])
    report = run(conn)["new"]
    assert report["famous_held"] == 1 and report["inserted"] == 1
    assert conn.execute("SELECT count(*) FROM places WHERE name = 'Nuclear Power Plant'").fetchone()[0] == 0


def test_budget_country_loads_only_rows_its_budget_policy_selected(conn, tmp_path, monkeypatch):
    place(conn, "기존 식당", 37.60, 127.10)
    picked = dict(row("overture:in", "예산 안 식당", 37.601, 127.101, outcome="situational"), db_selected=True)
    skipped = dict(row("overture:out", "예산 밖 식당", 37.602, 127.102, outcome="recommend"), db_selected=False)
    version(tmp_path, monkeypatch, [picked, skipped])
    budget = SimpleNamespace(code=CODE, raw={"build": {"max_new_per_run": 10, "db_select": "budget"}})
    report = sync.run(conn, budget, log=lambda m: None, dry_run=False)["new"]
    assert report["inserted"] == 1
    assert conn.execute("SELECT name FROM places WHERE country = %s AND source = 'overture'", (CODE,)).fetchall() == [("예산 안 식당",)]


def test_primary_source_update_skips_emptied_values_and_a_second_run_changes_nothing(conn, tmp_path, monkeypatch):
    own = place(conn, "옛 이름", 37.70, 127.20, source="overture")
    conn.execute("UPDATE places SET address = '서울 중구 1' WHERE id = %s", (own,))
    conn.execute("INSERT INTO place_source_refs (source, source_record_id, place_id) VALUES ('overture', 'o1', %s)", (own,))
    version(tmp_path, monkeypatch, [row("overture:o1", "새 이름", 37.70, 127.20, category="Unknown")])
    assert run(conn)["changed"]["fields"] == {"name": 1, "address": 0, "category": 0, "location": 0}
    assert conn.execute("SELECT name, address, category FROM places WHERE id = %s", (own,)).fetchone() == ("새 이름", "서울 중구 1", FOOD)
    assert run(conn)["changed"]["db_updated"] == 0


def test_fsq_row_and_overture_row_sharing_its_fsq_id_both_link_to_the_place(conn, tmp_path, monkeypatch):
    shop = place(conn, "을지로 노가리", 37.566, 126.99, fsq="fsq-x")
    version(tmp_path, monkeypatch, [row("overture:y", "Eulji Nogari", 37.5661, 126.9901, fsq_ids=["fsq-x"], members=["fsq:fsq-x"])],
            pool_rows=[row("fsq:fsq-x", "을지로 노가리", 37.566, 126.99, fsq_ids=["fsq-x"])])
    report = run(conn)
    assert refs_of(conn, shop) == {"overture:y", "fsq:fsq-x"}
    assert report["judged"]["linked"] == 1 and report["new"]["inserted"] == 0


def test_catalog_row_whose_fsq_id_belongs_to_a_merged_place_is_held_not_loaded(conn, tmp_path, monkeypatch):
    keep = place(conn, "기존 식당", 37.60, 127.10)
    merged = place(conn, "합쳐진 식당", 37.6005, 127.1005, fsq="fsq-m")
    conn.execute("UPDATE places SET merged_into_id = %s, merge_relation = 'SAME' WHERE id = %s", (keep, merged))
    version(tmp_path, monkeypatch, [row("overture:z", "Merged Diner", 37.6006, 127.1006, fsq_ids=["fsq-m"])])
    report = run(conn)
    assert report["judged"].get("hold") == 1 and report["judged"]["hold_rules"] == {"HOLD:source_id_taken": 1}
    assert report["new"]["new_candidates"] == 0
    assert run(conn)["new"]["inserted"] == 0


def test_report_mode_is_the_default_and_writes_nothing(conn, tmp_path, monkeypatch):
    by_id = place(conn, "카페 하나", 37.50, 127.00, fsq="fsq-1", category=CAFE)
    version(tmp_path, monkeypatch, [row("overture:new", "새 식당", 37.501, 127.001)],
            pool_rows=[row("overture:a", "Cafe Hana", 37.5001, 127.0001, category=CAFE, fsq_ids=["fsq-1"])])
    before = conn.execute("SELECT count(*) FROM places WHERE country = %s", (CODE,)).fetchone()[0]
    report = sync.run(conn, CONFIG, log=lambda m: None)
    assert report["dry_run"] is True and report["new"]["new_candidates"] == 1 and report["linked"] == {"source_id": 1}
    assert conn.execute("SELECT count(*) FROM places WHERE country = %s", (CODE,)).fetchone()[0] == before
    assert refs_of(conn, by_id) == set()


@pytest.mark.parametrize("code,lat,lon", [("KR", 37.5, 127), ("JP", 35.7, 139.7), ("TW", 25.03, 121.56)])
def test_pinned_report_repeats_against_a_real_read_only_snapshot(conn, tmp_path, monkeypatch, code, lat, lon):
    import json
    import socket

    from pipeline import countries, cycle, sync_report as report

    reader_dsn = os.environ.get("PLACE_REPORT_TEST_DSN")
    if not reader_dsn:
        pytest.skip("PLACE_REPORT_TEST_DSN 없음")
    config = countries.load(code)
    assert config.raw["build"]["sync_mode"] == "report"
    ids = []
    for name, lat_delta in [("기존 장소", 0), ("겹친 시설", .010), ("겹친 시설", .0101)]:
        pid = place(conn, name, lat + lat_delta, lon)
        conn.execute("UPDATE places SET country=%s WHERE id=%s", (code, pid))
        ids.append(pid)
    conn.execute("INSERT INTO place_source_refs (source,source_record_id,place_id) VALUES ('overture',%s,%s)",
                 (code + "-gone", ids[0]))
    conn.execute("""INSERT INTO place_fact_claims (place_id,field,value,source_kind,source_ref,method)
                    VALUES (%s,'listing_status','{"status":"closed"}','OFFICIAL','fixture','dataset')""", (ids[0],))
    conn.commit()
    try:
        version_dir = version(tmp_path / "input", monkeypatch, [
            row("overture:held", "겹친 시설", lat + .01005, lon),
            row("overture:new", "새 시설", lat + .020, lon),
        ], code=code)
        (version_dir / "manifest.json").write_text(json.dumps({"country": code, "version": "v1"}), encoding="utf-8")
        manifest = tmp_path / "input.json"
        before = {f.relative_to(version_dir): f.read_bytes() for f in version_dir.rglob("*") if f.is_file()}
        monkeypatch.setenv(report.DSN_ENV, reader_dsn)
        monkeypatch.setattr(cycle, "LOCK_DIR", str(tmp_path / "locks"))

        def no_provider_socket(*args, **kwargs):
            pytest.fail("report attempted to open a Python network socket")

        monkeypatch.setattr(socket.socket, "connect", no_provider_socket)
        original = sync._load_db
        snapshots = []

        def assert_read_only(db, *args, **kwargs):
            snapshots.append(db.execute("SHOW transaction_isolation").fetchone()[0])
            assert db.execute("SHOW transaction_read_only").fetchone()[0] == "on"
            assert not db.execute("SELECT has_table_privilege('places', 'INSERT, UPDATE, DELETE')").fetchone()[0]
            return original(db, *args, **kwargs)

        monkeypatch.setattr(sync, "_load_db", assert_read_only)
        report.pin(config, version_dir, manifest)
        out = tmp_path / "out"
        conn.execute("SELECT pg_advisory_xact_lock(hashtext(%s))", (f"place-cycle:{code}",))
        with pytest.raises(report.Busy):
            report.run(config, version_dir, manifest, out)
        conn.rollback()
        assert not out.exists()
        if code == "KR":
            def write_failure(*args):
                raise OSError("fixture storage failure")

            with monkeypatch.context() as fail:
                fail.setattr(sync, "_write_holds", write_failure)
                with pytest.raises(OSError, match="fixture storage failure"):
                    report.run(config, version_dir, manifest, out)
            assert not out.exists()
        result = report.run(config, version_dir, manifest, out)
        assert result == report.run(config, version_dir, manifest, out)
        from pipeline import report_bundle as bundle
        archive = tmp_path / "catalog.tar"
        digest = bundle.pack(config, version_dir, manifest, archive)
        assert bundle.main(["run", "--country", code, "--bundle", str(archive), "--sha256", digest,
                            "--out", str(out)]) == 0
        assert snapshots == ["repeatable read"] * (4 if code == "KR" else 3)
        data = json.loads((result / "report.json").read_bytes())
        assert data["judged"]["hold"] == 1 and data["new"]["inserted"] == 0
        assert data["missing"]["closure_candidates"] == 1
        assert len(list((tmp_path / "out").iterdir())) == 1
        assert before == {f.relative_to(version_dir): f.read_bytes() for f in version_dir.rglob("*") if f.is_file()}
        assert conn.execute("SELECT count(*) FROM places WHERE country=%s", (code,)).fetchone()[0] == len(ids)
        assert refs_of(conn, ids[0]) == {"overture:" + code + "-gone"}
        assert conn.execute("SELECT count(*) FROM place_enrich_requests").fetchone()[0] == 0
        assert conn.execute("SELECT count(*) FROM batch_runs").fetchone()[0] == 0
    finally:
        conn.rollback()
        conn.execute("DELETE FROM place_fact_claims WHERE place_id=ANY(%s)", (ids,))
        conn.execute("DELETE FROM place_source_refs WHERE place_id=ANY(%s)", (ids,))
        conn.execute("DELETE FROM places WHERE id=ANY(%s)", (ids,))
        conn.commit()


def test_country_without_places_reports_rows_without_a_region_instead_of_failing(conn, tmp_path, monkeypatch):
    version(tmp_path, monkeypatch, [row("overture:first", "첫 식당", 25.03, 121.56)])
    report = run(conn)["new"]
    assert report["new_candidates"] == 1 and report["no_region"] == 1 and report["inserted"] == 0


def test_member_ref_identifies_the_linked_place_in_the_blind_sample(conn, tmp_path, monkeypatch):
    from bench import sync_eval

    linked = place(conn, "수원 화성", 37.287, 127.018, category=SIGHT)
    conn.execute("INSERT INTO place_source_refs (source, source_record_id, place_id) VALUES ('fsq', 'wall', %s)", (linked,))
    version(tmp_path, monkeypatch, [row("overture:wall", "水原華城", 37.28, 127.01, members=["fsq:wall"])])
    monkeypatch.setattr(sync_eval.countries, "load", lambda _: SimpleNamespace(code=CODE, raw=CONFIG.raw,
                                                                               database={"dsn_env": "PLACE_TEST_DSN"}))
    monkeypatch.setattr(psycopg, "connect", lambda *args, **kwargs: conn)
    con, _ = sync_eval._judged(CODE)
    try:
        assert sync_eval._decision(con, "overture:wall") == {"status": "linked", "linked_place": linked, "loaded": False}
        nearby = sync_eval._nearby(con, "overture:wall", 37.28, 127.01)
        assert [(r[0], r[-1] > sync_eval.RADIUS_METERS) for r in nearby] == [(linked, True)]
    finally:
        con.close()


def test_conflicting_member_refs_hold_the_row_and_preserve_both_places(conn, tmp_path, monkeypatch):
    first = place(conn, "첫 장소", 37.6, 127.1, source="overture")
    second = place(conn, "둘째 장소", 37.601, 127.101)
    conn.execute("INSERT INTO place_source_refs (source, source_record_id, place_id) VALUES "
                 "('overture', 'first', %s), ('fsq', 'second', %s)", (first, second))
    version(tmp_path, monkeypatch, [row("overture:first", "새 이름", 37.6, 127.1, members=["fsq:second"])])
    report = run(conn)
    assert report["judged"]["hold_rules"] == {"HOLD:conflicting_refs": 1}
    assert report["new"]["inserted"] == report["changed"]["db_updated"] == 0


def test_two_primary_source_rows_cannot_alternate_updates_to_one_place(conn, tmp_path, monkeypatch):
    prior = place(conn, "원래 이름", 37.6, 127.1, source="overture")
    conn.execute("INSERT INTO place_source_refs (source, source_record_id, place_id) VALUES "
                 "('overture', 'a', %s), ('overture', 'b', %s)", (prior, prior))
    version(tmp_path, monkeypatch, [row("overture:a", "첫째 이름", 37.6, 127.1),
                                    row("overture:b", "둘째 이름", 37.6, 127.1)])
    report = run(conn)
    assert report["judged"]["linked"] == 2 and report["changed"]["db_updated"] == 0
    assert conn.execute("SELECT name FROM places WHERE id = %s", (prior,)).fetchone()[0] == "원래 이름"


def test_merged_fsq_owner_blocks_same_name_link_to_another_place(conn, tmp_path, monkeypatch):
    shop = place(conn, "작은 식당", 37.6, 127.1)
    merged = place(conn, "옛 식당", 37.61, 127.11, fsq="occupied")
    conn.execute("UPDATE places SET merged_into_id=%s, merge_relation='SAME' WHERE id=%s", (shop, merged))
    version(tmp_path, monkeypatch, [row("overture:c", "작은 식당", 37.60001, 127.1, fsq_ids=["occupied"])])
    report = run(conn)
    assert report["judged"]["hold_rules"]["HOLD:source_id_taken"] == 1
    assert report["new"]["inserted"] == 0 and not refs_of(conn, shop)


def test_new_rows_with_a_shared_member_insert_only_one_place(conn, tmp_path, monkeypatch):
    place(conn, "기존 식당", 37.6, 127.1)
    version(tmp_path, monkeypatch, [row("overture:a", "첫 원천", 37.601, 127.101, members=["fsq:m"]),
                                    row("overture:b", "다른 원천", 37.602, 127.102, members=["fsq:m"])])
    report = run(conn)
    assert report["new"]["inserted"] == 1
    assert conn.execute("SELECT count(*) FROM places WHERE country=%s AND source='overture'", (CODE,)).fetchone()[0] == 1


def test_old_budget_catalog_without_selection_column_never_loads_unbudgeted_places(conn, tmp_path, monkeypatch):
    place(conn, "기존 식당", 37.6, 127.1)
    version(tmp_path, monkeypatch, [row("overture:new", "새 식당", 37.601, 127.101)])
    path = catalog.catalog_file(catalog.current(CODE), CODE)
    with duckdb.connect(config={"threads": 2}) as db:
        db.execute("CREATE TABLE legacy AS SELECT * EXCLUDE (db_selected) FROM read_parquet(?)", [path])
        db.execute("COPY legacy TO ? (FORMAT parquet)", [path])
    budget = SimpleNamespace(code=CODE, raw={"build": {"max_new_per_run": 10, "db_select": "budget"}})
    report = sync.run(conn, budget, dry_run=False)
    assert report["new"]["budget_selection_missing"]
    assert report["new"]["inserted"] == 0 and report["new"]["catalog_only"] == 1


@pytest.mark.parametrize("flags,dry_run", [([], True), (["--apply"], False)])
def test_manual_sync_requires_explicit_apply_even_for_an_apply_country(monkeypatch, flags, dry_run):
    import io
    import sys
    from pipeline import countries, cycle

    config = SimpleNamespace(code=CODE, database={"dsn_env": "PLACE_TEST_DSN"}, raw={"build": {"sync_mode": "apply"}})
    lock = io.StringIO()
    calls = []
    monkeypatch.setattr(countries, "load", lambda _: config)
    monkeypatch.setattr(cycle, "_file_lock", lambda _: lock)
    monkeypatch.setattr(sync, "run", lambda conn, cfg, **kwargs: calls.append(kwargs))
    monkeypatch.setattr(sys, "argv", ["sync", "--country", CODE, *flags])
    sync.main()
    assert calls == [{"dry_run": dry_run, "max_new": None}] and lock.closed


def test_only_the_checked_canonical_catalog_record_unblocks_enrichment(conn, tmp_path, monkeypatch):
    keep = place(conn, "Verified attraction", 37.6, 127.1, source="overture")
    defer = place(conn, "Unchecked attraction", 37.61, 127.11, source="overture")
    conn.execute("INSERT INTO place_source_refs(source,source_record_id,place_id) VALUES ('overture','good',%s),('overture','wait',%s)", (keep, defer))
    checked = dict(row("overture:good", "Verified attraction", 37.6, 127.1),
                   qid="Q99", sitelinks=2, wikidata_checked=True)
    version(tmp_path, monkeypatch, [checked, row("overture:wait", "Unchecked attraction", 37.61, 127.11)])
    status = "SELECT wikidata_id,wikidata_matched_at IS NOT NULL FROM places WHERE id=%s"
    assert sync.run(conn, CONFIG, log=lambda m: None)["changed"]["wikidata_checks_ready"] == 1
    assert conn.execute(status,(keep,)).fetchone() == (None,False)
    assert run(conn)["changed"]["wikidata_checks_ready"] == 1
    assert conn.execute(status,(keep,)).fetchone() == ("Q99",True)
    assert conn.execute(status,(defer,)).fetchone() == (None,False)
    assert run(conn)["changed"]["wikidata_checks_ready"] == 0
