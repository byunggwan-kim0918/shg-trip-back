"""생산 워크트리의 기존 결과를 읽기만 한다. DB 실행이나 전환 권한은 없다."""
import argparse
import json
from pathlib import Path
import re
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "place-pipeline"))
from pipeline import countries, report_bundle, report_policy, sync_report


def require(ok):
    if not ok:
        raise ValueError("생산 계획과 보고 증거 불일치")


def check(root, country, run_id):
    require(re.fullmatch("[A-Z]{2}", country) and re.fullmatch("[a-f0-9]{64}", run_id))
    config = countries.load(country)
    require(config.code == country)
    result = root / "result" / run_id
    manifest = json.loads((result / "manifest.json").read_bytes())
    inputs = manifest["inputs"]
    require(run_id == manifest["run_id"] == sync_report._digest(inputs))
    require(sync_report._files(result, ("report.json", "holds.parquet")) == manifest["artifacts"])
    report = json.loads((result / "report.json").read_bytes())
    # 기존 형식은 dry_run에서도 db_updated에 변경 후보 수를 담는다.
    require(report["dry_run"] is True and report["new"]["inserted"] == 0)
    candidates = report["changed"]["db_updated"]
    require(type(candidates) is int and candidates >= 0)
    bundle_sha = (root / "bundle.sha256").read_text().strip()
    policy_sha = (root / "policy.sha256").read_text().strip()
    with tempfile.TemporaryDirectory() as work:
        folder, pin = report_bundle.unpack(config, root / "catalog.tar", bundle_sha, Path(work))
        require(pin.read_bytes() == (root / "pin.json").read_bytes())
        require(sync_report._stage_catalog(config, folder, pin, Path(work)/"checked") == inputs["catalog"])
        policy = report_policy.verify(root / "policy", policy_sha, country, bundle_sha, pin)
        require(policy == inputs["core_policy"])
    plan = json.loads((root / "policy/core-plan.json").read_bytes())
    source = root / "readonly-plan"
    raw = json.loads((source / "manifest.json").read_bytes())
    require(raw["mode"] == "report" and raw["country"] == country and raw["updated"] == raw["removed"] == 0)
    require(raw["selected"] == policy["planned_active"] and raw["target"] == plan["country_target"])
    require(raw["valid_tail"] == plan["valid_outside_core"] and raw["policy_sha256"] == plan["policy_sha256"])
    require(raw["input_catalog_sha256"] == inputs["catalog"]["files"][f"catalog/{country.lower()}.parquet"]["sha256"])
    require(raw["catalog"]["name"] == f"{country.lower()}.parquet")
    require(report_bundle.checksum(source / raw["catalog"]["name"]) == raw["catalog"]["sha256"])
    return dict(country=country, run_id=run_id, catalog_version=policy["catalog_version"],
                bundle_sha256=bundle_sha, policy_sha256=policy_sha, scope=report_policy.SCOPE,
                contract="PASS", cutover_authorized=False, update_candidates=candidates, planned_active=raw["selected"],
                valid_outside_core=raw["valid_tail"],
                evaluation_orphans={k:v["orphans"] for k,v in raw["user_refs"].items()})


if __name__ == "__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("root",type=Path)
    parser.add_argument("country")
    parser.add_argument("run_id")
    args=parser.parse_args()
    print(json.dumps(check(args.root,args.country,args.run_id),indent=2))
