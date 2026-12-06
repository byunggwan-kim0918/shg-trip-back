"""국가별 고정 작업 정의만 신뢰한다. 운영 카탈로그와 DB에는 게시하지 않는다."""

import base64
import hashlib
import json
import os
from pathlib import Path
import re
import resource
import signal
import sys
import tempfile
import time
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "pilot"))
import report_job
from pipeline import report_bundle, sync_report

SHA = r"[0-9a-f]{64}"


def require(ok):
    if not ok:
        raise ValueError("승인된 입력 또는 검증 결과 불일치")


def encode(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":")).encode()


def digest(body):
    return hashlib.sha256(body).hexdigest()


class Store:
    def __init__(self, client, bucket, code):
        self.client, self.bucket, self.prefix = client, bucket, "phase6/report/" + code + "/"

    def get(self, key, version=None):
        args = {"VersionId": version} if version else {}
        return self.client.get_object(Bucket=self.bucket, Key=self.prefix + key, **args)

    def read(self):
        key = self.prefix + "control.json"
        found = self.client.list_objects_v2(Bucket=self.bucket, Prefix=key, MaxKeys=1)
        if not any(item["Key"] == key for item in found.get("Contents", [])):
            return {}, None
        obj = self.get("control.json")
        return json.loads(obj["Body"].read()), obj["ETag"]

    def put(self, key, body, etag=None):
        condition = {"IfMatch": etag} if etag else {"IfNoneMatch": "*"}
        return self.client.put_object(
            Bucket=self.bucket,
            Key=self.prefix + key,
            Body=body,
            ChecksumSHA256=base64.b64encode(hashlib.sha256(body).digest()).decode(),
            **condition,
        )["ETag"]

    def complete(self, spec):
        key = "results/ready/{generation}/{sha256}/{policy_sha256}/done".format(**spec)
        try:
            self.put(key, b"1")
        except self.client.exceptions.ClientError as error:
            if error.response["ResponseMetadata"]["HTTPStatusCode"] != 412:
                raise

    def artifact(self, key, path):
        sha = report_bundle.checksum(path)
        with path.open("rb") as body:
            try:
                return self.client.put_object(
                    Bucket=self.bucket,
                    Key=self.prefix + key,
                    Body=body,
                    ChecksumSHA256=base64.b64encode(bytes.fromhex(sha)).decode(),
                    IfNoneMatch="*",
                )
            except self.client.exceptions.ClientError as error:
                if error.response["ResponseMetadata"]["HTTPStatusCode"] != 412:
                    raise
                check = hashlib.sha256()
                existing = self.get(key)
                with existing["Body"] as source:
                    for part in source.iter_chunks(chunk_size=1024 * 1024):
                        check.update(part)
                if check.hexdigest() != sha:
                    raise ValueError("기존 산출물 불일치")
                return existing


def claim(store, spec, now):
    state, etag = store.read()
    generation = spec["generation"]
    key = digest(encode(spec))
    if state:
        require(generation >= state["generation"])
        if generation == state["generation"]:
            require(state["key"] == key)
            if state["status"] == "DONE":
                return None
        if state["status"] == "RUNNING" and state["expires"] > now:
            raise sync_report.Busy(spec["country"])
    attempts = state.get("attempts", 0) if state.get("key") == key else 0
    require(attempts < 3)
    record = dict(
        generation=generation,
        key=key,
        attempts=attempts + 1,
        owner=uuid.uuid4().hex,
        status="RUNNING",
        expires=now + spec["timeout"] + 120,
        last_success=state.get("last_success"),
    )
    return record, store.put("control.json", encode(record), etag)


def download(store, spec, folder):
    pin = spec["sha256"]
    bundle = folder / "catalog.tar"
    obj = store.get("inputs/" + pin + "/catalog.tar", spec["version_id"])
    require(0 < obj["ContentLength"] <= 2 * 1024**3)
    with bundle.open("xb") as out:
        for part in obj["Body"].iter_chunks(chunk_size=1024 * 1024):
            out.write(part)
    require(report_bundle.checksum(bundle) == pin)
    policy = folder / "policy"
    policy.mkdir()
    prefix = "inputs/" + spec["policy_sha256"] + "/"
    for name in ("policy-manifest.json", "core-plan.json", "validation.json"):
        version = spec["policy_version_id"] if name == "policy-manifest.json" else None
        obj = store.get(prefix + name, version)
        require(0 < obj["ContentLength"] <= 65536)
        (policy / name).write_bytes(obj["Body"].read())
    return bundle, policy


