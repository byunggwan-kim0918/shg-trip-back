import gzip
import json
import os
from pathlib import Path

import duckdb
import psycopg
import pytest

import physical_release as physical
import physical_handoff as handoff
from apply_release import digest_records, membership
from pipeline import core_rebuild as core


def input_files(root):
    catalog = root / "catalog.parquet"
    selection = root / "selection.csv"
    with duckdb.connect(config={"threads": 1}) as db:
        db.execute("""COPY (
          SELECT archive_id AS archive_place_id,selected AS in_postgres_core, 'KR' AS country,
              CASE WHEN archive_id=41 THEN 'tourapi:41' ELSE 'pg-place:'||archive_id END AS source_ref,name,NULL::VARCHAR AS name_ko,'address' AS address,
              37.1 AS latitude,127.1 AS longitude,'Park' AS category,'Seoul' AS region,'legacy' AS source,
              CASE WHEN archive_id=41 THEN 'fsq-match-41' END AS fsq_place_id,NULL::VARCHAR AS wikidata_id,NULL::INT AS wikidata_sitelinks,
              'SIGHT' AS place_role,NULL::VARCHAR AS cuisine, []::VARCHAR[] AS tags
          FROM (VALUES (41,true,'Known core'),(42,true,'New core'),(30,false,'Archived')) x(archive_id,selected,name)
        ) TO ? (FORMAT PARQUET)""", [str(catalog)])
    selection.write_text("id,valid,selected\n30,true,false\n41,true,true\n42,true,true\n")
    spec = dict(country="KR", catalog=core.file_hash(catalog), selection=core.file_hash(selection),
                selected=2, catalog_rows=3, membership=membership(selection, "KR", parquet=False))
    return catalog, selection, spec


def test_membership_checks_ids_at_same_count(tmp_path):
    catalog, selection, spec = input_files(tmp_path)
    assert membership(catalog, "KR", parquet=True) == spec["membership"]
    selection.write_text("id,valid,selected\n30,true,true\n41,true,false\n42,true,true\n")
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
        connection.execute("""
           CREATE TABLE places(
             id bigserial PRIMARY KEY,name text NOT NULL,name_ko text,address text NOT NULL,
             latitude numeric(10,8),longitude numeric(11,8),category text,region text,country text,
             source text,fsq_place_id text UNIQUE,tourapi_content_id text,wikidata_id text,wikidata_sitelinks int,
             place_role text,cuisine text,tags text[],active boolean NOT NULL DEFAULT true,
             merged_into_id bigint REFERENCES places(id),merge_relation text,deactivated_at timestamptz,deactivated_reason text,
             image_url text, image_credit text, enrich_input_fp text, created_at timestamptz DEFAULT now()
           );
           CREATE TABLE place_enrich_requests(
             place_id bigint PRIMARY KEY REFERENCES places(id) ON DELETE CASCADE,
             claimed_until timestamptz, provider_stage text
           );
           CREATE TABLE place_images(id bigint PRIMARY KEY,place_id bigint REFERENCES places(id),url text,license text);
           CREATE TABLE place_source_refs(source text,source_record_id text,place_id bigint REFERENCES places(id),
             PRIMARY KEY(source,source_record_id));
           CREATE TABLE place_facts(place_id bigint PRIMARY KEY REFERENCES places(id) ON DELETE CASCADE,facts jsonb);
           CREATE TABLE itinerary_steps(id bigint PRIMARY KEY,place_id bigint,transportation_route jsonb);
           CREATE TABLE itinerary_edit_events(payload jsonb);
           CREATE TABLE trip_chat_sessions(state jsonb);
           CREATE TABLE provider_records(id bigint PRIMARY KEY,place_id bigint REFERENCES places(id));
           INSERT INTO places(id,name,address,latitude,longitude,category,region,country,source,active,image_url,image_credit,enrich_input_fp) VALUES
             (10,'Known core','address',37.1,127.1,'Park','Seoul','KR','legacy',false,NULL,NULL,NULL),
             (20,'JSON protected','address',37.1,127.1,'Park','Seoul','KR','legacy',true,NULL,NULL,NULL),
             (21,'Itinerary protected','address',37.1,127.1,'Park','Seoul','KR','legacy',true,NULL,NULL,NULL),
             (22,'Expiring provider','address',37.1,127.1,'Park','Seoul','KR','legacy',true,NULL,NULL,NULL),
             (23,'Chat protected','address',37.1,127.1,'Park','Seoul','KR','legacy',true,NULL,NULL,NULL),
             (30,'Archived','address',37.1,127.1,'Park','Seoul','KR','legacy',true,'https://example.invalid/a','credit','model-input'),
             (80,'JP guard','address',37.1,127.1,'Park','Kyoto','JP','legacy',true,NULL,NULL,NULL);
           UPDATE places SET address='previous source address',fsq_place_id='fsq-match-41',tourapi_content_id='41' WHERE id=10;
           UPDATE places SET tourapi_content_id='41',merged_into_id=10,merge_relation='RELATED' WHERE id=30;
           INSERT INTO place_images VALUES(1,30,'https://example.invalid/a','CC BY 4.0');
           INSERT INTO place_source_refs VALUES('osm','30',30);
           INSERT INTO place_facts VALUES(30,'{"source":"sample"}');
           INSERT INTO itinerary_steps VALUES(1,21,NULL);
           INSERT INTO itinerary_edit_events VALUES('{"before":[20]}');
           INSERT INTO trip_chat_sessions VALUES('{"matches":{"saved":{"placeId":23}}}');
           INSERT INTO provider_records VALUES(1,22);
        """)
        migrations = Path("src/main/resources/db/migration")
        for number in (96, 97):
            connection.execute(next(migrations.glob(f"V{number}__*.sql")).read_text())
        connection.execute("INSERT INTO place_catalog_releases(country,generation,sha256,object_version) VALUES('JP',1,%s,'version')", ("e"*64,))
        yield connection


