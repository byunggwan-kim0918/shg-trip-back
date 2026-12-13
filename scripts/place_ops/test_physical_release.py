import gzip
import json
import os
from pathlib import Path

import duckdb
import psycopg
import pytest

import physical_release as physical
import physical_handoff as handoff
from apply_release import membership
from pipeline import core_rebuild as core

VECTOR = "[" + ",".join(["0.5"] * 768) + "]"
OTHER_VECTOR = "[" + ",".join(["0.25"] * 768) + "]"


def input_files(root):
    catalog = root / "catalog.parquet"
    selection = root / "selection.csv"
    with duckdb.connect(config={"threads": 1}) as db:
        db.execute("""COPY (
          SELECT id AS archive_place_id,selected AS in_postgres_core,'KR' AS country,
              CASE WHEN id=41 THEN 'tourapi:41' ELSE 'osm:'||id END AS source_ref,name,
              NULL::VARCHAR AS name_ko,'address' AS address,37.1 AS latitude,127.1 AS longitude,
              'Park' AS category,'Seoul' AS region,'legacy' AS source,NULL::VARCHAR AS fsq_place_id,
              NULL::VARCHAR AS wikidata_id,NULL::INT AS wikidata_sitelinks,'SIGHT' AS place_role,
              NULL::VARCHAR AS cuisine,['산책'] AS tags,'catalog description' AS description,
              '2026-10-29 00:00:00+09' AS enriched_at,'enrich' AS enrich_input_fp,'fp'||id AS embedding_text_fp,
              CASE WHEN id=43 THEN ? END AS embedding,false AS wikidata_checked,
              CASE WHEN id=43 THEN ['osm:10','pg-place:43'] ELSE []::VARCHAR[] END AS member_refs,
              CASE WHEN id=42 THEN '월요일: 10:00 ~ 17:00' END AS opening_hours,
              CASE WHEN id=42 THEN 'site' END AS opening_hours_source,
              CASE WHEN id=42 THEN '[{"field":"opening_hours","value":{"days":{"mon":[[600,1020]]}},"source_kind":"OFFICIAL","source_ref":"https://example.invalid/visit","method":"reviewed","evidence":"weekday rule","observed_at":"2026-10-29T00:00:00+09:00"}]' END AS recognized_evidence_json
          FROM (VALUES (30,false,'Archived'),(41,true,'Known core'),(42,true,'Renamed core'),
                       (43,true,'Twin core')) x(id,selected,name)
        ) TO '""" + str(catalog) + "' (FORMAT PARQUET)", [OTHER_VECTOR])
    selection.write_text("id,valid,selected\n30,true,false\n41,true,true\n42,true,true\n43,true,true\n")
    spec = dict(country="KR", catalog=core.file_hash(catalog), selection=core.file_hash(selection),
                selected=3, catalog_rows=4, membership=membership(selection, "KR", parquet=False))
    return catalog, selection, spec


def test_membership_checks_ids_at_same_count(tmp_path):
    catalog, selection, spec = input_files(tmp_path)
    assert membership(catalog, "KR", parquet=True) == spec["membership"]
    selection.write_text("id,valid,selected\n30,true,true\n41,true,false\n42,true,true\n43,true,true\n")
    assert membership(selection, "KR", parquet=False) != spec["membership"]


@pytest.fixture
def conn():
    dsn = os.environ.get("PLACE_PHYSICAL_TEST_DSN")
    if not dsn:
        pytest.skip("disposable PostgreSQL fixture only")
    with psycopg.connect(dsn, autocommit=True) as connection:
        assert connection.info.host in ("127.0.0.1", "::1", "localhost")
        assert connection.info.dbname == "trip_core_rebuild_physical_test"
        assert connection.execute("SELECT to_regclass('public.places') IS NULL").fetchone()[0]
        try:
            migrations = Path("src/main/resources/db/migration")
            for file in sorted(migrations.glob("V*.sql"), key=lambda p: int(p.name[1:].split("__")[0])):
                connection.execute(file.read_text())
            seed(connection)
            yield connection
        finally:
            connection.execute("DROP SCHEMA public CASCADE")
            connection.execute("CREATE SCHEMA public")


