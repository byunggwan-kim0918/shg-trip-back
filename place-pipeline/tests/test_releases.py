import json
import os
from datetime import datetime, timedelta, timezone

import pytest

duckdb = pytest.importorskip("duckdb")

from pipeline import releases  # noqa: E402

NOW = datetime(2026, 12, 20, tzinfo=timezone.utc)


def parquet(path, rows, columns=("id", "name")):
    con = duckdb.connect()
    select = ", ".join(f"'x' AS {c}" if c != "id" else "range AS id" for c in columns)
    con.execute(f"COPY (SELECT {select} FROM range({rows})) TO '{path}' (FORMAT parquet)")
    return {"rows": rows, "release": f"r{rows}"}


def current(tmp_path, rows=100, **manifest):
    target = str(tmp_path / "korea.parquet")
    parquet(target, rows)
    releases._write_manifest(target, dict({"rows": rows, "release": "2026-11-18.0",
                                           "fetched_at": "2026-11-24T00:00:00+00:00"}, **manifest))
    return target


def test_new_version_replaces_and_keeps_the_previous_one(tmp_path):
    target = current(tmp_path)
    tmp = releases._tmp(target)
    manifest = parquet(tmp, 120)
    releases._write_manifest(tmp, manifest)
    out = releases._replace(target, tmp, manifest, log=lambda m: None, version="r120")
    assert out["rows"] == 120 and out["previous_rows"] == 100
    assert releases._manifest(target)["rows"] == 120
    assert json.load(open(str(tmp_path / "korea.prev.parquet.manifest.json")))["rows"] == 100
    assert not os.path.exists(tmp)


def test_shrunken_or_column_dropping_version_is_not_swapped_in(tmp_path):
    target = current(tmp_path)
    tmp = releases._tmp(target)
    small = parquet(tmp, 50)
    with pytest.raises(releases.Rejected, match="줄었다"):
        releases._replace(target, tmp, small, log=lambda m: None, version="v-small")
    narrow = parquet(tmp, 100, columns=("id",))
    with pytest.raises(releases.Rejected, match="없는 열"):
        releases._replace(target, tmp, narrow, log=lambda m: None, version="v-narrow")
    assert releases._manifest(target)["rows"] == 100
    assert not os.path.exists(tmp)


def test_a_rejected_release_is_not_downloaded_again(tmp_path, monkeypatch):
    target = current(tmp_path)
    json.dump({"version": "2026-12-16.0", "reason": "줄었다"}, open(target + ".rejected.json", "w"))
    monkeypatch.setattr(releases, "_get", lambda url, limit=0: b"<Prefix>release/2026-12-16.0/</Prefix>")
    monkeypatch.setattr(releases.sources, "connect_overture", lambda con: pytest.fail("거부한 판을 다시 받지 않는다"))
    with pytest.raises(releases.Unchanged, match="검증에 실패한 판"):
        releases.overture({"where": "true", "scope": "korea"}, target, NOW, log=lambda m: None)


def test_overture_skips_when_the_listing_has_no_newer_release(tmp_path, monkeypatch):
    target = current(tmp_path)
    listing = b"<Prefix>release/2026-10-21.0/</Prefix><Prefix>release/2026-11-18.0/</Prefix>"
    monkeypatch.setattr(releases, "_get", lambda url, limit=0: listing)
    with pytest.raises(releases.Unchanged):
        releases.overture({"where": "true", "scope": "korea"}, target, NOW, log=lambda m: None)


def test_osm_is_not_checked_again_within_min_age(tmp_path, monkeypatch):
    target = current(tmp_path, fetched_at=(NOW - timedelta(days=3)).isoformat())
    monkeypatch.setattr(releases, "_get", lambda *a, **k: pytest.fail("최소 간격 안에서는 공급처에 묻지 않는다"))
    with pytest.raises(releases.Unchanged):
        releases.osm({"pbf_url": "https://download.geofabrik.de/asia/x.osm.pbf", "min_age": "30d"}, target, NOW, lambda m: None)


