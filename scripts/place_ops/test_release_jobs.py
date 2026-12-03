from io import BytesIO
import json
from types import SimpleNamespace

import pytest

from apply_release import version_key
from release_job import receipt
from source_job import restore_inputs
import report_worker as worker


def test_immutable_catalog_key():
    assert version_key("KR", "a" * 64) == f"catalog/releases/KR/{'a' * 64}/kr.parquet"
    with pytest.raises(ValueError):
        version_key("KR", "b" * 63)


def test_consumer_receipt_checks_all_evidence():
    spec = dict(catalog="verified", generation=20)
    values = dict(
        release="release",
        catalog="verified",
        object_version="v1",
        generation=20,
        consumer=True,
        search=True,
        promotion=True,
        itinerary=True,
    )

    def fetch(**kwargs):
        raw = json.dumps(values).encode()
        return dict(Body=BytesIO(raw), ContentLength=len(raw))

    s3 = SimpleNamespace(get_object=fetch)
    assert receipt(s3, "bucket", "phase6/release/KR/", "release", spec, "v1") == values
    for key, bad in [("object_version", "v0"), ("generation", 19), ("promotion", False)]:
        correct = values[key]
        values[key] = bad
        with pytest.raises(ValueError):
            receipt(s3, "bucket", "phase6/release/KR/", "release", spec, "v1")
        values[key] = correct


def test_source_snapshot_verifies_and_reuses_exact_version(tmp_path):
    seed, cache = b"seed", b"cached"
    path = "build/sources/public/place.parquet"
    entry = dict(path=path, sha=worker.digest(seed), version="s1", bytes=len(seed))
    newer = dict(path=path, sha=worker.digest(cache), version="c1", bytes=len(cache))
    raw = worker.encode(dict(country="KR", files=[entry]))
    calls = []

    def get(key, version):
        calls.append((key, version))
        value = raw if key.endswith("manifest.json") else cache
        return dict(Body=BytesIO(value), ContentLength=len(value))

    spec = dict(input_sha=worker.digest(raw), input_version="m1", cache_paths=[path], input_byte_limit=16)
    restore_inputs(SimpleNamespace(get=get), SimpleNamespace(code="KR"), spec, tmp_path, [newer])
    assert calls[-1] == ("cache/" + newer["sha"], "c1")
    assert (tmp_path / path).read_bytes() == cache


def test_source_fingerprint_uses_content_and_relative_paths(tmp_path):
    from source_job import portable_source_digest

    def fingerprint(name, contents):
        root = tmp_path / name
        file = root / "build/sources/osm/places.parquet"
        file.parent.mkdir(parents=True)
        file.write_bytes(contents)
        config = SimpleNamespace(sources={"osm":"build/sources/osm/places.parquet"},path=lambda path:str(root/path))
        return portable_source_digest(config,root)

    assert fingerprint("first",b"same") == fingerprint("second",b"same")
    assert fingerprint("third",b"changed") != fingerprint("fourth",b"same")


def test_reconcile_leaves_unconfirmed_database_change_pending(monkeypatch):
    from contextlib import nullcontext
    import pipeline
    from release_job import reconcile_database_stage
    from test_operations import RELEASE, grant, ready
    from transition import advance

    monkeypatch.setattr(pipeline, "core_rebuild", SimpleNamespace(), raising=False)
    store = ready()

    def interrupted(*args):
        raise TimeoutError()

    with pytest.raises(TimeoutError):
        advance(store, RELEASE, grant("apply"), "apply", interrupted)
    conn = SimpleNamespace(
        transaction=nullcontext,
        execute=lambda *args: SimpleNamespace(fetchone=lambda: (0, RELEASE["previous"], "old-version")),
    )
    with pytest.raises(ValueError):
        reconcile_database_stage(store, conn, RELEASE, grant("reconcile"))
    assert store.value["pending"] == "apply"
