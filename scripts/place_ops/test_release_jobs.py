from datetime import datetime, timezone
from io import BytesIO
import json
from types import SimpleNamespace

import pytest

from apply_release import version_key
import release_job
from release_job import PERFORMANCE_PROBES, receipt, verify_performance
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


def test_physical_confirm_requires_matched_workload_without_regressions():
    baseline = dict(workload_sha256="b" * 64, probes={
        operation: dict(samples=6, p95_ms=3000) for operation in PERFORMANCE_PROBES
    })
    observed = dict(workload_sha256=baseline["workload_sha256"], probes={
        operation: dict(samples=6, p95_ms=2800, failed=0) for operation in PERFORMANCE_PROBES
    })
    verify_performance(baseline, observed)
    with pytest.raises(ValueError):
        verify_performance(baseline, {**observed, "workload_sha256": "c" * 64})
    for key, bad in [("samples", 5), ("p95_ms", 3001), ("failed", 1)]:
        with pytest.raises(ValueError):
            verify_performance(baseline, {**observed, "probes": {
                **observed["probes"], "itinerary_save": {**observed["probes"]["itinerary_save"], key: bad},
            }})


def test_maintenance_uses_one_receipt_per_slot_and_checks_country_lock(monkeypatch):
    spec = dict(country="KR", catalog="hash")
    scheduled = "2026-12-07T06:30:00Z"
    now = datetime(2026, 12, 7, 6, 33, tzinfo=timezone.utc)
    available = True
    queries, dispatched = [], []

    def execute(sql, params):
        queries.append((sql, params))
        return SimpleNamespace(fetchone=lambda: (available,))

    def action(spec, batch):
        assert spec["country"] == "KR"
        if batch in dispatched:
            raise ValueError("duplicate reservation")
        dispatched.append(batch)
        return dict(release=batch, stage="enrich", ok=True, settled=True)

    monkeypatch.setattr(release_job, "live_release", lambda *_: "r" * 64)
    conn = SimpleNamespace(execute=execute)
    run = release_job.run_maintenance
    assert run(None, conn, spec, "enrich", scheduled, action, now=now) == "SETTLED"
    with pytest.raises(ValueError, match="duplicate reservation"):
        run(None, conn, spec, "enrich", scheduled, action, now=now)
    assert len(dispatched) == 1
    assert queries[-1] == ("SELECT pg_advisory_unlock_shared(hashtext(%s))", ("place-cycle:KR",))
    available = False
    with pytest.raises(ValueError):
        run(None, conn, spec, "enrich", "2026-12-07T06:32:00Z", action, now=now)
    with pytest.raises(ValueError):
        run(None, conn, spec, "enrich", "2026-12-07T05:30:00Z", action, now=now)
    assert len(dispatched) == 1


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


def test_physical_reconcile_accepts_the_recorded_database_state(monkeypatch):
    from contextlib import nullcontext
    import pipeline
    import release_job
    from test_operations import RELEASE, grant, ready
    from transition import advance

    spec = dict(RELEASE, mode="physical", selected=3)
    key = worker.digest(worker.encode(spec))
    monkeypatch.setattr(pipeline, "core_rebuild", SimpleNamespace(), raising=False)
    monkeypatch.setattr(release_job.physical, "active_ids_digest", lambda *_: (3, "ids"))
    store = ready()

    def interrupted(*args):
        raise TimeoutError()

    def execute(query, *args):
        if "physical_receipt" in query:
            row = ({"release": key, "active_ids": [3, "ids"]},)
        elif "count(*)" in query:
            row = (3,)
        else:
            row = (spec["generation"], spec["catalog"], spec["catalog_version"])
        return SimpleNamespace(fetchone=lambda: row)

    allowed = dict(grant("apply"), release=key)
    with pytest.raises(TimeoutError):
        advance(store, spec, allowed, "apply", interrupted)
    conn = SimpleNamespace(transaction=nullcontext, execute=execute)
    assert release_job.reconcile_database_stage(store, conn, spec, dict(allowed, stage="reconcile")) == "apply"


