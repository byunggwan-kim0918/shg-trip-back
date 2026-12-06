"""고정 카탈로그와 읽기 전용 DB 대조 결과를 별도 산출물로 남긴다."""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import errno
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile
from pathlib import Path

from . import catalog, countries, sync
from .cycle import _file_lock

FORMAT_VERSION = 1
# Snappy는 플랫폼에 따라 같은 행을 다른 바이트로 압축한다.
HOLDS_CODEC = "zstd"
DSN_ENV = "PLACE_REPORT_DSN"
FAILED, BUSY = 1, 75


class Busy(Exception):
    pass


class InvalidReport(ValueError):
    """사용자에게 출력해도 되는 입력·산출물 검증 실패."""


def _json_bytes(data):
    return (json.dumps(data, ensure_ascii=False, sort_keys=True, indent=2) + "\n").encode()


def _digest(data):
    return hashlib.sha256(_json_bytes(data)).hexdigest()


def _files(root, names):
    out = {}
    for name in names:
        sha = hashlib.sha256()
        with (root / name).open("rb") as source:
            for chunk in iter(lambda: source.read(1024 * 1024), b""):
                sha.update(chunk)
            out[name] = {"sha256": sha.hexdigest(), "bytes": source.tell()}
    return out


def _catalog_files(version, country):
    return ("manifest.json", "pool.parquet", "changes.parquet",
            str(Path(catalog.catalog_file(version, country)).relative_to(version)))


def _outside(path, version):
    if path.resolve().is_relative_to(version):
        raise InvalidReport("카탈로그 판 밖에만 산출물을 저장할 수 있다")


def _input_manifest(version, code, files):
    return {"format": FORMAT_VERSION, "country": code, "catalog_version": version.name, "files": files}


def pin(config, version, manifest_path):
    version = version.resolve(strict=True)
    _outside(manifest_path, version)
    manifest = _input_manifest(version, config.code, _files(version, _catalog_files(version, config.code)))
    # 실패한 작업이나 재실행이 이미 검토한 입력 매니페스트를 덮어쓰지 못하게 한다.
    with tempfile.TemporaryDirectory(dir=manifest_path.parent) as temp:
        staged = Path(temp) / "input.json"
        staged.write_bytes(_json_bytes(manifest))
        os.link(staged, manifest_path)
    return manifest


def _stage_catalog(config, version, manifest_path, staged):
    expected = json.loads(manifest_path.read_bytes())
    names = _catalog_files(version, config.code)
    files = expected.get("files") if isinstance(expected, dict) else None
    if not isinstance(files, dict) or set(files) != set(names) or expected != _input_manifest(version, config.code, files):
        raise InvalidReport("입력 매니페스트의 국가·판·파일 목록 불일치")
    for name in names:
        target = staged / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(version / name, target)
    if _files(staged, names) != files:
        raise InvalidReport("고정한 카탈로그의 해시 불일치")
    builder = json.loads((staged / "manifest.json").read_bytes())
    if builder.get("country") != config.code or builder.get("version") != version.name:
        raise InvalidReport("카탈로그 매니페스트의 국가·판 불일치")
    return expected


@contextmanager
def _snapshot(con, code, scratch):
    import psycopg

    dsn = os.environ.get(DSN_ENV)
    if not dsn:
        raise InvalidReport(f"{DSN_ENV} 환경변수 없음")
    with psycopg.connect(dsn, autocommit=True, connect_timeout=5, client_encoding="UTF8") as conn:
        with conn.transaction():
            conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            conn.execute("SET LOCAL statement_timeout = '60s'")
            conn.execute("SET LOCAL lock_timeout = '2s'")
            if conn.execute("SHOW transaction_read_only").fetchone()[0] != "on":
                raise RuntimeError("읽기 전용 트랜잭션이 아니다")
            if not conn.execute("SELECT pg_try_advisory_lock(hashtext(%s))",
                                (f"place-cycle:{code}",)).fetchone()[0]:
                raise Busy(code)
            sync._load_db(conn, con, code, scratch, snapshot=True)
        snapshot = _files(scratch, sync.DB_SNAPSHOT_FILES)
        for name in sync.DB_SNAPSHOT_FILES:
            (scratch / name).unlink()
        yield snapshot, conn


