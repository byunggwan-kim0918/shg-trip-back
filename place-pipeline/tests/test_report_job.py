import importlib.util
from pathlib import Path
import pytest

spec=importlib.util.spec_from_file_location("report_job",Path(__file__).resolve().parents[2]/"scripts/pilot/report_job.py")
job=importlib.util.module_from_spec(spec)
spec.loader.exec_module(job)

def test_disabled_and_non_report_never_open_bundle(monkeypatch,tmp_path,capsys):
    monkeypatch.setattr(job.report_bundle,"main",lambda args: pytest.fail("unexpected invocation"))
    assert job.execute("TW","report","missing","0"*64,tmp_path)==0
    assert "SKIPPED_DISABLED" in capsys.readouterr().out
    with pytest.raises(ValueError):
        job.execute("JP","apply","missing","0"*64,tmp_path)
    assert not list(tmp_path.iterdir())

@pytest.mark.parametrize("country",["KR","JP"])
def test_country_isolated_failure_status(monkeypatch,tmp_path,country):
    def busy(args):
        assert args[-1]==str(tmp_path/country) and args[0]=="run" and args[2]==country
        return 75
    monkeypatch.setattr(job.report_bundle,"main",busy)
    targets={country:dict(sha256="0"*64, policy_sha256="1"*64)}
    assert job.execute(country,"report","pinned","0"*64,tmp_path,"policy","1"*64,targets=targets)==75

def test_approval_and_country_config_are_independent(monkeypatch,tmp_path):
    from types import SimpleNamespace
    settings = dict(enabled=True,build=dict(sync_mode="report"))
    monkeypatch.setattr(job.countries,"load",lambda code: SimpleNamespace(code=code,raw=settings))
    monkeypatch.setattr(job.report_bundle,"main",lambda args: 0)
    args=("VN","report","catalog.tar","0"*64,tmp_path,"policy","1"*64)
    approved=dict(sha256="0"*64,policy_sha256="1"*64)
    for targets in ({},{"KR":approved},{"VN":dict(approved,policy_sha256="2"*64)},
                    {"VN":dict(approved,sha256="3"*64)}):
        with pytest.raises(ValueError):
            job.execute(*args,targets=targets)
    assert job.execute(*args,targets={"VN":approved})==0
    settings["build"]["sync_mode"]="apply"
    with pytest.raises(ValueError):
        job.execute(*args,targets={"VN":approved})