def test_operator_request_matches_the_worker_approval():
    import json
    import operate
    from transition import approved
    from test_operations import RELEASE

    raw = operate.encode(RELEASE)
    assert raw == worker.encode(RELEASE)
    override = json.loads(operate.overrides("apply", raw, 3600))["containerOverrides"][0]
    env = {item["name"]: item["value"] for item in override["environment"]}
    assert override["name"] == "release" and env["PLACE_RELEASE_SPEC"].encode() == raw
    approved(RELEASE, json.loads(env["PLACE_RELEASE_GRANT"]), "apply")
    with pytest.raises(SystemExit):
        operate.parse(["run", "prepare", "--spec", "request.json"])


def test_release_image_context_holds_every_copied_file(tmp_path):
    from pathlib import Path
    import re
    import operate

    jar = tmp_path / "app.jar"
    jar.write_bytes(b"jar")
    context = tmp_path / "context"
    context.mkdir()
    operate.build_context(context, jar)
    dockerfile = (operate.ROOT / "scripts/place_ops/release.Dockerfile").read_text()
    for line in re.findall(r"^COPY (?!--from)(.+)$", dockerfile, re.MULTILINE):
        for source in line.split()[:-1]:
            assert (context / source).exists(), source


def test_abort_releases_only_a_stage_that_never_reached_the_database():
    from contextlib import nullcontext
    from release_job import abort_pending
    from test_operations import RELEASE, grant, ready
    from transition import advance

    pin = (RELEASE["generation"], RELEASE["catalog"], RELEASE["catalog_version"])

    def database(row):
        return SimpleNamespace(transaction=nullcontext,
                               execute=lambda *_: SimpleNamespace(fetchone=lambda: row))

    def failed(*args):
        raise TimeoutError()

    store = ready()
    with pytest.raises(TimeoutError):
        advance(store, RELEASE, grant("apply"), "apply", failed)
    with pytest.raises(ValueError):
        abort_pending(store, database(pin), RELEASE, grant("abort"))
    assert abort_pending(store, database(None), RELEASE, grant("abort")) == "apply"
    assert advance(store, RELEASE, grant("apply"), "apply", lambda spec, key: dict(
        ok=True, stage="apply", release=key, db=spec["catalog"], references=spec["references"])) == "apply"
    with pytest.raises(TimeoutError):
        advance(store, RELEASE, grant("rollback"), "rollback", failed)
    with pytest.raises(ValueError):
        abort_pending(store, database(None), RELEASE, grant("abort"))
    assert abort_pending(store, database(pin), RELEASE, grant("abort")) == "rollback"
    assert store.value["phase"] == "apply" and "pending" not in store.value


def test_untrusted_response_or_backup_is_rejected():
    from release_job import verify_object, read_undo
    sha = worker.digest(b"catalog")
    for response, body in [(None, b"catalog"), ("v0", b"catalog"), ("v1", b"changed"), ("v1", b"catalog")]:
        def get(**kwargs):
            assert kwargs["VersionId"] == "v1"
            return dict(Body=BytesIO(body), VersionId=response, ContentLength=len(body))

        def verify():
            verify_object(SimpleNamespace(get_object=get), "bucket", "KR", sha, "v1")

        def backup():
            return read_undo(SimpleNamespace(get=lambda key, v: get(VersionId=v)),
                             dict(backup=sha, backup_version="v1"))

        if response == "v1" and body == b"catalog":
            verify()
            assert backup() == body
        else:
            for check in (verify, backup):
                with pytest.raises(ValueError):
                    check()


def test_rollback_cannot_be_reported_as_live_before_consumer_check():
    from test_operations import RELEASE, grant, ready, action
    from transition import advance, reconcile_pending
    store = ready()
    for stage in ("apply", "publish", "confirm"):
        advance(store, RELEASE, grant(stage), stage, action(stage))
    assert store.value["phase"] == "live"
    assert store.value["completed"] == ["apply", "publish", "confirm"]
    assert advance(store, RELEASE, grant("rollback"), "rollback",
                   lambda *_: {"awaiting_consumer": True}) == "ROLLBACK_AWAITING_CONSUMER"
    for step in ("apply", "enrich", "rollback"):
        with pytest.raises(ValueError):
            advance(store, RELEASE, grant(step), step, None)
    assert reconcile_pending(store, RELEASE, grant("reconcile"),
        lambda stage, key: dict(action(stage)(RELEASE, key), verified=True)) == "rolled_back"
    assert advance(store, RELEASE, grant("rollback"), "rollback", None) == "UNCHANGED"