def seed(conn):
    for table in ("places", "itineraries", "itinerary_steps", "trip_chat_sessions", "place_images",
                  "place_facts", "place_source_refs", "itinerary_edit_events"):
        conn.execute(f"DELETE FROM {table}")
    conn.execute("""
        INSERT INTO users(id,email) VALUES (7,'a@example.invalid'),(8,'b@example.invalid');
        INSERT INTO places(id,name,address,latitude,longitude,category,country,source,active,
                           opening_hours,image_url,embedding_text_fp) VALUES
          (10,'Known core','old address',37.1,127.1,'Park','KR','legacy',false,'09:00-18:00',
           'https://example.invalid/cover',NULL),
          (11,'Same text donor','address',37.2,127.2,'Park','KR','legacy',true,NULL,NULL,'fp42'),
          (20,'Twin core','address',37.1,127.1,'Park','KR','legacy',true,'twin hours',NULL,NULL),
          (21,'Twin core','address',37.1,127.1,'Park','KR','legacy',true,'twin hours',NULL,NULL),
          (80,'JP guard','address',35.0,135.7,'Park','JP','legacy',true,NULL,NULL,NULL);
        INSERT INTO place_images(place_id,url,source,usage,match_basis,license)
          VALUES (10,'https://example.invalid/a','commons','GALLERY','id','CC BY 4.0');
        INSERT INTO place_facts(place_id,facts,model) VALUES (10,'{"closed":"MON"}','sample');
        INSERT INTO place_source_refs(source,source_record_id,place_id) VALUES ('osm','10',10),('osm','old',10);
        INSERT INTO place_events(id,source,source_id,country,title,place_id) VALUES
          (1,'tourapi','e1','KR','paired',10),(2,'tourapi','e2','KR','unpaired',11);
        INSERT INTO provider_records(provider,record_id,payload,place_id) VALUES ('sample','1','{}',10);
        INSERT INTO itineraries(id,user_id,title,destination,start_date,end_date) VALUES
          (1,7,'korea','서울','2027-01-01','2027-01-02'),
          (2,7,'japan','Kyoto','2027-01-01','2027-01-02'),
          (3,8,'mixed','Kyoto','2027-01-01','2027-01-02');
        INSERT INTO itinerary_steps(id,itinerary_id,step_order,day_number,start_time,end_time,place_id) VALUES
          (1,1,1,1,'09:00','10:00',10),(2,2,1,1,'09:00','10:00',80),(3,3,1,1,'09:00','10:00',80);
        INSERT INTO alternative_options(step_id,option_order,place_id) VALUES (1,1,11);
        INSERT INTO itinerary_edit_events(itinerary_id,user_id,type,payload) VALUES (3,8,'REPLACE','{"before":[20]}');
        INSERT INTO trip_chat_sessions(id,user_id,status,client_request_id,state,expires_at) VALUES
          ('00000000-0000-0000-0000-000000000001',7,'ASKING','a','{"matches":{"x":{"placeId":10}}}',now()),
          ('00000000-0000-0000-0000-000000000002',8,'ASKING','b','{"matches":{"x":{"placeId":80}}}',now());
    """)
    conn.execute("UPDATE places SET embedding=%s::halfvec(768),embedding_text_fp='fp41' WHERE id=10", (VECTOR,))
    conn.execute("UPDATE places SET embedding=%s::halfvec(768) WHERE id=11", (VECTOR,))
    conn.execute("INSERT INTO place_catalog_releases(country,generation,sha256,object_version) VALUES('JP',1,%s,'v')",
                 ("e" * 64,))


SNAPSHOT = ("places", "place_images", "place_facts", "place_fact_claims", "place_source_refs", "itineraries", "itinerary_steps",
            "alternative_options", "itinerary_edit_events", "trip_chat_sessions",
            "place_events", "place_catalog_releases")


def snapshot(conn):
    return {table: [row[0] for row in conn.execute(f"SELECT to_jsonb(t)::text FROM {table} t ORDER BY 1")]
            for table in SNAPSHOT}