def test_atp_downloads_only_the_country_spiders_and_keeps_the_old_folder(tmp_path, monkeypatch):
    folder = tmp_path / "atp-kr"
    folder.mkdir()
    (folder / "old_kr.geojson").write_text(json.dumps({"features": [{}] * 3}))
    (folder / "manifest.json").write_text(json.dumps({"release": "run-1", "features": 3}))
    latest = {"run_id": "run-2", "output_url": "https://alltheplaces-data.openaddresses.io/runs/run-2/output.zip",
              "stats_url": "https://alltheplaces-data.openaddresses.io/runs/run-2/stats/_results.json"}
    stats = {"results": [{"spider": "bbq_kr", "features": 4}, {"spider": "lawson_jp", "features": 9},
                         {"spider": "kb_bank_kr", "features": 4},
                         {"spider": "empty_kr", "features": 0}]}
    monkeypatch.setattr(releases, "_get", lambda url, limit=0: json.dumps(latest if url == releases.ATP_LATEST else stats).encode())
    fetched = []

    def download(url, path, algorithm):
        fetched.append(url)
        kind = {"amenity": "restaurant"} if "bbq" in url else {"amenity": "bank"}
        open(path, "w").write(json.dumps({"features": [{"properties": kind}] * 4}))
        return "digest"
    monkeypatch.setattr(releases, "_download", download)
    monkeypatch.setattr(releases, "ATP_FILE_INTERVAL_SECONDS", 0)
    out = releases.atp({"suffix": "_kr"}, str(folder / "*_kr.geojson"), NOW, lambda m: None)
    assert out == {"release": "run-2", "spiders": 1, "features": 4, "failed_spiders": []}
    assert fetched == ["https://alltheplaces-data.openaddresses.io/runs/run-2/output/bbq_kr.geojson",
                       "https://alltheplaces-data.openaddresses.io/runs/run-2/output/kb_bank_kr.geojson"]
    assert sorted(os.listdir(folder)) == ["bbq_kr.geojson", "manifest.json"]
    assert (tmp_path / "atp-kr.prev" / "old_kr.geojson").exists()


def test_only_known_source_hosts_are_fetched():
    with pytest.raises(RuntimeError, match="허용하지 않은"):
        releases._check_host("https://169.254.169.254/latest/meta-data")
    with pytest.raises(RuntimeError, match="허용하지 않은"):
        releases._check_host("http://download.geofabrik.de/asia/japan-latest.osm.pbf")
    releases._check_host("https://download.geofabrik.de/asia/japan/japan-latest.osm.pbf")


def test_atp_does_not_download_spiders_already_found_to_be_off_topic(tmp_path, monkeypatch):
    folder = tmp_path / "atp-kr"
    folder.mkdir()
    (folder / "manifest.json").write_text(json.dumps({"release": "run-1", "features": 4, "excluded": ["kb_bank_kr"]}))
    latest = {"run_id": "run-2", "output_url": "https://alltheplaces-data.openaddresses.io/runs/run-2/output.zip",
              "stats_url": "https://alltheplaces-data.openaddresses.io/runs/run-2/stats/_results.json"}
    stats = {"results": [{"spider": "bbq_kr", "features": 4}, {"spider": "kb_bank_kr", "features": 4}]}
    monkeypatch.setattr(releases, "_get", lambda url, limit=0: json.dumps(latest if url == releases.ATP_LATEST else stats).encode())
    fetched = []

    def download(url, path, algorithm):
        fetched.append(url.rsplit("/", 1)[1])
        open(path, "w").write(json.dumps({"features": [{"properties": {"amenity": "restaurant"}}] * 4}))
        return "digest"
    monkeypatch.setattr(releases, "_download", download)
    monkeypatch.setattr(releases, "ATP_FILE_INTERVAL_SECONDS", 0)
    releases.atp({"suffix": "_kr"}, str(folder / "*_kr.geojson"), NOW, lambda m: None)
    assert fetched == ["bbq_kr.geojson"]
    assert json.load(open(folder / "manifest.json"))["excluded"] == ["kb_bank_kr"]


