"""ECS 작업 정의에 고정된 국가·판·역할로 전환 한 단계를 수행한다."""

from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import tempfile

import report_worker as worker
from transition import advance, approved, paid_action, reconcile_pending
from apply_release import apply_release, digest_records, membership, restore_release, version_key
import physical_release as physical
import physical_handoff
from image_delta import apply_images

PERFORMANCE_PROBES = ("search", "generation_replay", "itinerary_save", "itinerary_read")


class ReleaseStore(worker.Store):
    def __init__(self, client, bucket, country):
        super().__init__(client, bucket, country)
        self.prefix = f"phase6/release/{country}/"


def read_pin(conn, country):
    with conn.transaction():
        conn.execute("SET TRANSACTION READ ONLY")
        conn.execute("SET LOCAL statement_timeout='10s'")
        return conn.execute(
            "SELECT generation, sha256, object_version FROM place_catalog_releases WHERE country=%s",
            (country,),
        ).fetchone()


def receipt(client, bucket, prefix, release, spec, version):
    key = f"{prefix}attestation/{release}.json"
    obj = client.get_object(Bucket=bucket, Key=key)
    worker.require(0 < obj["ContentLength"] <= 32 * 1024)
    with obj["Body"] as body:
        observed = json.load(body)
    worker.require(
        observed["release"] == release
        and observed["catalog"] == spec["catalog"]
        and observed["object_version"] == version
        and observed["generation"] == spec["generation"]
    )
    for key in ("consumer", "search", "promotion", "itinerary"):
        worker.require(observed.get(key) is True)
    if spec.get("mode") == "physical":
        verify_performance(spec["performance_baseline"], observed["performance"])
    return observed


def verify_performance(baseline, observed):
    worker.require(re.fullmatch(worker.SHA, baseline["workload_sha256"]))
    worker.require(observed["workload_sha256"] == baseline["workload_sha256"])
    for operation in PERFORMANCE_PROBES:
        expected, actual = baseline["probes"][operation], observed["probes"][operation]
        worker.require(type(expected["samples"]) is int and expected["samples"] > 0)
        worker.require(type(actual["samples"]) is int and actual["samples"] == expected["samples"]
                       and type(actual["failed"]) is int and actual["failed"] == 0)
        worker.require(type(expected["p95_ms"]) is int and expected["p95_ms"] > 0)
        worker.require(type(actual["p95_ms"]) is int and 0 < actual["p95_ms"] <= expected["p95_ms"])


def read_undo(store, spec):
    version = spec["backup_version"]
    worker.require(version and version != "null")
    obj = store.get("undo/" + spec["backup"] + ".csv", version)
    with obj["Body"] as body:
        worker.require(obj.get("VersionId") == version and 0 <= obj["ContentLength"] <= 64 * 1024**2)
        raw = body.read()
    worker.require(worker.digest(raw) == spec["backup"])
    return raw


def download_pinned(client, bucket, key, version, sha, target, max_bytes=2 * 1024**3):
    worker.require(version not in (None, "", "null"))
    obj = client.get_object(Bucket=bucket, Key=key, VersionId=version)
    with obj["Body"] as body:
        worker.require(obj.get("VersionId") == version and 0 < obj["ContentLength"] <= max_bytes)
        digest = hashlib.sha256()
        size = 0
        with target.open("xb") as file:
            while block := body.read(1024 * 1024):
                size += len(block)
                worker.require(size <= obj["ContentLength"])
                digest.update(block)
                file.write(block)
        worker.require(size == obj["ContentLength"] and digest.hexdigest() == sha)


def physical_files(client, store, spec, folder, *, applying):
    code, sha = spec["country"], spec["catalog"]
    prefix = f"phase6/release/{code}/"
    archive = folder / "archive.csv.gz"
    undo = folder / "undo.json"
    # 64 MiB는 기존 플래그 복구와 동일한 상한이다. 영구 아카이브는 파일로 검증한다.
    download_pinned(client, store.bucket, f"{prefix}undo/{spec['backup']}.json",
                    spec["backup_version"], spec["backup"], undo, 64 * 1024**2)
    download_pinned(client, store.bucket,
                    f"catalog/releases/{code}/{sha}/archive/{spec['archive']}.csv.gz",
                    spec["archive_version"], spec["archive"], archive)
    worker.require(physical.archive_content(archive) == spec["archive_content"])
    if applying:
        catalog = folder / "catalog.parquet"
        selection = folder / "selection.csv"
        download_pinned(client, store.bucket, version_key(code, sha),
                        spec["catalog_version"], sha, catalog)
        download_pinned(client, store.bucket, f"{prefix}selection/{spec['selection']}.csv",
                        spec["selection_version"], spec["selection"], selection, 64 * 1024**2)
        return catalog, selection, json.loads(undo.read_bytes())
    return archive, json.loads(undo.read_bytes())


