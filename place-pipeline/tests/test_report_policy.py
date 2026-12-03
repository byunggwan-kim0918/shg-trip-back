import hashlib
import json

import pytest
from pipeline import countries, report_bundle, report_policy, sync_report


def put(path, data):
    raw = json.dumps(data, sort_keys=True).encode()
    path.write_bytes(raw)
    return hashlib.sha256(raw).hexdigest()


def prepare(root, **overrides):
    version = root / "v1"
    (version / "catalog").mkdir(parents=True)
    put(version / "manifest.json", {"country":"JP", "version":"v1"})
    for name in ("pool.parquet", "changes.parquet", "catalog/jp.parquet"):
        (version / name).write_bytes(b"fixture")
    pin = root / "pin.json"
    config = countries.load("JP")
    sync_report.pin(config, version, pin)
    bundle = root / "catalog.tar"
    sha = report_bundle.pack(config, version, pin, bundle)
    common = dict(format=1, country="JP", catalog_version="v1", pin_sha256=report_bundle.checksum(pin))
    plan = dict(common, mode="report", planned_active=73000)
    plan.update(overrides.get("plan", {}))
    a = put(root / "core-plan.json", plan)
    validation = dict(common, plan_sha256=a, status="PASS", scope=report_policy.SCOPE, db_writes=0, provider_calls=0)
    validation.update(overrides.get("validation", {}))
    b = put(root / "validation.json", validation)
    manifest = dict(common, bundle_sha256=sha, files={"core-plan.json":a, "validation.json":b})
    manifest.update(overrides.get("manifest", {}))
    digest = put(root / "policy-manifest.json", manifest)
    return ["run","--country","JP","--bundle",str(bundle),"--sha256",sha,"--out",str(root/"out"),
            "--policy-dir",str(root),"--policy-sha256",digest]


def test_binds_policy_without_forcing_national_quota(tmp_path,monkeypatch,capsys):
    argv = prepare(tmp_path)
    seen = []
    def run(config, version, pin, out, *, policy):
        seen.append(policy)
        out.mkdir(exist_ok=True)
        put(out/"manifest.json",policy)
        return out
    monkeypatch.setattr(sync_report,"run",run)
    for _ in range(2):
        assert report_bundle.main(argv)==0
    assert seen[0]==seen[1] and seen[0]["planned_active"]==73000
    assert seen[0]["manifest_sha256"]==argv[-1]
    assert "73000" not in capsys.readouterr().out


@pytest.mark.parametrize("section,change",[
    ("plan",{"country":"KR"}),("plan",{"mode":"apply"}),("plan",{"planned_active":-1}),
    ("validation",{"scope":"production_cutover"}),("validation",{"scope":None}),
    ("validation",{"catalog_version":"v2"}),("validation",{"db_writes":1}),
    ("validation",{"provider_calls":1}),("validation",{"status":"FAIL"}),
    ("validation",{"plan_sha256":"f"*64}),("manifest",{"pin_sha256":"0"*64}),
    ("manifest",{"bundle_sha256":"f"*64}),("manifest",{"format":True})])
def test_rejects_before_snapshot(tmp_path,monkeypatch,section,change):
    argv = prepare(tmp_path,**{section:change})
    monkeypatch.setattr(sync_report,"run",lambda *a,**kw: pytest.fail("DB reached"))
    assert report_bundle.main(argv)==1
    assert not (tmp_path/"out").exists()


@pytest.mark.parametrize("file",["policy-manifest.json","core-plan.json","validation.json"])
def test_tamper(tmp_path,file):
    argv=prepare(tmp_path)
    (tmp_path/file).write_bytes(b"{}")
    with pytest.raises(sync_report.InvalidReport):
        report_policy.verify(tmp_path,argv[-1],"JP",argv[6],tmp_path/"pin.json")


def test_binds_selection_logic_to_new_policy(tmp_path):
    plan = {field: str(n) * 64 for n, field in enumerate(
        ("selection_logic_sha256", "selection_sha256", "policy_sha256", "result_catalog_sha256"), 1
    )}
    argv = prepare(tmp_path, plan=plan)
    verified = report_policy.verify(tmp_path, argv[-1], "JP", argv[6], tmp_path / "pin.json")
    assert {key: verified[key] for key in plan} == plan


def test_rejects_incomplete_selection_logic_contract(tmp_path):
    argv = prepare(tmp_path, plan={"selection_logic_sha256": "a" * 64})
    with pytest.raises(sync_report.InvalidReport, match="해시 형식"):
        report_policy.verify(tmp_path, argv[-1], "JP", argv[6], tmp_path / "pin.json")
