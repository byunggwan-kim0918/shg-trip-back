"""네트워크가 분리된 일회용 PG18 컨테이너에서만 실행하는 합성 전환 시험."""
from pathlib import Path
from tempfile import TemporaryDirectory

import psycopg
from pipeline import core_rebuild as core
from apply_release import apply_release, digest_records, prepare_cutover, restore_release


def refused(action):
    try:
        action()
    except ValueError:
        return
    raise AssertionError("차단되지 않은 상태 변경")


def check(conn):
    conn.execute("CREATE EXTENSION IF NOT EXISTS vector")
    conn.execute("""
        CREATE TABLE places(id bigint primary key, country text, active boolean, name text,
          region text default 'test', source text default 'test', deactivated_at timestamptz,
          deactivated_reason text, merged_into_id bigint, merge_relation text, enriched_at timestamptz,
          embedding halfvec(768), enrich_input_fp text, embedding_text_fp text,
          latitude numeric default 37, longitude numeric default 127, place_role text, category text,
          last_candidate_at timestamptz, opening_hours_source text, opening_hours text, traveler_fame int,
          wikidata_sitelinks int, user_rating_count int, missing_runs int, address text, photo text);
        CREATE TABLE place_enrich_requests(place_id bigint, claimed_until timestamptz, provider_stage text);
        CREATE TABLE itinerary_steps(id bigint primary key, place_id bigint references places);
        CREATE TABLE place_images(id bigint primary key, place_id bigint references places, credit text);
        CREATE TABLE place_source_refs(place_id bigint references places, source text, source_record_id text);
        INSERT INTO places(id,country,active,name,photo,enriched_at,embedding,enrich_input_fp,embedding_text_fp)
            VALUES(1,'KR',true,'','photo',now(),array_fill(1::real,ARRAY[768])::halfvec,'fp','efp'),
                  (2,'KR',true,'test',NULL,NULL,NULL,NULL,NULL),(3,'JP',true,'',NULL,NULL,NULL,NULL,NULL);
        INSERT INTO itinerary_steps VALUES (1,2);
        INSERT INTO place_images VALUES (1,1,'credit');
        INSERT INTO place_source_refs VALUES (1,'s','1');
    """)
    conn.execute("""
        ALTER TABLE places ADD COLUMN image_url text, ADD COLUMN image_license text,
            ADD COLUMN created_at timestamptz, ADD COLUMN updated_at timestamptz;
        ALTER TABLE place_images ADD COLUMN source text, ADD COLUMN status text,
            ADD COLUMN usage text, ADD COLUMN license text, ADD COLUMN checked_at timestamptz;
        CREATE TABLE api_call_usage(provider text,day date,calls int,failed_calls int);
        CREATE TABLE flyway_schema_history(version text,success boolean);
        CREATE TABLE alternative_options(place_id bigint, id bigint);
        CREATE TABLE itineraries(cover_place_id bigint, id bigint);
    """)
    conn.execute(next(Path('src/main/resources/db/migration').glob('V96__*.sql')).read_text())
    sql_text = Path("scripts/place_ops/cutover_baseline.sql").read_text().split("\n", 1)[1]
    for statement in sql_text.split(";"):
        if statement.strip():
            conn.execute(statement)
    with TemporaryDirectory() as tmp:
        folder = Path(tmp)/"approved"
        spec = prepare_cutover(conn, "KR", folder)
        assert spec["selected"] == 1 and spec["deactivated"] == 1 and spec["unchanged"] == 1
        spec.update(catalog="a"*64, generation=2, catalog_version="new")
        raw = (folder/"undo.csv").read_bytes()
    def apply(**extra):
        return apply_release(conn, spec | extra, "new")
    def snapshot():
        return conn.execute("SELECT * FROM places ORDER BY id").fetchall()
    initial = snapshot()
    refused(lambda: apply(membership="0"*64))
    refused(lambda: apply(baseline="0"*64))
    refused(lambda: apply(backup="0"*64))
    refused(lambda: apply(changed=2))
    conn.execute("INSERT INTO place_enrich_requests VALUES(1,NULL,'unsettled')")
    refused(apply)
    conn.execute("DELETE FROM place_enrich_requests")
    with psycopg.connect(conn.info.dsn, autocommit=True) as other:
        with other.transaction():
            other.execute("SELECT pg_advisory_xact_lock(hashtext('place-cycle:KR'))")
            refused(apply)
    assert snapshot() == initial
    assert apply()["changed"] == 1 and apply()["status"] == "UNCHANGED"
    assert not snapshot()[0][2] and snapshot()[2] == initial[2]
    conn.execute("INSERT INTO itinerary_steps VALUES(2,1)")
    refused(lambda: restore_release(conn, spec, raw+b"x"))
    refused(lambda: restore_release(conn, spec | dict(catalog_version="wrong"), raw))
    assert restore_release(conn, spec, raw) == 1 and snapshot() == initial
    assert conn.execute("SELECT count(*) FROM itinerary_steps").fetchone()[0] == 2
    assert conn.execute("SELECT credit FROM place_images").fetchone() == ("credit",)
    assert conn.execute("SELECT count(*) FROM place_catalog_releases").fetchone() == (0,)
    refused(lambda: restore_release(conn, spec, raw))
    spec.update(previous_pin=[1,"b"*64,"old"], previous="b"*64, references=digest_records(core.user_ref_counts(conn)))
    conn.execute("INSERT INTO place_catalog_releases(country,generation,sha256,object_version) VALUES('KR',1,%s,'old')", ("b"*64,))
    conn.execute("DELETE FROM itinerary_steps WHERE id=2")
    with TemporaryDirectory() as tmp:
        spec.update(prepare_cutover(conn, "KR", Path(tmp)/"second"))
    apply()
    restore_release(conn, spec, raw)
    assert list(conn.execute("SELECT generation,sha256,object_version FROM place_catalog_releases").fetchone()) == spec["previous_pin"]
    with TemporaryDirectory() as tmp:
        spec.update(prepare_cutover(conn, "KR", Path(tmp)/"third"))
    apply()
    conn.execute("UPDATE places SET photo='new' WHERE id=1")
    refused(lambda: restore_release(conn, spec, raw))
    assert conn.execute("SELECT photo,active FROM places WHERE id=1").fetchone() == ("new",False)
    print("PASS apply, conflict, replay, rollback, references, photo, previous pin, late write")


if __name__ == "__main__":
    with psycopg.connect("host=127.0.0.1 user=postgres dbname=postgres", autocommit=True) as conn:
        assert conn.execute("SELECT to_regclass('places') IS NULL AND current_setting('server_version_num')::int/10000=18").fetchone()[0]
        check(conn)
