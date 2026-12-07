import os

import psycopg
import pytest

from image_delta import apply_images
from report_worker import digest


def test_same_catalog_image_batch_preserves_existing_writes():
    dsn = os.environ.get("PLACE_PHYSICAL_TEST_DSN")
    if not dsn:
        pytest.skip("disposable PostgreSQL fixture only")
    spec = {"country": "KR", "generation": 2, "catalog": "a" * 64, "catalog_version": "kr-version"}
    pin = [2, "a" * 64, "kr-version"]
    common = dict(country="KR", status="APPROVED", apply=True, live_recheck_required=False, usage="SERVE",
                  sha256="b" * 64, provider="commons", basis="commons_geo", license="CC BY 4.0",
                  credit="Author", page="https://example.invalid/proof", mime="image/jpeg",
                  width=800, height=600, bytes=1000)
    manifest = dict(schema=1, country="KR", pin=pin, reviewed=True, photos=[
        dict(common, ref="overture:empty", action="new_cover",
             url="https://example.invalid/new", old_url_sha256=None),
        dict(common, ref="fsq:metadata", action="complete_attribution",
             url="https://example.invalid/existing", old_url_sha256=digest(b"https://example.invalid/existing")),
        dict(common, ref="tourapi:gallery", action="reuse_if_not_present",
             url="https://example.invalid/gallery", old_url_sha256=digest(b"https://example.invalid/cover")),
        dict(common, ref="fsq:new-owner", action="new_cover",
             url="https://example.invalid/other", old_url_sha256=None),
        dict(common, ref="fsq:foreign", action="new_cover",
             url="https://example.invalid/foreign", old_url_sha256=None),
    ])
    with psycopg.connect(dsn, autocommit=True) as conn:
        assert conn.info.host in ("127.0.0.1", "::1", "localhost")
        assert conn.info.dbname == "trip_core_rebuild_physical_test"
        conn.execute("""
            CREATE TEMP TABLE place_catalog_releases(country text, generation int, sha256 text, object_version text);
            CREATE TEMP TABLE places(id int PRIMARY KEY, country text, active boolean DEFAULT true, merged_into_id int,
                image_url text, image_source_url text, image_license text, image_credit text);
            CREATE TEMP TABLE place_source_refs(source text, source_record_id text, place_id int);
            CREATE TEMP TABLE place_images(place_id int,url text,source text,page_url text,usage text,license text,
                credit text,width int,height int,bytes int,content_type text,match_basis text,status text,
                checked_at timestamptz,display_rank smallint,UNIQUE(place_id,url));
            INSERT INTO places(id,country,image_url,image_credit) VALUES
              (1,'KR',NULL,NULL),(2,'KR','https://example.invalid/existing','Author'),
              (3,'KR','https://example.invalid/cover','Existing author'),
              (4,'KR','https://example.invalid/after-report','Other author'),(5,'JP',NULL,NULL);
            INSERT INTO place_source_refs VALUES ('overture','empty',1),('fsq','metadata',2),
              ('tourapi','gallery',3),('fsq','new-owner',4),('fsq','foreign',5);
            INSERT INTO place_images(place_id,url,display_rank) VALUES(3,'https://example.invalid/existing-gallery',1);
        """)
        conn.execute("INSERT INTO place_catalog_releases VALUES('KR',%s,%s,%s)", pin)
        with pytest.raises(ValueError):
            apply_images(conn, spec, {**manifest, "photos": [{**manifest["photos"][0], "apply": False}]})
        with pytest.raises(ValueError):
            apply_images(conn, spec, {**manifest, "pin": [1, "a" * 64, "kr-version"]})
        assert apply_images(conn, spec, manifest) == dict(covers=1, attribution=1, gallery=1, unchanged=0, held=2)
        assert apply_images(conn, spec, manifest) == dict(covers=0, attribution=0, gallery=0, unchanged=3, held=2)
        assert conn.execute("SELECT id,image_url FROM places ORDER BY id").fetchall() == [
            (1, "https://example.invalid/new"), (2, "https://example.invalid/existing"),
            (3, "https://example.invalid/cover"), (4, "https://example.invalid/after-report"), (5, None),
        ]
        assert conn.execute("SELECT display_rank FROM place_images ORDER BY display_rank").fetchall() == [(1,), (2,)]
        assert conn.execute("SELECT generation,sha256,object_version FROM place_catalog_releases").fetchone() == tuple(pin)