def test_one_broken_atp_spider_keeps_its_current_file_and_the_rest_update(tmp_path, monkeypatch):
    folder = tmp_path / "atp-kr"
    folder.mkdir()
    (folder / "bbq_kr.geojson").write_text(json.dumps({"features": [{"properties": {"amenity": "restaurant"}}] * 5}))
    (folder / "manifest.json").write_text(json.dumps({"release": "run-1", "features": 5,
                                                      "files": {"bbq_kr.geojson": {"features": 5, "sha256": "old"}}}))
    latest = {"run_id": "run-2", "output_url": "https://alltheplaces-data.openaddresses.io/runs/run-2/output.zip",
              "stats_url": "https://alltheplaces-data.openaddresses.io/runs/run-2/stats/_results.json"}
    stats = {"results": [{"spider": "bbq_kr", "features": 5}, {"spider": "lotteria_kr", "features": 3}]}
    monkeypatch.setattr(releases, "_get", lambda url, limit=0: json.dumps(latest if url == releases.ATP_LATEST else stats).encode())

    def download(url, path, algorithm):
        if "bbq" in url:
            raise OSError("404")
        open(path, "w").write(json.dumps({"features": [{"properties": {"amenity": "fast_food"}}] * 3}))
        return "new"
    monkeypatch.setattr(releases, "_download", download)
    monkeypatch.setattr(releases, "ATP_FILE_INTERVAL_SECONDS", 0)
    out = releases.atp({"suffix": "_kr"}, str(folder / "*_kr.geojson"), NOW, lambda m: None)
    assert out["failed_spiders"] == ["bbq_kr"] and out["features"] == 8
    assert sorted(os.listdir(folder)) == ["bbq_kr.geojson", "lotteria_kr.geojson", "manifest.json"]


def _wikidata_fakes(monkeypatch, rows, calls):
    from pipeline import wikidata as wd

    def pull(area, tmp, log):
        manifest = dict(parquet(tmp, rows, columns=("id", "qid")), release=NOW.date().isoformat())
        releases._write_manifest(tmp, manifest)
        return manifest

    def writer(name):
        def write(qids, path):
            calls.append(name)
            parquet(path, 1, columns=("qid",))
            releases._write_manifest(path, {"rows": 1})
        return write
    monkeypatch.setattr(wd, "pull", pull)
    for name in ("area", "brand", "business", "kind"):
        monkeypatch.setattr(wd, f"write_{name}_qids", writer(name))


WIKIDATA_SPEC = {"bbox": [124, 33, 132, 39], "scope": "korea", "country": "KR", "min_age": "30d"}


def _wikidata_current(tmp_path):
    target = str(tmp_path / "korea.parquet")
    parquet(target, 100, columns=("id", "qid"))
    releases._write_manifest(target, {"rows": 100, "release": "2026-11-01", "fetched_at": "2026-11-01T00:00:00+00:00"})
    return target


def test_wikidata_snapshot_and_its_lists_are_replaced_together(tmp_path, monkeypatch):
    target = _wikidata_current(tmp_path)
    calls = []
    _wikidata_fakes(monkeypatch, 110, calls)
    out = releases.wikidata(WIKIDATA_SPEC, target, NOW, log=lambda m: None)
    assert out["rows"] == 110 and calls == ["area", "brand", "business", "kind"]
    assert all(os.path.exists(releases.wikidata_list(target, n)) for n in ("area", "brand", "business", "kind"))
    assert not [f for f in os.listdir(tmp_path) if ".tmp" in f]


def test_rejected_wikidata_snapshot_skips_the_lists_and_is_not_pulled_again_within_min_age(tmp_path, monkeypatch):
    target = _wikidata_current(tmp_path)
    calls = []
    _wikidata_fakes(monkeypatch, 10, calls)
    with pytest.raises(releases.Rejected, match="줄었다"):
        releases.wikidata(WIKIDATA_SPEC, target, NOW, log=lambda m: None)
    assert calls == [] and releases._manifest(target)["rows"] == 100
    rejected = json.load(open(target + ".rejected.json"))
    json.dump(dict(rejected, at=NOW.isoformat()), open(target + ".rejected.json", "w"))
    monkeypatch.setattr("pipeline.wikidata.pull", lambda *a, **k: pytest.fail("거부한 뒤 최소 간격 안에는 다시 받지 않는다"))
    with pytest.raises(releases.Unchanged, match="검증에 실패한 판"):
        releases.wikidata(WIKIDATA_SPEC, target, NOW + timedelta(days=1), log=lambda m: None)