def test_physical_apply_and_rollback_with_new_user_reference(conn, tmp_path):
    catalog, selection, spec = input_files(tmp_path)
    artifacts = tmp_path / "artifacts"
    conn.execute("INSERT INTO itinerary_steps VALUES(3,30,NULL)")
    with pytest.raises(physical.PhysicalIdentityMismatch, match="tourapi_place_mismatch"):
        physical.prepare(conn, spec, catalog, selection, tmp_path / "identity-rejected")
    conn.execute("DELETE FROM itinerary_steps WHERE id=3")
    conn.execute("INSERT INTO place_source_refs VALUES('tourapi','41',30)")
    with pytest.raises(physical.PhysicalIdentityMismatch, match="linked_source_place_mismatch"):
        physical.prepare(conn, spec, catalog, selection, tmp_path / "owner-rejected")
    conn.execute("DELETE FROM place_source_refs WHERE source='tourapi' AND source_record_id='41'")
    prepared = physical.prepare(conn, spec, catalog, selection, artifacts)
    assert conn.execute("SELECT count(*) FROM places").fetchone()[0] == 7
    assert prepared["physical_counts"] == dict(inserted=1, retained_core=1, retained_user_references=3, retained_dependency_references=1, deleted=1, changed=5)
    archive = artifacts / "archive.csv.gz"
    with gzip.open(archive, "rt") as file:
        payload = file.read()
    assert all(value in payload for value in ("place_images", "CC BY 4.0", "place_facts", "place_source_refs", "model-input"))
    assert "provider_records" not in payload
    undo = json.loads((artifacts / "undo.json").read_bytes())
    spec.update(prepared)
    spec.update(policy_fields())
    spec.update(mode="physical", generation=2, catalog_version="catalog-v2", selection_version="selection-v2",
                archive_version="archive-v2", physical_logic_sha256=core.file_hash(Path(physical.__file__)),
                previous_pin=None, references=digest_records(core.user_ref_counts(conn)))
    key = "f"*64
    conn.execute("CREATE TABLE unknown_user_link(place_id bigint REFERENCES places(id) ON DELETE CASCADE)")
    with pytest.raises(ValueError):
        physical.install(conn, spec, catalog, selection, undo, key)
    conn.execute("DROP TABLE unknown_user_link")
    with pytest.raises(ValueError):
        physical.install(conn, {**spec, "archive_content": "c"*64}, catalog, selection, undo, key)
    assert conn.execute("SELECT count(*) FROM places").fetchone()[0] == 7
    assert physical.install(conn, spec, catalog, selection, undo, key) == "APPLIED"
    assert physical.install(conn, spec, catalog, selection, undo, key) == "UNCHANGED"
    new_id = conn.execute("SELECT id FROM places WHERE name='New core'").fetchone()[0]
    assert new_id > 80
    assert conn.execute("SELECT address FROM places WHERE id=10").fetchone() == ("previous source address",)
    assert conn.execute("SELECT id FROM places WHERE country='KR' AND active ORDER BY id").fetchall() == [(10,), (new_id,)]
    assert conn.execute("SELECT id FROM places WHERE country='KR' AND NOT active ORDER BY id").fetchall() == [(20,), (21,), (22,), (23,)]
    assert conn.execute("SELECT count(*) FROM place_images").fetchone()[0] == 0
    conn.execute("INSERT INTO itinerary_steps VALUES(2,%s,NULL)", (new_id,))
    conn.execute("""
        UPDATE places SET image_credit='newly verified credit',enrich_input_fp='post-release input' WHERE id=10
    """)
    conn.execute("UPDATE places SET deactivated_reason='manual' WHERE id=20")
    with pytest.raises(ValueError):
        physical.rollback(conn, spec, archive, undo, key)
    assert conn.execute("SELECT generation FROM place_catalog_releases WHERE country='KR'").fetchone() == (2,)
    assert conn.execute("SELECT active FROM places WHERE id=10").fetchone() == (True,)
    conn.execute("UPDATE places SET deactivated_reason='catalog' WHERE id=20")
    physical.rollback(conn, spec, archive, undo, key)
    assert conn.execute("SELECT place_id FROM itinerary_steps ORDER BY id").fetchall() == [(21,), (new_id,)]
    assert conn.execute("SELECT image_credit,enrich_input_fp,tourapi_content_id FROM places WHERE id=30").fetchone() == (
        "credit", "model-input", "41"
    )
    assert conn.execute("SELECT place_id,license FROM place_images").fetchall() == [(30, "CC BY 4.0")]
    assert conn.execute("SELECT place_id FROM place_source_refs").fetchall() == [(30,)]
    assert conn.execute("SELECT facts FROM place_facts").fetchone()[0] == {"source": "sample"}
    assert conn.execute("SELECT active,image_credit,enrich_input_fp FROM places WHERE id=10").fetchone() == (
        False, "newly verified credit", "post-release input"
    )
    assert conn.execute("SELECT country,generation FROM place_catalog_releases").fetchall() == [("JP", 1)]


