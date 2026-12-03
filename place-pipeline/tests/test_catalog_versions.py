"""카탈로그 판 관리(pipeline.catalog): 판 지문, current 교체·되돌리기, 행 수 급감 가드, 지난 판 정리."""
import json
import os
import time
from types import SimpleNamespace

import pytest

duckdb = pytest.importorskip("duckdb")

from pipeline import catalog  # noqa: E402


def _config(tmp_path, build):
    return SimpleNamespace(code="ZZ", raw={"build": build}, sources={}, path=lambda p: str(tmp_path / p))


def _finished(root, version, rows):
    """끝까지 만든 판 폴더(manifest + 카탈로그 rows행)."""
    out = root / "ZZ" / version
    (out / "catalog").mkdir(parents=True)
    con = duckdb.connect()
    con.execute(f"COPY (SELECT range AS id FROM range({rows})) TO '{catalog.catalog_file(str(out), 'ZZ')}' (FORMAT parquet)")
    (out / "manifest.json").write_text(json.dumps({"version": version, "counts": {"catalog": rows}}))
    return out


@pytest.fixture
def root(tmp_path, monkeypatch):
    monkeypatch.setattr(catalog, "ROOT", str(tmp_path / "catalog"))
    monkeypatch.setattr("pipeline.cycle.source_fingerprint", lambda config: "sources")
    return tmp_path / "catalog"


def test_sync_only_settings_do_not_change_the_version_but_build_settings_do(tmp_path, root):
    base = {"policy": {"name": "rec"}, "sync_mode": "report", "max_new_per_run": 10}
    same = dict(base, sync_mode="apply", max_new_per_run=500, db_outcomes=["recommend", "situational"])
    assert catalog.version(_config(tmp_path, base)) == catalog.version(_config(tmp_path, same))
    assert catalog.version(_config(tmp_path, base)) != catalog.version(_config(tmp_path, dict(base, lat_range=[30, 40])))


def test_rebuilding_an_existing_version_points_current_back_to_it(tmp_path, root):
    _finished(root, "a", 10)
    _finished(root, "b", 10)
    catalog._point_current("ZZ", "b")
    manifest = catalog.build(_config(tmp_path, {}), "a")
    assert manifest["version"] == "a" and os.path.basename(catalog.current("ZZ")) == "a"
    assert os.path.realpath(root / "serving" / "zz.parquet") == catalog.catalog_file(str(root / "ZZ" / "a"), "ZZ")


def test_new_catalog_that_shrank_too_much_or_is_empty_is_refused(root):
    old = _finished(root, "a", 100)
    with pytest.raises(RuntimeError, match="너무 줄었다"):
        catalog._check_size(str(old), "ZZ", 70)
    with pytest.raises(RuntimeError, match="비었다"):
        catalog._check_size(str(old), "ZZ", 0)
    catalog._check_size(str(old), "ZZ", 85)
    catalog._check_size(None, "ZZ", 1)


def test_old_versions_beyond_the_kept_count_are_removed_but_current_and_work_folders_stay(root):
    for i, version in enumerate(("v1", "v2", "v3", "v4")):
        out = _finished(root, version, 1)
        stamp = time.time() - 100 + i
        os.utime(out / "manifest.json", (stamp, stamp))
    (root / "ZZ" / "v5.work").mkdir()
    catalog._point_current("ZZ", "v1")
    catalog._prune_versions("ZZ")
    assert sorted(os.listdir(root / "ZZ")) == ["current", "v1", "v3", "v4", "v5.work"]


@pytest.mark.parametrize("module_name", ["catalog", "sync"])
def test_manual_commands_refuse_a_busy_country(monkeypatch, module_name):
    import sys
    from pipeline import countries, cycle, sync

    monkeypatch.setattr(countries, "load", lambda _: SimpleNamespace(code="KR"))
    monkeypatch.setattr(cycle, "_file_lock", lambda _: None)
    monkeypatch.setitem(sys.modules, "psycopg", None)
    monkeypatch.setattr(sys, "argv", [module_name, "--country", "KR"])
    with pytest.raises(SystemExit, match="주기가 돌고 있다"):
        {"catalog": catalog, "sync": sync}[module_name].main()