def prepared_release(conn, root):
    catalog, selection, spec = input_files(root)
    artifacts = root / "artifacts"
    spec.update(physical.prepare(conn, spec, catalog, selection, artifacts))
    spec.update(policy_fields())
    spec.update(mode="physical", generation=2, catalog_version="catalog-v2", selection_version="selection-v2",
                archive_version="archive-v2", physical_logic_sha256=core.file_hash(Path(physical.__file__)),
                previous_pin=None)
    undo = json.loads((artifacts / "undo.json").read_bytes())
    return catalog, selection, spec, artifacts / "archive.csv.gz", undo


def test_reset_replaces_one_country_and_rolls_back(conn, tmp_path):
    before = snapshot(conn)
    catalog, selection, spec, archive, undo = prepared_release(conn, tmp_path)
    assert snapshot(conn) == before
    counts = spec["physical_counts"]
    assert {k: counts[k] for k in ("inserted", "deleted", "carried", "embedded", "itineraries",
                                   "mixed_country_itineraries", "trip_chat_sessions")} == dict(
        inserted=3, deleted=4, carried=1, embedded=3, itineraries=2, mixed_country_itineraries=1,
        trip_chat_sessions=1)
    with gzip.open(archive, "rt") as file:
        payload = file.read()
    assert "CC BY 4.0" in payload and "provider_records" not in payload

    key = "f" * 64
    assert physical.install(conn, spec, catalog, selection, undo, key) == "APPLIED"
    assert physical.install(conn, spec, catalog, selection, undo, key) == "UNCHANGED"
    new = dict(conn.execute("SELECT name,id FROM places WHERE country='KR'").fetchall())
    assert sorted(new) == ["Known core", "Renamed core", "Twin core"] and min(new.values()) > 80
    assert conn.execute("""SELECT opening_hours,image_url,description,tags,active,embedding_text_fp
        FROM places WHERE id=%s""", (new["Known core"],)).fetchone() == (
        "09:00-18:00", "https://example.invalid/cover", "catalog description", ["산책"], True, "fp41")
    assert conn.execute("SELECT place_id FROM place_images").fetchall() == [(new["Known core"],)]
    assert conn.execute("SELECT place_id FROM place_facts").fetchall() == [(new["Known core"],)]
    assert conn.execute("SELECT opening_hours,opening_hours_source FROM places WHERE id=%s",
                        (new["Renamed core"],)).fetchone() == ("월요일: 10:00 ~ 17:00", "site")
    assert conn.execute("""
        SELECT place_id,source_ref,method,evidence,(observed_at AT TIME ZONE 'UTC')::date::text FROM place_fact_claims
    """).fetchall() == [(new["Renamed core"], "https://example.invalid/visit", "reviewed", "weekday rule", "2026-10-28")]
    # 선정본의 구성원 원천 id가 이전 행의 연결보다 먼저다.
    assert conn.execute("SELECT source,source_record_id,place_id FROM place_source_refs ORDER BY 1,2").fetchall() == [
        ("osm", "10", new["Twin core"]), ("osm", "42", new["Renamed core"]), ("osm", "43", new["Twin core"]),
        ("osm", "old", new["Known core"]), ("pg-place", "43", new["Twin core"]), ("tourapi", "41", new["Known core"])]
    assert conn.execute("SELECT id,place_id FROM place_events ORDER BY id").fetchall() == [
        (1, new["Known core"]), (2, None)]
    # 같은 임베딩 원문은 이름이 달라도 재사용하고, 어느 행인지 애매하면 나머지 값은 옮기지 않는다.
    assert conn.execute("SELECT count(embedding) FROM places WHERE country='KR'").fetchone() == (3,)
    assert conn.execute("SELECT opening_hours FROM places WHERE id=%s", (new["Twin core"],)).fetchone() == (None,)
    assert conn.execute("SELECT id FROM itineraries").fetchall() == [(2,)]
    assert conn.execute("SELECT id FROM itinerary_steps").fetchall() == [(2,)]
    assert conn.execute("SELECT user_id FROM trip_chat_sessions").fetchall() == [(8,)]
    assert conn.execute("SELECT count(*) FROM provider_records").fetchone() == (0,)
    assert conn.execute("SELECT name FROM places WHERE country='JP'").fetchall() == [("JP guard",)]

    conn.execute("""INSERT INTO itineraries(id,user_id,title,destination,start_date,end_date)
        VALUES (9,7,'after','서울','2027-01-01','2027-01-02')""")
    conn.execute("""INSERT INTO itinerary_steps(id,itinerary_id,step_order,day_number,start_time,end_time,place_id)
        VALUES (9,9,1,1,'09:00','10:00',%s)""", (new["Known core"],))
    conn.execute("""INSERT INTO trip_chat_sessions(id,user_id,status,client_request_id,state,expires_at)
        VALUES ('00000000-0000-0000-0000-000000000003',7,'ASKING','c','{}',now())""")
    physical.rollback(conn, spec, archive, undo, key)
    after = snapshot(conn)
    # 전환 뒤 시작한 해당 국가 밖 대화는 남기고, 이전 대화는 보관 상태로 되살린다.
    assert conn.execute("SELECT client_request_id,status FROM trip_chat_sessions WHERE user_id=7 ORDER BY 1"
                        ).fetchall() == [("a", "ARCHIVED"), ("c", "ASKING")]
    assert {t: after[t] for t in SNAPSHOT if t != "trip_chat_sessions"} == {
        t: before[t] for t in SNAPSHOT if t != "trip_chat_sessions"}


