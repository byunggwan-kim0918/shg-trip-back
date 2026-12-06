"""버전이 고정된 원천으로 공개 원천 갱신·카탈로그 구축·격리 보고를 실행한다."""

from argparse import Namespace
from dataclasses import replace
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import shutil
import signal
import tempfile
import time

import report_worker as worker
from transition import collect


class SourceStore(worker.Store):
    def __init__(self, client, bucket, code):
        super().__init__(client, bucket, code)
        self.prefix = f"phase6/source/{code}/"


def restore_inputs(store, config, spec, root, cached):
    prefix = spec["input_sha"]
    worker.require(re.fullmatch(worker.SHA, prefix))
    obj = store.get(f"inputs/{prefix}/manifest.json", spec["input_version"])
    worker.require(0 < obj["ContentLength"] <= 262144)
    with obj["Body"] as body:
        raw = body.read()
    worker.require(worker.digest(raw) == prefix)
    manifest = json.loads(raw)
    worker.require(manifest["country"] == config.code)
    used = 0
    expected = {entry["path"]: entry for entry in manifest["files"]}
    for entry in cached:
        worker.require(entry["path"] in spec["cache_paths"])
        expected[entry["path"]] = entry
    for entry in expected.values():
        path = entry["path"]
        worker.require(re.fullmatch(r"build/(sources|web)/[A-Za-z0-9._/-]+", path))
        file = root / path
        worker.require(file.resolve().is_relative_to(root) and not file.exists())
        worker.require(re.fullmatch(worker.SHA, entry["sha"]) and entry["version"] not in ("", "null"))
        namespace = "cache" if entry in cached else "inputs/blobs"
        data = store.get(f"{namespace}/{entry['sha']}", entry["version"])
        used += data["ContentLength"]
        worker.require(data["ContentLength"] == entry["bytes"] and used <= spec["input_byte_limit"])
        file.parent.mkdir(parents=True, exist_ok=True)
        with file.open("xb") as output, data["Body"] as body:
            shutil.copyfileobj(body, output)
        worker.require(worker.report_bundle.checksum(file) == entry["sha"])


def portable_source_digest(config, root):
    from glob import glob

    files = {}
    for name,locations in sorted(config.sources.items()):
        for location in locations.split(","):
            pattern = config.path(location)
            for path in [Path(item) for item in sorted(glob(pattern))]:
                if path.is_dir():
                    paths=sorted(p for p in path.rglob("*") if p.is_file())
                elif path.is_file():
                    paths=[path]
                else:
                    continue
                manifest=Path(str(path)+".manifest.json")
                if manifest.is_file():
                    paths.append(manifest)
                for file in paths:
                    relative = file.resolve().relative_to(root).as_posix()
                    files[f"{name}/{relative}"]=worker.report_bundle.checksum(file)
    return worker.digest(worker.encode(files))