def binding(policy, catalog, spec):
    plan = json.loads((policy / "core-plan.json").read_bytes())
    checks = json.loads((policy / "validation.json").read_bytes())
    require(checks.get("matches_isolated_rebuild") is True)
    for field in ("result_catalog_sha256", "selection_sha256", "policy_sha256"):
        require(re.fullmatch(SHA, plan.get(field, "")) and plan[field] == spec["rebuild"][field])
    require(plan.get("selection_logic_sha256") == spec["rebuild"].get("selection_logic_sha256"))
    require(
        plan["result_catalog_sha256"]
        == catalog["files"]["catalog/" + spec["country"].lower() + ".parquet"]["sha256"]
    )
    require(plan["planned_active"] == spec["rebuild"]["selected"] and plan["planned_active"] > 0)


def run(store, spec):
    code = spec["country"]
    require(re.fullmatch("[A-Z]{2}", code) and spec["generation"] > 0 and 60 <= spec["timeout"] <= 3600)
    require(all(re.fullmatch(SHA, spec[k]) for k in ("sha256", "policy_sha256")))
    require(all(spec[k].strip() not in ("", "null") for k in ("version_id", "policy_version_id")))
    config = report_job.countries.load(code)
    require(
        config.code == code
        and config.raw.get("enabled") is True
        and config.raw["build"]["sync_mode"] == "report"
    )
    start = time.time()
    lease = claim(store, spec, int(start))
    if not lease:
        store.complete(spec)
        print(encode(dict(country=code, status="UNCHANGED")).decode())
        return 0
    state, etag = lease
    stage = "download"
    try:
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            bundle, policy = download(store, spec, root)
            fetched = time.time() - start
            stage = "report"
            rc = report_job.execute(
                code,
                "report",
                bundle,
                spec["sha256"],
                root,
                policy,
                spec["policy_sha256"],
                targets={code: spec},
            )
            if rc:
                raise sync_report.Busy(code) if rc == 75 else RuntimeError("대조 실패")
            (result,) = (root / code).iterdir()
            manifest = json.loads((result / "manifest.json").read_bytes())
            require(result.name == sync_report._digest(manifest["inputs"]) == manifest["run_id"])
            require(manifest["artifacts"] == sync_report._files(result, ("report.json", "holds.parquet")))
            binding(policy, manifest["inputs"]["catalog"], spec)
            report = json.loads((result / "report.json").read_bytes())
            require(report["dry_run"] is True and report["new"]["inserted"] == 0)
            stage = "publish"
            for name in ("holds.parquet", "report.json", "manifest.json"):
                store.artifact("results/" + result.name + "/" + name, result / name)
            now = int(time.time())
            require(now < state["expires"])
            metrics = dict(
                country=code,
                run_id=result.name,
                version=report["version"],
                active=spec["rebuild"]["selected"],
                **report["counts"],
                db_writes=0,
                provider_calls=0,
                download_seconds=fetched,
                seconds=time.time() - start,
                rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
                // (1024 if sys.platform == "darwin" else 1),
                at=now,
            )
            store.put("control.json", encode(dict(state, status="DONE", last_success=metrics)), etag)
            etag = None
            store.complete(spec)
            print(encode(metrics).decode())
            return 0
    except Exception as exc:
        if etag is not None:
            store.put(
                "control.json",
                encode(dict(state, status="FAILED", stage=stage, error=type(exc).__name__)),
                etag,
            )
        raise


def main():
    import boto3
    from botocore.config import Config

    spec = json.loads(os.environ["REPORT_TARGET"])
    signal.alarm(spec["timeout"])
    client = boto3.client(
        "s3", config=Config(connect_timeout=5, read_timeout=30, retries={"total_max_attempts": 2})
    )
    return run(Store(client, os.environ["REPORT_BUCKET"], spec["country"]), spec)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as error:
        print(json.dumps({"status": "FAILED", "error": type(error).__name__}), file=sys.stderr)
        sys.exit(75 if isinstance(error, sync_report.Busy) else 1)