def test_rollback_skips_withdrawn_accounts_and_rejects_schema_change(conn, tmp_path):
    catalog, selection, spec, archive, undo = prepared_release(conn, tmp_path)
    key = "f" * 64
    physical.install(conn, spec, catalog, selection, undo, key)
    conn.execute("UPDATE users SET deleted_at=now() WHERE id=7")
    conn.execute("ALTER TABLE itineraries ADD COLUMN added_later text")
    with pytest.raises(ValueError):
        physical.rollback(conn, spec, archive, undo, key)
    conn.execute("ALTER TABLE itineraries DROP COLUMN added_later")
    physical.rollback(conn, spec, archive, undo, key)
    assert conn.execute("SELECT id FROM itineraries ORDER BY id").fetchall() == [(2,), (3,)]
    assert conn.execute("SELECT id FROM itinerary_steps ORDER BY id").fetchall() == [(2,), (3,)]
    assert conn.execute("SELECT count(*) FROM alternative_options").fetchone() == (0,)
    assert conn.execute("SELECT user_id FROM trip_chat_sessions").fetchall() == [(8,)]
    assert conn.execute("SELECT count(*) FROM places WHERE country='KR'").fetchone() == (4,)


@pytest.mark.parametrize("breaking", [
    "CREATE TABLE unknown_link(place_id bigint REFERENCES places(id) ON DELETE CASCADE)",
    "UPDATE places SET merged_into_id=10,merge_relation='SAME' WHERE id=80",
    "UPDATE places SET opening_hours='changed after prepare' WHERE id=10",
])
def test_reset_refuses_unexpected_state(conn, tmp_path, breaking):
    catalog, selection, spec, _, undo = prepared_release(conn, tmp_path)
    conn.execute(breaking)
    before = snapshot(conn)
    with pytest.raises(ValueError):
        physical.install(conn, spec, catalog, selection, undo, "f" * 64)
    assert snapshot(conn) == before


def test_reset_fails_before_writing_while_another_session_reads_places(conn, tmp_path):
    catalog, selection, spec, _, undo = prepared_release(conn, tmp_path)
    before = snapshot(conn)
    with psycopg.connect(os.environ["PLACE_PHYSICAL_TEST_DSN"]) as reader:
        reader.execute("SELECT 1 FROM places LIMIT 1")
        with pytest.raises(psycopg.errors.QueryCanceled):
            physical.install(conn, spec, catalog, selection, undo, "f" * 64)
    assert snapshot(conn) == before


def test_tidy_runs_outside_a_transaction(conn):
    physical.tidy(conn)