def run(store, config, spec):
    from pipeline import catalog, countries, core_rebuild, report_bundle, sync_report

    worker.require(
        spec["country"] == config.code and config.enabled and config.raw["build"]["sync_mode"] == "report"
    )
    # 유료나 원문 저장 조건이 별도인 제공자는 이 실행 역할에 연결하지 않는다.
    releases = set(spec["release_sources"])
    worker.require(releases and releases <= {"overture", "osm", "atp", "wikidata"})
    worker.require(releases <= set(config.raw["releases"]))
    state, tag = store.read()
    now = int(time.time())
    day = datetime.now(timezone.utc).date().isoformat()
    if state.get("day") == day:
        if state.get("status") == "DONE":
            return "UNCHANGED"
        raise RuntimeError("당일 이미 실행됨")
    if state.get("status") == "RUNNING" and state["until"] > now:
        raise sync_report.Busy(config.code)
    record = dict(state, day=day, status="RUNNING", until=now + spec["timeout"] + 120)
    tag = store.put("control.json", worker.encode(record), tag)
    with tempfile.TemporaryDirectory() as scratch:
        root = Path(scratch).resolve()
        cached = state.get("cache", []) if state.get("input_sha") == spec["input_sha"] else []
        restore_inputs(store, config, spec, root, cached)
        cfg = replace(config, raw=dict(config.raw, releases={k: config.raw["releases"][k] for k in releases}))
        # 작업마다 자체 경로를 써서 파일 current가 다른 국가나 컨테이너에 노출되지 않는다.
        base = Path(countries.COUNTRIES_DIR).parent
        (root / "countries").mkdir()
        from types import MethodType

        def path(_, value):
            if not value:
                return None
            if value.startswith("../src/"):
                return str((base / value).resolve())
            if value.startswith("countries/"):
                return str(base / value)
            worker.require(not Path(value).is_absolute() and (root / value).resolve().is_relative_to(root))
            return str(root / value)

        # Country는 불변이다. 기존 수집 함수에 파일 위치만 바꾼 작업 사본을 제공한다.
        object.__setattr__(cfg, "path", MethodType(path, cfg))
        catalog.ROOT = str(root / "catalog")
        work = root / "runs"
        work.mkdir()

        def producer(code, version, bundle_sha, directory):
            resolved = Path(catalog.version_dir(code, version))
            pin = directory / "pin.json"
            report = sync_report.run(cfg, resolved, pin, directory / "report")
            plan = directory / "plan"
            data = core_rebuild.run(
                Namespace(
                    country=code,
                    policy=core_rebuild.TARGETS,
                    catalog=Path(catalog.catalog_file(resolved, code)),
                    catalog_scope="national_sources",
                    out=plan,
                    apply_isolated=False,
                    compact_isolated=False,
                )
            )
            prefix = f"candidates/{version}/{report.name}"
            files = {
                "catalog.tar": directory / "catalog.tar",
                "pin.json": pin,
                "report.json": report / "report.json",
                "report-manifest.json": report / "manifest.json",
                "core-plan-manifest.json": plan / "manifest.json",
                "core-catalog.parquet": plan / data["catalog"]["name"],
            }
            result = {}
            for name, file in files.items():
                store.artifact(f"{prefix}/{name}", file)
                result[name] = {"sha256": report_bundle.checksum(file), "bytes": file.stat().st_size}
            return dict(version=version, report=report.name, files=result, bundle=bundle_sha, cutover=False)

        candidate = collect(
            cfg,
            dict(country=config.code, stage="collect", owner="aws", legacy_drained=True),
            state.get("version") if state.get("input_sha") == spec["input_sha"] else None,
            work,
            producer,
            version_of=lambda config: catalog.version(config, source_digest=portable_source_digest(config, root)),
        )
        worker.require(int(time.time()) < record["until"])
        cache = []
        for relative in spec["cache_paths"]:
            worker.require(
                re.fullmatch(r"build/sources/[A-Za-z0-9._/-]+(?:[.]parquet|[.]manifest[.]json)", relative)
            )
            file = (root / relative).resolve()
            worker.require(file.is_relative_to(root))
            if not file.exists():
                continue
            sha = report_bundle.checksum(file)
            prior = next((item for item in cached if item["path"] == relative and item["sha"] == sha), None)
            if prior:
                cache.append(prior)
            else:
                pinned = store.artifact("cache/" + sha, file).get("VersionId")
                worker.require(pinned not in (None, "", "null"))
                cache.append(dict(path=relative, sha=sha, version=pinned, bytes=file.stat().st_size))
        latest = state.get("candidate") if candidate == "UNCHANGED" else candidate
        store.put(
            "control.json",
            worker.encode(
                dict(
                    record,
                    status="DONE",
                    candidate=latest,
                    cache=cache,
                    input_sha=spec["input_sha"],
                    version=latest["version"] if latest else None,
                )
            ),
            tag,
        )
        return "UNCHANGED" if candidate == "UNCHANGED" else "CANDIDATE"


def main():
    import boto3
    from botocore.config import Config
    from pipeline import countries

    spec = json.loads(os.environ["SOURCE_TARGET"])
    worker.require(spec["legacy_drained"] is True and 60 <= spec["timeout"] <= 14400)
    signal.alarm(spec["timeout"])
    client = boto3.client(
        "s3", config=Config(connect_timeout=5, read_timeout=60, retries={"total_max_attempts": 2})
    )
    code = spec["country"]
    print(
        json.dumps(
            dict(
                country=code,
                status=run(
                    SourceStore(client, os.environ["REPORT_BUCKET"], code), countries.load(code), spec
                ),
            )
        )
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(json.dumps(dict(status="FAILED", error=type(error).__name__)))
        raise SystemExit(1)
