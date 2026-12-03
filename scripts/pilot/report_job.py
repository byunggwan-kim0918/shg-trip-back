"""예약 작업의 신뢰된 대상 설정과 이벤트를 대조하고 고정 묶음만 실행한다."""
import argparse
import json
from pathlib import Path
import re
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "place-pipeline"))
from pipeline import countries, report_bundle


def execute(country, mode, bundle, sha, output, policy_dir=None, policy_sha256=None, *, targets=None):
    if not re.fullmatch("[A-Z]{2}", country) or mode != "report":
        raise ValueError("허용되지 않은 실행")
    config = countries.load(country)
    if config.code != country or config.raw.get("build", {}).get("sync_mode") != "report":
        raise ValueError("국가 또는 보고 정책 불일치")
    if config.raw.get("enabled") is not True:
        print(json.dumps(dict(country=country, status="SKIPPED_DISABLED")))
        return 0
    target = (targets or {}).get(country)
    if not isinstance(target, dict) or not policy_dir or not all(
        isinstance(value, str) and re.fullmatch("[0-9a-f]{64}", value) and target.get(key) == value
        for key, value in (("sha256", sha), ("policy_sha256", policy_sha256))
    ):
        raise ValueError("승인된 국가 및 입력 판 필요")
    return report_bundle.main([
        "run", "--country", country, "--bundle", str(bundle), "--sha256", sha,
        "--policy-dir", str(policy_dir), "--policy-sha256", policy_sha256,
        "--out", str(Path(output) / country),
    ])


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for k in ("country", "mode", "bundle", "sha256", "out", "policy-dir", "policy-sha256"):
        parser.add_argument("--" + k, required=True)
    args = parser.parse_args()
    # 이벤트와 분리해 배포 시 읽기 전용으로 제공한다.
    targets = json.loads(Path("/etc/shgtrip/report-targets.json").read_bytes())
    sys.exit(execute(args.country, args.mode, args.bundle, args.sha256, args.out,
                     args.policy_dir, args.policy_sha256, targets=targets))