def test_prepare_stage_builds_an_applicable_spec_from_pinned_inputs(conn, tmp_path):
    from io import BytesIO
    from types import SimpleNamespace

    from release_job import ReleaseStore, apply_action, prepare_physical
    from report_worker import digest, encode

    catalog, selection, fields = input_files(tmp_path)
    fields.update(policy_fields())
    manifest = encode(dict(format=handoff.FORMAT, **fields))
    objects = {}

    def put_object(Bucket, Key, Body, **_):
        data = Body if isinstance(Body, bytes) else Body.read()
        objects[Key] = data
        return dict(VersionId="v-" + digest(data)[:8], ETag="etag")

    def get_object(Bucket, Key, VersionId=None):
        data = objects[Key]
        assert VersionId in (None, "v-" + digest(data)[:8])
        return dict(VersionId=VersionId, ContentLength=len(data), Body=BytesIO(data))

    client = SimpleNamespace(put_object=put_object, get_object=get_object,
                             list_objects_v2=lambda **_: {})
    request = dict(country="KR", generation=1, report=digest(manifest), owner="aws", legacy_drained=True,
                   new_orphans=0, duplicate_excess=0, quality_pass=True)
    for field, key, data in (
        ("report_version", f"phase6/release/KR/selection/{request['report']}.json", manifest),
        ("catalog_version", f"catalog/releases/KR/{fields['catalog']}/kr.parquet", catalog.read_bytes()),
        ("selection_version", f"phase6/release/KR/selection/{fields['selection']}.csv", selection.read_bytes()),
    ):
        request[field] = put_object("bucket", key, data)["VersionId"]
    store = ReleaseStore(client, "bucket", "KR")
    before = snapshot(conn)

    release, counts = prepare_physical(client, store, conn, request)

    assert snapshot(conn) == before and counts["inserted"] == 3
    spec = json.loads(objects[f"phase6/release/KR/spec/{release}.json"])
    assert apply_action(client, store, conn)(spec, release)["ok"] is True
    assert conn.execute("SELECT count(*) FROM places WHERE country='KR'").fetchone() == (3,)


def test_worker_fetches_pinned_physical_artifacts(tmp_path):
    from io import BytesIO
    from types import SimpleNamespace

    from release_job import physical_files
    from report_worker import digest

    code = "KR"
    catalog = b"catalog"
    selection = b"selection"
    undo = b'{"prior_pin":null}'
    archive = gzip.compress(b"archived place with photo and source", mtime=0)
    spec = dict(country=code, catalog=digest(catalog), selection=digest(selection), backup=digest(undo),
                archive=digest(archive), archive_content=digest(gzip.decompress(archive)),
                catalog_version="cat", selection_version="sel", backup_version="undo", archive_version="archive")
    catalog_prefix = f"catalog/releases/{code}/{spec['catalog']}"
    objects = {f"{catalog_prefix}/kr.parquet": ("cat", catalog),
               f"{catalog_prefix}/archive/{spec['archive']}.csv.gz": ("archive", archive),
               f"phase6/release/KR/selection/{spec['selection']}.csv": ("sel", selection),
               f"phase6/release/KR/undo/{spec['backup']}.json": ("undo", undo)}

    def get_object(Bucket, Key, VersionId):
        assert Bucket == "bucket"
        version, data = objects[Key]
        return dict(VersionId=version, ContentLength=len(data), Body=BytesIO(data))

    client = SimpleNamespace(get_object=get_object)
    store = SimpleNamespace(bucket="bucket")
    found_catalog, found_selection, found_undo = physical_files(client, store, spec, tmp_path, applying=True)
    assert found_catalog.read_bytes() == catalog and found_selection.read_bytes() == selection
    assert found_undo == {"prior_pin": None}
    scratch = tmp_path / "wrong-version"
    scratch.mkdir()
    with pytest.raises(ValueError):
        physical_files(client, store, {**spec, "archive_version": "wrong"}, scratch, applying=False)


def policy_fields():
    return dict(policy="a"*64, policy_version="kr-interchange.v2", policy_manifest="b"*64,
                selection_logic_sha256="c"*64, handoff_checksums="d"*64)


def test_pinned_selection_manifest_rejects_mismatch(tmp_path):
    from io import BytesIO
    from types import SimpleNamespace

    from release_job import verify_approved_selection
    from report_worker import digest, encode

    _, _, fields = input_files(tmp_path)
    fields.update(policy_fields())
    raw = encode(dict(format=handoff.FORMAT, **fields))
    spec = dict(mode="physical", report=digest(raw), report_version="version", **fields)
    response = dict(version="version")

    def get_object(Bucket, Key, VersionId):
        assert (Bucket, Key, VersionId) == (
            "bucket", f"phase6/release/KR/selection/{spec['report']}.json", "version")
        return dict(VersionId=response["version"], ContentLength=len(raw), Body=BytesIO(raw))

    client = SimpleNamespace(get_object=get_object)
    verify_approved_selection(client, "bucket", spec)
    for replacement in (dict(policy_version="old"), dict(selected=2), dict(catalog_rows=5),
                        dict(membership="f"*64), dict(handoff_checksums="f"*64)):
        with pytest.raises(ValueError):
            verify_approved_selection(client, "bucket", {**spec, **replacement})
    response["version"] = "previous"
    with pytest.raises(ValueError):
        verify_approved_selection(client, "bucket", spec)


