import json

import pytest

from pipeline import countries, cycle, sync_report as report


@pytest.fixture
def pinned(tmp_path):
    version = tmp_path / "v1"
    (version / "catalog").mkdir(parents=True)
    (version / "manifest.json").write_text(json.dumps({"country": "KR", "version": "v1"}), encoding="utf-8")
    for relname in ("pool.parquet", "changes.parquet", "catalog/kr.parquet"):
        (version / relname).write_bytes(b"fixture")
    manifest = tmp_path / "input.json"
    config = countries.load("KR")
    report.pin(config, version, manifest)
    return config, version, manifest


def test_tampered_catalog_fails_before_db_and_unlocks(pinned, tmp_path, monkeypatch):
    config, version, manifest = pinned
    monkeypatch.setattr(cycle, "LOCK_DIR", str(tmp_path / "locks"))
    monkeypatch.setattr(report, "_snapshot", lambda *args: pytest.fail("DB contacted for altered input"))
    (version / "pool.parquet").write_bytes(b"altered")
    out = tmp_path / "out"
    argv = ["run", "--country", config.code, "--manifest", str(manifest), "--version-dir", str(version), "--out", str(out)]
    assert report.main(argv) == report.FAILED
    assert not out.exists()
    with cycle._file_lock(config.code):
        assert report.main(argv) == report.BUSY
    assert report.main(argv) == report.FAILED


def test_pinned_manifest_and_existing_output_are_never_overwritten(pinned, tmp_path):
    config, version, manifest = pinned
    original = manifest.read_bytes()
    (version / "pool.parquet").write_bytes(b"changed")
    with pytest.raises(FileExistsError):
        report.pin(config, version, manifest)
    assert manifest.read_bytes() == original
    with pytest.raises(ValueError, match="판 밖"):
        report.pin(config, version, version / "input.json")

    out = tmp_path / "out"
    out.mkdir()
    for i in range(2):
        staged = tmp_path / f"staged-{i}"
        staged.mkdir()
        (staged / "report.json").write_bytes(b"{}")
        (staged / "holds.parquet").write_bytes(b"hold")
        target = report._publish(staged, out, {"test": True})
    (target / "holds.parquet").write_bytes(b"corrupt")
    with pytest.raises(ValueError, match="손상"):
        report._publish(staged, out, {"test": True})
    assert (target / "holds.parquet").read_bytes() == b"corrupt"


def test_bundle_is_reproducible_and_rejects_mismatch(pinned, tmp_path):
    from pipeline import report_bundle as bundle
    config, version, manifest = pinned
    a, b = tmp_path / "a.tar", tmp_path / "b.tar"
    sha = bundle.pack(config, version, manifest, a)
    assert sha == bundle.pack(config, version, manifest, b)
    with pytest.raises(FileExistsError):
        bundle.pack(config, version, manifest, b)
    target = tmp_path / "target"
    target.mkdir()
    restored, spec = bundle.unpack(config, a, sha, target)
    assert spec.read_bytes() == manifest.read_bytes()
    assert report._files(restored, report._catalog_files(restored, "KR")) == json.loads(spec.read_bytes())["files"]
    for country, digest in [("JP", sha), ("KR", "0" * 64)]:
        dest = tmp_path / country
        dest.mkdir()
        with pytest.raises(report.InvalidReport):
            bundle.unpack(countries.load(country), a, digest, dest)