def _publish(staged, out, inputs):
    artifacts = _files(staged, ("report.json", "holds.parquet"))
    run_id = _digest(inputs)
    manifest = {"format": FORMAT_VERSION, "run_id": run_id, "inputs": inputs, "artifacts": artifacts}
    (staged / "manifest.json").write_bytes(_json_bytes(manifest))
    target = out / run_id
    try:
        staged.rename(target)
    except OSError as exc:
        if exc.errno not in (errno.EEXIST, errno.ENOTEMPTY) or not target.is_dir():
            raise
        if ((target / "manifest.json").read_bytes() != _json_bytes(manifest)
                or _files(target, artifacts) != artifacts):
            raise InvalidReport("같은 입력의 기존 산출물이 다르거나 손상됐다") from exc
    return target


def run(config, version, manifest_path, out, *, policy=None):
    import duckdb

    version = version.resolve(strict=True)
    _outside(out, version)
    lock = _file_lock(config.code)
    if lock is None:
        raise Busy(f"{config.code} 잠금 사용 중")
    spec = config.raw.get("build") or {}
    with lock, tempfile.TemporaryDirectory(prefix="place-report-") as scratch:
        scratch = Path(scratch).resolve()
        staged = scratch / "catalog-input" / version.name
        catalog_manifest = _stage_catalog(config, version, manifest_path, staged)
        runtime = dict(spec, threads=1)
        # 격리된 소형 실행에서만 메모리 사용 상한을 낮춘다. 판정 정책과 입력 판은 그대로 둔다.
        if os.environ.get("PLACE_REPORT_SMALL") == "1":
            runtime["duckdb_memory"] = "1750MB"
        with sync._connect(runtime, scratch) as con:
            con.execute("SET autoinstall_known_extensions = false")
            con.execute("SET autoload_known_extensions = false")
            con.execute("SET allowed_directories = ?", [[str(scratch)]])
            con.execute("SET enable_external_access = false")
            with _snapshot(con, config.code, scratch) as (database, owner):
                report = sync._evaluate(None, con, config, staged, dry_run=True, max_new=0, log=None)
                inputs = {"catalog": catalog_manifest, "database": database, "policy_sha256": _digest(spec),
                          "duckdb": duckdb.__version__, "holds_codec": HOLDS_CODEC, "format": FORMAT_VERSION}
                if policy is not None:
                    inputs["core_policy"] = policy
                holds = scratch / "holds.parquet"
                sync._write_holds(con, holds, HOLDS_CODEC)
                out.mkdir(parents=True, exist_ok=True)
                with tempfile.TemporaryDirectory(dir=out, prefix=".report-") as temp:
                    artifacts = Path(temp) / "result"
                    artifacts.mkdir()
                    (artifacts / "report.json").write_bytes(_json_bytes(report))
                    shutil.copyfile(holds, artifacts / "holds.parquet")
                    owner.execute("SELECT 1")  # 잠금 세션이 끊기면 결과를 공개하지 않는다.
                    return _publish(artifacts, out, inputs)


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("pin", "run"))
    parser.add_argument("--country", required=True)
    parser.add_argument("--version-dir", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args(argv)
    if not re.fullmatch("[A-Z]{2}", args.country) or (args.action == "run") != (args.out is not None):
        parser.error("대문자 국가 코드와 run에만 --out이 필요하다")
    try:
        config = countries.load(args.country)
        if args.action == "pin":
            pin(config, args.version_dir, args.manifest)
            print(args.manifest)
        else:
            print(run(config, args.version_dir, args.manifest, args.out))
    except Busy:
        print(f"{args.country} report 잠금 사용 중", file=sys.stderr)
        return BUSY
    except InvalidReport as exc:
        print(f"{args.country} report {args.action} 실패: {exc}", file=sys.stderr)
        return FAILED
    except Exception as exc:  # 드라이버 오류에 접속 정보가 들어갈 수 있다.
        print(f"{args.country} report {args.action} 실패: {type(exc).__name__}", file=sys.stderr)
        return FAILED
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