def test_handoff_rejects_modified_package_or_file(tmp_path):
    from report_worker import digest

    member = tmp_path / "archive.json"
    member.write_bytes(b"archive")
    checksums = tmp_path / "SHA256SUMS"
    checksums.write_text(f"{core.file_hash(member)}  archive.json\n")
    package_hash = core.file_hash(checksums)
    assert handoff.checked_files(tmp_path, package_hash) == {member.name: digest(b"archive")}
    member.write_bytes(b"replacement")
    with pytest.raises(ValueError):
        handoff.checked_files(tmp_path, package_hash)
    checksums.write_text(f"{core.file_hash(member)}  archive.json\n")
    with pytest.raises(ValueError):
        handoff.checked_files(tmp_path, package_hash)


def test_flags_keeps_original_report_contract(tmp_path):
    from io import BytesIO
    from types import SimpleNamespace

    from release_job import verify_approved_selection
    from report_worker import digest, encode

    _, _, fields = input_files(tmp_path)
    fields.update(policy_fields())
    plan = dict(planned_active=fields["selected"], selection_sha256=fields["selection"],
                policy_sha256=fields["policy"], result_catalog_sha256=fields["catalog"],
                selection_logic_sha256=fields["selection_logic_sha256"])
    run = "f"*64
    raw = encode(dict(run_id=run, inputs={
        "catalog": {"country": "KR", "files": {"catalog/kr.parquet": {"sha256": fields["catalog"]}}},
        "core_policy": plan,
    }))
    spec = dict(mode="flags", report=digest(raw), report_run=run, report_version="version", **fields)

    def get_object(Bucket, Key, VersionId):
        assert (Bucket, Key, VersionId) == ("bucket", f"phase6/report/KR/results/{run}/manifest.json", "version")
        return dict(VersionId="version", ContentLength=len(raw), Body=BytesIO(raw))

    verify_approved_selection(SimpleNamespace(get_object=get_object), "bucket", spec)


def test_new_handoff_preserves_exact_pinned_dataset(tmp_path):
    from report_worker import digest, encode

    _, _, fields = input_files(tmp_path)
    fields.update(policy_fields())
    package = tmp_path / "package"
    (package / "catalog").mkdir(parents=True)
    catalog, selection, input_spec = input_files(package)
    catalog.rename(package / "catalog/kr.parquet")
    with duckdb.connect(config={"threads": 1}) as conn:
        conn.execute(
            "CREATE TEMP TABLE selected_core AS SELECT id::bigint id, 'KR' country, valid FROM read_csv_auto(?) WHERE selected",
            [str(selection)],
        )
        conn.execute("COPY selected_core TO '" + str(package / "core.parquet") + "' (FORMAT PARQUET)")
    release = dict(
        mode="report", deployment_approved=False, version=fields["policy_version"], content_check=[4, 4],
        **{k: input_spec[k] for k in ("selected", "catalog", "selection", "membership", "country")},
        **{k: fields[k] for k in ("policy", "selection_logic_sha256")},
    )
    (package / "release.json").write_bytes(encode(release))
    checksums = tmp_path / "SHA256SUMS"
    checksums.write_text("".join(
        f"{core.file_hash(file)}  {file.relative_to(package).as_posix()}\n"
        for file in sorted(package.rglob("*")) if file.is_file()
    ))
    expected = core.file_hash(checksums)
    release_sha = digest(encode(release))
    result = handoff.prepare_release(package, expected, checksums, release_sha)
    assert result["catalog_rows"] == 4 and result["selected"] == 3
    assert result["policy_manifest"] == release_sha and result["membership"] == input_spec["membership"]
    with pytest.raises(ValueError):
        handoff.prepare_release(package, expected, checksums, "f"*64)
