import json
import pytest
import report_worker as worker
from transition import advance
from pipeline import sync_report


class Memory:
    def __init__(self):
        self.value, self.tag = {}, None

    def read(self):
        return json.loads(json.dumps(self.value)), self.tag

    def put(self, key, body, etag=None):
        if etag != self.tag:
            raise RuntimeError("다른 작업이 게시함")
        self.value = json.loads(body)
        self.tag = (self.tag or 0) + 1
        return self.tag


SPEC = dict(
    country="KR",
    generation=1,
    timeout=60,
    version_id="v",
    policy_version_id="p",
    sha256="a" * 64,
    policy_sha256="b" * 64,
)
RELEASE = dict(
    catalog_version="approved-v1",
    country="KR",
    generation=1,
    previous="0" * 64,
    owner="aws",
    legacy_drained=True,
    quality_pass=True,
    new_orphans=0,
    duplicate_excess=0,
    **{k: "c" * 64 for k in ("backup", "report", "catalog", "selection", "policy", "references", "membership", "baseline")},
)


def test_competing_delivery_and_kill():
    store = Memory()
    _, old = worker.claim(store, SPEC, 100)
    with pytest.raises(sync_report.Busy):
        worker.claim(store, SPEC, 101)
    other = Memory()
    assert worker.claim(other, dict(SPEC, country="JP"), 101)
    state, new = worker.claim(store, dict(SPEC, generation=2), 300)
    store.put("control.json", worker.encode(dict(state, status="DONE")), new)
    with pytest.raises(RuntimeError):
        store.put("control.json", b"{}", old)
    with pytest.raises(ValueError):
        worker.claim(store, SPEC, 400)
    assert worker.claim(store, dict(SPEC, generation=2), 400) is None
    with pytest.raises(ValueError):
        worker.claim(store, dict(SPEC, generation=2, version_id="other"), 400)


@pytest.mark.parametrize("failure", [TimeoutError, ConnectionError, ValueError])
def test_retry_limit(monkeypatch, failure):
    store = Memory()

    def fail(*args):
        raise failure("비공개 오류")

    monkeypatch.setattr(worker, "download", fail)
    for _ in range(3):
        with pytest.raises(failure):
            worker.run(store, SPEC)
        assert store.value["status"] == "FAILED" and "비공개" not in str(store.value)
    with pytest.raises(ValueError):
        worker.run(store, SPEC)


def test_db_failure_never_published(monkeypatch):
    store = Memory()
    monkeypatch.setattr(worker, "download", lambda *args: (None, None))
    monkeypatch.setattr(worker.report_job, "execute", lambda *a, **kw: 1)
    with pytest.raises(RuntimeError):
        worker.run(store, SPEC)
    assert store.value["stage"] == "report" and not store.value["last_success"]


def grant(step, spec=RELEASE):
    return dict(country="KR", stage=step, release=worker.digest(worker.encode(spec)))


def action(step):
    def call(spec, key):
        version = spec["previous"] if step == "rollback" else spec["catalog"]
        return dict(
            stage=step,
            release=key,
            ok=True,
            db=version,
            catalog=version,
            references=spec["references"],
            search=True,
            promotion=True,
            itinerary=True,
            consumer=True,
            settled=True,
        )

    return call


def ready():
    store = Memory()
    store.value = {"current": RELEASE["previous"]}
    return store


@pytest.mark.parametrize(
    "bad",
    [
        dict(owner="mac"),
        dict(legacy_drained=False),
        dict(new_orphans=1),
        dict(duplicate_excess=1),
        dict(quality_pass=False),
        dict(backup=""),
    ],
)
def test_blocked_cutover(bad):
    spec = dict(RELEASE, **bad)
    with pytest.raises(ValueError):
        advance(ready(), spec, grant("apply", spec), "apply", action("apply"))


def test_release_order_and_rollback():
    store = ready()
    for step in ("apply", "publish", "confirm", "enrich", "embed", "rollback"):
        advance(store, RELEASE, grant(step), step, action(step))
        assert advance(store, RELEASE, grant(step), step, None) == "UNCHANGED"
    assert store.value["current"] == RELEASE["previous"] and store.value["phase"] == "rolled_back"