def verify_object(client, bucket, code, sha, version, *, expected_membership=None):
    worker.require(version and version != "null")
    obj = client.get_object(Bucket=bucket, Key=version_key(code, sha), VersionId=version)
    with obj["Body"] as body:
        worker.require(obj.get("VersionId") == version)
        digest = hashlib.sha256()
        with tempfile.NamedTemporaryFile(suffix=".parquet") as file:
            for block in iter(lambda: body.read(1024 * 1024), b""):
                digest.update(block)
                if expected_membership is not None:
                    file.write(block)
            worker.require(digest.hexdigest() == sha)
            if expected_membership is not None:
                file.flush()
                worker.require(membership(file.name, code, parquet=True) == expected_membership)


def verify_approved_selection(client, bucket, spec):
    code = spec["country"]
    version = spec["report_version"]
    worker.require(version not in (None, "", "null"))
    if spec.get("mode") == "physical":
        worker.require(worker.re.fullmatch(worker.SHA, spec["report"]))
        path = f"phase6/release/{code}/selection/{spec['report']}.json"
    else:
        worker.require(worker.re.fullmatch(worker.SHA, spec["report_run"]))
        path = f"phase6/report/{code}/results/{spec['report_run']}/manifest.json"
    obj = client.get_object(Bucket=bucket, Key=path, VersionId=version)
    with obj["Body"] as body:
        worker.require(obj.get("VersionId") == version and 0 < obj["ContentLength"] < 262144)
        raw = body.read()
    worker.require(len(raw) == obj["ContentLength"])
    if spec.get("mode") == "physical":
        physical_handoff.verify(raw, spec)
        return
    worker.require(worker.digest(raw) == spec["report"])
    signed = json.loads(raw)
    sha = spec["catalog"]
    worker.require(signed["run_id"] == spec["report_run"])
    pins = signed["inputs"]["catalog"]
    worker.require(
        pins["country"] == code and pins["files"][f"catalog/{code.lower()}.parquet"]["sha256"] == sha
    )
    approved_plan = signed["inputs"]["core_policy"]
    worker.require(approved_plan["planned_active"] == spec["selected"])
    for report_field, release_field in (("selection_sha256", "selection"), ("policy_sha256", "policy"),
                                        ("result_catalog_sha256", "catalog"),
                                        ("selection_logic_sha256", "selection_logic_sha256")):
        worker.require(approved_plan.get(report_field) == spec[release_field])


def apply_action(client, store, conn):
    def run(spec, release):
        bucket, code, sha = store.bucket, spec["country"], spec["catalog"]
        verify_approved_selection(client, bucket, spec)
        version = spec["catalog_version"]
        if spec["previous_pin"] is not None:
            _, previous, previous_version = spec["previous_pin"]
            worker.require(previous == spec["previous"])
            verify_object(client, bucket, code, previous, previous_version)
        if spec.get("mode") == "physical":
            physical.validate_spec(spec)
            with tempfile.TemporaryDirectory() as work:
                catalog, selection, undo = physical_files(client, store, spec, Path(work), applying=True)
                physical.install(conn, spec, catalog, selection, undo, release)
        else:
            verify_object(client, bucket, code, sha, version, expected_membership=spec["membership"])
            read_undo(store, spec)
            apply_release(conn, spec, version)
        return dict(ok=True, stage="apply", release=release, db=sha, references=spec["references"])

    return run


def verify_consumed(store, conn, spec, release):
    current = read_pin(conn, spec["country"])
    worker.require(current == (spec["generation"], spec["catalog"], spec["catalog_version"]))
    return receipt(store.client, store.bucket, store.prefix, release, spec, current[2])


def live_release(store, conn, spec):
    release = worker.digest(worker.encode(spec))
    state, _ = store.read()
    worker.require(state.get("release") == release and state.get("current") == spec["catalog"]
                   and state.get("phase") == "live" and state.get("pending") is None)
    verify_consumed(store, conn, spec, release)
    return release


def apply_image_manifest(client, store, conn, spec, approval):
    live_release(store, conn, spec)
    sha = approval["sha256"]
    worker.require(re.fullmatch(worker.SHA, sha))
    with tempfile.TemporaryDirectory() as work:
        file = Path(work) / "photos.json"
        download_pinned(client, store.bucket, f"{store.prefix}images/{sha}.json",
                        approval["object_version"], sha, file, 2 * 1024**2)
        return apply_images(conn, spec, json.loads(file.read_bytes()))


