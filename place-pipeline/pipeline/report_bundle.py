"""승인할 카탈로그 파일만 묶고, 실행 시 외부에서 고정한 해시와 대조한다."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tarfile
import tempfile

from . import countries, sync_report as report


def checksum(path):
    with path.open("rb") as src:
        return hashlib.file_digest(src, "sha256").hexdigest()


def pack(config, version, manifest, target):
    version = version.resolve(strict=True)
    report._outside(target, version)
    with tempfile.TemporaryDirectory(dir=target.parent) as folder:
        root = Path(folder)
        staged = root / version.name
        pin = root / "pin.json"
        shutil.copyfile(manifest, pin)
        expected = report._stage_catalog(config, version, pin, staged)
        archive = root / "bundle.tar"
        with tarfile.open(archive, "w", format=tarfile.USTAR_FORMAT) as tar:
            for name in ["pin.json", *sorted(expected["files"])]:
                src = pin if name == "pin.json" else staged / name
                info = tarfile.TarInfo(name)
                info.size = src.stat().st_size
                info.mode = 0o444
                with src.open("rb") as data:
                    tar.addfile(info, data)
        digest = checksum(archive)
        os.link(archive, target)
        return digest


def unpack(config, archive, digest, root):
    local = root / "input.tar"
    shutil.copyfile(archive, local)
    if checksum(local) != digest:
        raise report.InvalidReport("승인한 묶음과 해시 불일치")
    pin = root / "pin.json"
    with tarfile.open(local, "r:") as tar:
        first = tar.next()
        if not first or first.name != pin.name or not first.isfile() or first.size > 65536:
            raise report.InvalidReport("입력 매니페스트 오류")
        pin.write_bytes(tar.extractfile(first).read())
        spec = json.loads(pin.read_bytes())
        version = spec["catalog_version"]
        if spec["country"] != config.code or not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", version):
            raise report.InvalidReport("국가 또는 카탈로그 판 오류")
        path = root / "catalog" / version
        for name in sorted(report._catalog_files(path, config.code)):
            item = tar.next()
            if not item or item.name != name or not item.isfile() or item.size != spec["files"][name]["bytes"]:
                raise report.InvalidReport("승인된 파일 목록과 불일치")
            dest = path / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            with dest.open("xb") as dst:
                shutil.copyfileobj(tar.extractfile(item), dst)
        if tar.next() is not None:
            raise report.InvalidReport("미승인 추가 파일")
    return path, pin


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["pack", "run"])
    parser.add_argument("--country", required=True)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--manifest", type=Path)
    parser.add_argument("--version-dir", type=Path)
    parser.add_argument("--sha256")
    parser.add_argument("--out", type=Path)
    parser.add_argument("--policy-dir", type=Path)
    parser.add_argument("--policy-sha256")
    args = parser.parse_args(argv)
    if (args.policy_dir is None) != (args.policy_sha256 is None) or (args.policy_dir and args.action != "run"):
        parser.error("정책 디렉터리와 기준 해시는 run에서 함께 지정해야 합니다")
    try:
        if not re.fullmatch("[A-Z]{2}", args.country):
            raise report.InvalidReport("국가 코드 오류")
        config = countries.load(args.country)
        if config.code != args.country:
            raise report.InvalidReport("국가 설정 불일치")
        if config.raw["build"]["sync_mode"] != "report":
            raise report.InvalidReport("report 정책 필요")
        if args.action == "pack":
            if not args.manifest or not args.version_dir:
                parser.error("pack에는 --manifest, --version-dir 필요")
            print(pack(config, args.version_dir, args.manifest, args.bundle))
        else:
            if not args.out or not re.fullmatch("[0-9a-f]{64}", args.sha256 or ""):
                parser.error("run에는 --sha256, --out 필요")
            with tempfile.TemporaryDirectory() as tmp:
                version, pin = unpack(config, args.bundle, args.sha256, Path(tmp))
                policy = None
                if args.policy_dir is not None:
                    from .report_policy import verify
                    policy = verify(args.policy_dir, args.policy_sha256, config.code, args.sha256, pin)
                result = report.run(config, version, pin, args.out, policy=policy)
                print(json.dumps({"country": config.code, "run_id": result.name,
                                  "manifest_sha256": checksum(result / "manifest.json")}))
    except report.Busy:
        return report.BUSY
    except Exception as exc:
        print(f"{args.country} report bundle 실패 {type(exc).__name__}", file=sys.stderr)
        return report.FAILED
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