@pytest.mark.parametrize("step", ["apply", "publish", "confirm", "enrich", "embed"])
def test_partial_write_or_lost_response(step):
    store = ready()
    for previous in ("apply", "publish", "confirm", "enrich", "embed"):
        if previous == step:
            break
        advance(store, RELEASE, grant(previous), previous, action(previous))
    with pytest.raises(ConnectionError):
        advance(store, RELEASE, grant(step), step, lambda *_: (_ for _ in ()).throw(ConnectionError()))
    assert store.value["pending"] == step
    with pytest.raises(ValueError):
        advance(store, RELEASE, grant(step), step, action(step))


def test_mismatched_service_version():
    store = ready()
    advance(store, RELEASE, grant("apply"), "apply", action("apply"))
    with pytest.raises(ValueError):
        advance(
            store, RELEASE, grant("publish"), "publish", lambda *a: dict(action("publish")(*a), catalog="old")
        )
    assert store.value["current"] == RELEASE["previous"]


def test_validated_rebuild_required(tmp_path):
    plan = dict(
        selection_sha256="e" * 64, policy_sha256="a" * 64, result_catalog_sha256="b" * 64, planned_active=2
    )
    (tmp_path / "core-plan.json").write_bytes(worker.encode(plan))
    (tmp_path / "validation.json").write_bytes(worker.encode(dict(matches_isolated_rebuild=True)))
    catalog = {"files": {"catalog/kr.parquet": {"sha256": "b" * 64}}}
    spec = dict(SPEC, rebuild=dict(plan, selected=2))
    worker.binding(tmp_path, catalog, spec)
    for bad in [dict(selected=3), dict(selection_sha256="d" * 64), dict(policy_sha256="f" * 64)]:
        with pytest.raises(ValueError):
            worker.binding(tmp_path, catalog, dict(spec, rebuild=dict(spec["rebuild"], **bad)))


def test_disabled_country_before_storage():
    store = Memory()
    with pytest.raises(ValueError):
        worker.run(store, dict(SPEC, country="TW"))
    assert store.tag is None


def test_source_version_skip_and_failure(monkeypatch, tmp_path):
    from transition import collect
    from pipeline import countries, catalog, releases

    cfg = countries.load("KR")
    owner = dict(country="KR", stage="collect", owner="aws", legacy_drained=True)
    monkeypatch.setattr(releases, "run", lambda *a, **k: None)
    monkeypatch.setattr(catalog, "version", lambda *_: "same")
    assert collect(cfg, owner, "same", tmp_path, None) == "UNCHANGED"
    with pytest.raises(ValueError):
        collect(cfg, dict(owner, owner="mac"), "same", tmp_path, None)

    def offline(*a, **k):
        raise ConnectionError()

    monkeypatch.setattr(releases, "run", offline)
    with pytest.raises(ConnectionError):
        collect(cfg, owner, "same", tmp_path, None)
    assert not list(tmp_path.iterdir())


def test_paid_dispatch_stays_reserved_on_network_loss():
    from transition import paid_action
    from tests.test_llm_budget import ledger

    book = ledger()

    def lost(*args):
        raise TimeoutError()

    send = paid_action("enrich", book, lost, 0, 1)
    with pytest.raises(TimeoutError):
        send(RELEASE, "one")
    assert book.spent("llm_enrich")[0] > 0
    with pytest.raises(ValueError):
        send(RELEASE, "two")


def test_recover_confirmed_apply_without_resubmission():
    from transition import reconcile_pending

    store = ready()
    with pytest.raises(TimeoutError):
        advance(store, RELEASE, grant("apply"), "apply", lambda *_: (_ for _ in ()).throw(TimeoutError()))
    with pytest.raises(ValueError):
        reconcile_pending(store, RELEASE, grant("reconcile"), lambda *_: {})
    assert store.value["pending"] == "apply"
    assert (
        reconcile_pending(
            store,
            RELEASE,
            grant("reconcile"),
            lambda step, key: dict(action(step)(RELEASE, key), verified=True),
        )
        == "apply"
    )
    assert advance(store, RELEASE, grant("rollback"), "rollback", action("rollback")) == "rolled_back"


def test_report_store_cannot_publish_service():
    store = ready()
    store.prefix = "phase6/report/KR/"
    with pytest.raises(ValueError):
        advance(store, RELEASE, grant("apply"), "apply", action("apply"))
    assert store.tag is None


def test_monthly_budget_inputs():
    from estimate import estimate

    assert estimate(0, 0, 0, 0)["subtotal"] == 0
    assert estimate(0, 1, 1, 1)["compute"] == pytest.approx(0.05361 / 60)
    with pytest.raises(ValueError):
        estimate(0, 100, 1, 2)