def run_maintenance(store, conn, spec, stage, scheduled_time, action, *, now=None):
    worker.require(stage in ("enrich", "embed"))
    worker.require(re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z", scheduled_time))
    scheduled = datetime.fromisoformat(scheduled_time.replace("Z", "+00:00"))
    worker.require(0 <= ((now or datetime.now(timezone.utc)) - scheduled).total_seconds() <= 600)
    country_lock = f"place-cycle:{spec['country']}"
    worker.require(conn.execute("SELECT pg_try_advisory_lock_shared(hashtext(%s))",
                                (country_lock,)).fetchone()[0])
    try:
        release = live_release(store, conn, spec)
        batch = worker.digest(worker.encode([release, scheduled_time]))
        # 장부 영수증은 예약 시각을 포함하므로 동일 이벤트가 다시 와도 발송하지 않는다.
        result = action(spec, batch)
        worker.require(result == {"release": batch, "stage": stage, "ok": True, "settled": True})
        return "SETTLED"
    finally:
        conn.execute("SELECT pg_advisory_unlock_shared(hashtext(%s))", (country_lock,))


def reconcile_database_stage(store, conn, spec, grant):
    """이미 반영된 DB·앱 증거로 제어 기록을 복구한다."""
    from pipeline import core_rebuild

    def inspect(stage, release):
        if stage == "rollback":
            prior = spec["previous_pin"]
            worker.require(read_pin(conn, spec["country"]) == (tuple(prior) if prior else None))
            obj = store.get(f"attestation/{release}-rollback.json")
            with obj["Body"] as body:
                worker.require(0 < obj["ContentLength"] <= 32768)
                result = json.load(body)
            worker.require(result["release"] == release and result["pin"] == prior
                           and result["catalog"] == spec["previous"] and result["references_preserved"] is True)
            return dict(result, verified=True, ok=True, stage=stage, db=spec["previous"],
                        references=spec["references"])
        worker.require(stage in ("apply", "publish", "confirm"))
        with conn.transaction():
            conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            conn.execute("SET LOCAL statement_timeout='20s'")
            current = conn.execute(
                "SELECT generation,sha256,object_version FROM place_catalog_releases WHERE country=%s",
                (spec["country"],),
            ).fetchone()
            worker.require(current == (spec["generation"], spec["catalog"], spec["catalog_version"]))
            count = conn.execute(
                "SELECT count(*) FROM places WHERE country=%s AND active AND merged_into_id IS NULL",
                (spec["country"],),
            ).fetchone()[0]
            worker.require(count == spec["selected"])
            if spec.get("mode") == "physical":
                physical_record = conn.execute(
                    "SELECT physical_receipt FROM place_catalog_releases WHERE country=%s", (spec["country"],)
                ).fetchone()[0]
                stored = physical_record[0] if physical_record else None
                worker.require(stored and stored["release"] == release
                    and tuple(stored["active_ids"]) == physical.active_ids_digest(conn, spec["country"]))
            worker.require(digest_records(core_rebuild.user_ref_counts(conn)) == spec["references"])
        result = receipt(store.client, store.bucket, store.prefix, release, spec, current[2]) if stage == "confirm" else {}
        return dict(result, verified=True, ok=True, release=release, stage=stage, db=current[1],
                    catalog=current[1], references=spec["references"])

    return reconcile_pending(store, spec, grant, inspect)


def main():
    import boto3
    from botocore.config import Config
    import psycopg
    from pipeline import countries, llm_budget
    from pipeline.cycle import JAVA_STAGE_FLAGS

    stage = os.environ["PLACE_RELEASE_STAGE"]
    raw = os.environ["PLACE_RELEASE_SPEC"].encode()
    spec = json.loads(raw)
    worker.require(worker.encode(spec) == raw)
    grant = json.loads(os.environ["PLACE_RELEASE_GRANT"])
    approved(spec, grant, stage)
    worker.require(countries.load(spec["country"]).raw.get("enabled") is True)
    timeout = int(os.environ["PLACE_RELEASE_TIMEOUT"])
    worker.require(60 <= timeout <= 43200)
    signal.alarm(timeout)
    client = boto3.client(
        "s3", config=Config(connect_timeout=5, read_timeout=30, retries={"total_max_attempts": 2})
    )
    store = ReleaseStore(client, os.environ["REPORT_BUCKET"], spec["country"])
    with psycopg.connect(os.environ["PLACE_RELEASE_DSN"], autocommit=True, connect_timeout=5) as conn:
        if stage == "images":
            counts = apply_image_manifest(client, store, conn, spec, json.loads(os.environ["PLACE_IMAGE_APPROVAL"]))
            print(json.dumps({"country": spec["country"], "stage": stage, **counts}))
            return
        if stage == "reconcile":
            phase = reconcile_database_stage(store, conn, spec, grant)
            print(json.dumps({"country": spec["country"], "stage": stage, "phase": phase}))
            return
        if stage == "apply":
            action = apply_action(client, store, conn)
        elif stage == "rollback":
            def action(spec, release):
                if spec["previous_pin"] is not None:
                    _, sha, version = spec["previous_pin"]
                    verify_object(client, store.bucket, spec["country"], sha, version)
                if spec.get("mode") == "physical":
                    physical.validate_spec(spec)
                    with tempfile.TemporaryDirectory() as work:
                        archive, undo = physical_files(client, store, spec, Path(work), applying=False)
                        physical.rollback(conn, spec, archive, undo, release)
                else:
                    restore_release(conn, spec, read_undo(store, spec))
                return {"stage": "rollback", "release": release, "awaiting_consumer": True}
        elif stage == "publish":

            def action(spec, release):
                # 게시 효과는 apply와 같은 DB 트랜잭션에서 발생한다. 이 단계는 판을 확인한다.
                current = read_pin(conn, spec["country"])
                worker.require(current == (spec["generation"], spec["catalog"], spec["catalog_version"]))
                return dict(
                    ok=True,
                    stage="publish",
                    release=release,
                    db=current[1],
                    catalog=current[1],
                    references=spec["references"],
                )
        elif stage == "confirm":
            observed = verify_consumed(store, conn, spec, worker.digest(worker.encode(spec)))

            def action(spec, release):
                return dict(
                    observed, ok=True, stage="confirm", db=spec["catalog"], references=spec["references"]
                )
        elif stage in ("enrich", "embed"):
            verify_consumed(store, conn, spec, worker.digest(worker.encode(spec)))
            with conn.transaction():
                conn.execute("SET TRANSACTION READ ONLY")
                conn.execute("SET LOCAL statement_timeout='20s'")
                pending = conn.execute(
                    "SELECT count(*) FROM places WHERE country=%s AND active AND embedding IS NULL",
                    (spec["country"],),
                ).fetchone()[0]

            def dispatch(settings, key):
                env = dict(os.environ, SPRING_PROFILES_ACTIVE="batch")
                env.update({flag: "false" for flag in JAVA_STAGE_FLAGS})
                env.update(settings)
                env.update(
                    BATCH_EMBEDDING_COUNTRY=spec["country"],
                    BATCH_ENRICH_COUNTRIES=spec["country"],
                    BATCH_ENRICH_MODE="v1",
                    SPRING_FLYWAY_ENABLED="false",
                    SPRING_MAIN_WEB_APPLICATION_TYPE="none",
                )
                with tempfile.TemporaryFile(mode="w+t", encoding="utf-8") as log:
                    result = subprocess.run(
                        ["java", "-jar", "/shg-app.jar"],
                        env=env,
                        stdout=log,
                        stderr=subprocess.STDOUT,
                        timeout=timeout - 10,
                        check=False,
                    )
                    log.seek(0)
                    lines = log.read()
                stopped = any(
                    s in lines
                    for s in (
                        "공급자 사용량 대조 필요",
                        "배치 결과 대기 실패",
                        "배치 결과 다운로드 실패",
                        "배치 결과 다운로드 중 예외",
                    )
                )
                return dict(exit=result.returncode, usage_confirmed=not stopped, log=lines)

            action = paid_action(stage, llm_budget.Ledger(), dispatch, pending, spec["api_limit"][stage])
            scheduled = os.environ.get("PLACE_MAINTENANCE_TIME")
            maintenance = os.environ.get("PLACE_MAINTENANCE_APPROVED") == "true"
            if scheduled is not None or maintenance:
                worker.require(maintenance and scheduled)
                result = run_maintenance(store, conn, spec, stage, scheduled, action)
                print(json.dumps({"country": spec["country"], "stage": stage, "status": result}))
                return
        else:
            raise ValueError("미지원 단계")
        # 첫 전환은 빈 제어 레코드에서 시작한다. 이후 전환은 별도 승인된 이전 판과 맞아야 한다.
        if stage == "apply" and spec["previous_pin"] is None and not store.read()[0]:
            store.put("control.json", worker.encode({"current": spec["previous"]}))
        phase = advance(store, spec, grant, stage, action)
        print(json.dumps({"country": spec["country"], "stage": stage, "phase": phase}))


if __name__ == "__main__":
    try:
        main()
    except physical.PhysicalIdentityMismatch as e:
        print(json.dumps({"status": "BLOCKED", "reason": str(e)}))
        raise SystemExit(1) from None
    except Exception as e:
        print(json.dumps({"status": "FAILED", "error": type(e).__name__}))
        raise SystemExit(1)