def test_reviewed_mapping_preserves_ambiguous_rows_and_reuses_exact_tourapi_id(conn, tmp_path):
    catalog, selection, spec = input_files(tmp_path)
    conn.execute("""
        INSERT INTO places(id,name,address,latitude,longitude,category,region,country,source,active,image_credit)
        VALUES (11,'Known core','address',37.1,127.1,'Park','Seoul','KR','legacy',false,'kept alternate'),
               (50,'New core','address',37.1,127.1,'Park','Seoul','KR','legacy',true,'kept active'),
               (51,'New core','address',37.1,127.1,'Park','Seoul','KR','legacy',false,'kept inactive');
        INSERT INTO itinerary_steps VALUES(9,51,NULL);
        INSERT INTO place_images VALUES(9,51,'https://example.invalid/held','CC BY 4.0');
    """)
    with pytest.raises(physical.PhysicalIdentityMismatch, match="ambiguous_place_match") as error:
        physical.prepare(conn, spec, catalog, selection, tmp_path / "blocked")
    assert error.value.conflicts["conflicting_edges"] == 4
    assert error.value.conflicts["user_referenced_existing_rows"] == 1
    assert {e["source_ref"] for e in error.value.conflicts["edges"]} == {"tourapi:41", "pg-place:42"}
    spec["mapping_resolutions"] = [
        dict(archive_id=41,source_ref="tourapi:41",candidate_ids=[10,11],keep_id=10),
        dict(archive_id=42,source_ref="pg-place:42",candidate_ids=[50,51],keep_id=None),
    ]
    drifted = [spec["mapping_resolutions"][0] | {"candidate_ids": [10,12]}, spec["mapping_resolutions"][1]]
    with pytest.raises(physical.PhysicalIdentityMismatch, match="mapping_review_drift") as drift:
        physical.prepare(conn, spec | {"mapping_resolutions": drifted}, catalog, selection, tmp_path / "drifted")
    assert [m["id"] for m in drift.value.conflicts["observed"]] == [10,11]
    artifacts = tmp_path / "reviewed"
    spec.update(physical.prepare(conn, spec, catalog, selection, artifacts), **policy_fields(),
                mode="physical", generation=2, catalog_version="catalog-v2", selection_version="selection-v2",
                archive_version="archive-v2", physical_logic_sha256=core.file_hash(Path(physical.__file__)),
                previous_pin=None)
    undo = json.loads((artifacts / "undo.json").read_bytes())
    before = conn.execute("SELECT id,xmin::text,active,image_credit FROM places WHERE id IN (11,50,51) ORDER BY id").fetchall()
    key = "f"*64
    assert spec["physical_counts"]["retained_core"] == 1
    assert spec["physical_counts"]["inserted"] == 0
    assert physical.install(conn, spec, catalog, selection, undo, key) == "APPLIED"
    assert physical.install(conn, spec, catalog, selection, undo, key) == "UNCHANGED"
    assert conn.execute("SELECT id FROM places WHERE country='KR' AND active ORDER BY id").fetchall() == [(10,), (50,)]
    receipt = conn.execute("SELECT physical_receipt FROM place_catalog_releases WHERE country='KR'").fetchone()[0]
    assert receipt["mapping_held_ids"] == [11,50,51]
    assert receipt["mapping_held_source_refs"] == ["pg-place:42"]
    assert receipt["mapping_resolved_refs"] == {"tourapi:41": 10}
    physical.rollback(conn, spec, artifacts / "archive.csv.gz", undo, key)
    assert conn.execute("SELECT id,xmin::text,active,image_credit FROM places WHERE id IN (11,50,51) ORDER BY id").fetchall() == before
    assert conn.execute("SELECT place_id FROM itinerary_steps WHERE id=9").fetchone() == (51,)
    assert conn.execute("SELECT place_id FROM place_images WHERE id=9").fetchone() == (51,)


def test_worker_fetches_pinned_physical_artifacts(tmp_path):
    from io import BytesIO
    from types import SimpleNamespace

    from release_job import physical_files
    from report_worker import digest

    code = "KR"
    catalog = b"catalog"
    selection = b"selection"
    undo = b'{"flags":[]}'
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
    assert found_undo == {"flags": []}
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
    for replacement in (dict(policy_version="old"), dict(selected=3), dict(catalog_rows=4),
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
        conn.execute("COPY selected_core TO ? (FORMAT PARQUET)", [str(package / "core.parquet")])
    release = dict(
        mode="report", deployment_approved=False, version=fields["policy_version"], content_check=[3, 3],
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
    assert result["catalog_rows"] == 3 and result["selected"] == 2
    assert result["policy_manifest"] == release_sha and result["membership"] == input_spec["membership"]
    with pytest.raises(ValueError):
        handoff.prepare_release(package, expected, checksums, "f"*64)
