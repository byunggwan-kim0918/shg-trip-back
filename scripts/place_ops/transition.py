"""보고와 분리한 운영 전환 절차. 실행 권한은 각 단계의 별도 어댑터에만 둔다."""

import re
from report_worker import SHA, digest, encode, require


def prepare(config, expected_version, target, *, version_of=None):
    from pipeline import catalog, sync_report, report_bundle

    version_of = version_of or catalog.version

    require(config.raw["enabled"] is True and config.raw["build"]["sync_mode"] == "report")
    require(version_of(config) == expected_version)
    folder = catalog.version_dir(config.code, expected_version)
    from pathlib import Path

    folder = Path(folder)
    if not folder.exists():
        catalog.build(config, expected_version, log=lambda *_: None)
    require(version_of(config) == expected_version)
    if target.exists():
        import tempfile

        with tempfile.TemporaryDirectory() as check:
            version, pin = report_bundle.unpack(
                config, target / "catalog.tar", report_bundle.checksum(target / "catalog.tar"), Path(check)
            )
            require(
                version.name == expected_version and pin.read_bytes() == (target / "pin.json").read_bytes()
            )
            sync_report._stage_catalog(config, folder, pin, Path(check) / "original")
            sync_report._stage_catalog(config, version, pin, Path(check) / "extracted")
            return report_bundle.checksum(target / "catalog.tar")
    target.mkdir(parents=True, exist_ok=False)
    sync_report.pin(config, folder, target / "pin.json")
    return report_bundle.pack(config, folder, target / "pin.json", target / "catalog.tar")


def approved(spec, grant, step):
    require(grant == {"stage": step, "country": spec["country"], "release": digest(encode(spec))})
    require(spec.get("mode", "flags") in ("flags", "physical"))
    require(spec["owner"] == "aws" and spec["legacy_drained"] is True)
    require(spec["new_orphans"] == 0 and spec["duplicate_excess"] == 0 and spec["quality_pass"] is True)
    require(spec["generation"] > 0 and re.fullmatch("[A-Z]{2}", spec["country"]))
    for key in ("backup", "report", "catalog", "selection", "policy", "references", "membership", "baseline"):
        require(re.fullmatch(SHA, spec[key]))


def advance(store, spec, grant, step, action):
    """인증된 배포 설정에서만 승인을 주입한다. 불명확한 쓰기는 재진입하지 않는다."""
    approved(spec, grant, step)
    state, etag = store.read()
    key = digest(encode(spec))
    require(state.get("pending") is None)
    require(not getattr(store, "prefix", "").startswith("phase6/report/"))
    if state.get("phase") == "rolled_back" and step != "rollback":
        require(spec["generation"] > state["generation"])
    if state.get("release") == key and step in state.get("completed", []):
        return "UNCHANGED"
    if step == "apply":
        require(spec["generation"] > state.get("generation", 0) and state.get("current") == spec["previous"])
        require(state.get("phase", "live") in ("live", "rolled_back"))
        state = dict(generation=spec["generation"], release=key, current=spec["previous"], completed=[])
    else:
        require(state.get("release") == key)
        allowed = {
            "publish": ["apply"],
            "confirm": ["publish"],
            "enrich": ["confirm"],
            "embed": ["enrich"],
            "rollback": ["apply", "publish", "confirm", "enrich", "embed"],
        }
        require(
            state["phase"] in allowed[step] or (step in ("enrich", "rollback") and state["phase"] == "live")
        )
    pending = dict(state, pending=step)
    tag = store.put("control.json", encode(pending), etag)
    # 상태 저장 실패나 작업자 중단 시 pending을 유지한다. 운영 근거 대조 뒤에만 별도 복구한다.
    if step in ("enrich", "embed"):
        require(getattr(action, "stage", step) == step)
    receipt = action(spec, key)
    if step == "rollback" and receipt.get("awaiting_consumer") is True:
        # DB 원복과 실제 앱 복구를 분리한다. 별도 증빙 대조 전에는 pending을 유지한다.
        return "ROLLBACK_AWAITING_CONSUMER"
    return finish(store, spec, state, step, key, receipt, tag)


def reconcile_pending(store, spec, grant, inspect):
    """별도 대조 승인을 받아 이미 끝난 동작의 영수증만 복구한다. 원래 작업을 보내지 않는다."""
    approved(spec, grant, "reconcile")
    require(not getattr(store, "prefix", "").startswith("phase6/report/"))
    state, tag = store.read()
    step = state.pop("pending", None)
    key = digest(encode(spec))
    require(
        step in ("apply", "publish", "confirm", "rollback", "enrich", "embed") and state["release"] == key
    )
    receipt = inspect(step, key)
    require(receipt.get("verified") is True)
    return finish(store, spec, state, step, key, receipt, tag)


def finish(store, spec, state, step, key, receipt, tag):
    require(receipt.get("release") == key and receipt.get("stage") == step and receipt.get("ok") is True)
    if step in ("apply", "publish", "confirm", "rollback"):
        version = spec["previous"] if step == "rollback" else spec["catalog"]
        require(receipt.get("db") == version and receipt.get("references") == spec["references"])
        if step != "apply":
            require(receipt.get("catalog") == version)
        if step in ("confirm", "rollback"):
            require(all(receipt.get(k) is True for k in ("search", "promotion", "itinerary", "consumer")))
    if step in ("enrich", "embed"):
        require(receipt.get("settled") is True)
    state["phase"] = {"confirm": "live", "rollback": "rolled_back", "embed": "live"}.get(step, step)
    if step == "confirm":
        state["current"] = spec["catalog"]
    elif step == "rollback":
        state["current"] = spec["previous"]
    state["completed"].append(step)
    store.put("control.json", encode(state), tag)
    return state["phase"]


def collect(config, ownership, prior_version, work, produce_plan, *, version_of=None):
    """격리 작업 폴더에서 원천을 확인한다. 정책·재적재 파일은 생산자에게 위임한다."""
    from pipeline import releases, catalog

    require(ownership == {"country": config.code, "owner": "aws", "legacy_drained": True, "stage": "collect"})
    require(config.raw.get("enabled") is True and config.raw["build"]["sync_mode"] == "report")
    require(bool(config.raw.get("releases")))
    releases.run(config, log=lambda *_: None)
    version_of = version_of or catalog.version
    version = version_of(config)
    if prior_version == version:
        return "UNCHANGED"
    bundle = prepare(config, version, work / version, version_of=version_of)
    return produce_plan(config.code, version, bundle, work / version)


def paid_action(stage, ledger, dispatch, pending, limit):
    """기존 공용 장부의 발송 전 예약과 확인된 사용량 정산만 허용한다."""
    from pipeline import llm_budget

    def send(spec, key):
        require(stage in ("enrich", "embed") and type(limit) is int and limit > 0)
        env = {
            "BATCH_ENRICH_ENABLED": str(stage == "enrich").lower(),
            "BATCH_EMBEDDING_ENABLED": str(stage == "embed").lower(),
            "BATCH_ENRICH_MAX_REQUESTS": str(limit),
        }
        decision = llm_budget.plan(
            env, ledger, pending, run_id=key + ":" + stage, scope=spec["country"] + ":apply"
        )
        require("lane" in decision and not decision.get("reserve_failed"))
        if stage == "embed" and int(env["BATCH_EMBEDDING_MAX_PLACES"]) > limit:
            env["BATCH_EMBEDDING_MAX_PLACES"] = str(limit)
        llm_budget.mark_dispatched(ledger, decision)
        # 통신 장애 및 사용량 누락은 발송 상태에 남긴다.
        result = dispatch(env, key)
        require(result["exit"] == 0 and result["usage_confirmed"] is True)
        usage = llm_budget.actual(result["log"])
        require(all(0 <= amount <= decision["reserved"][name] for name, amount in usage.items()))
        llm_budget.settle(ledger, decision, result["log"])
        return dict(release=key, stage=stage, ok=True, settled=True)

    send.stage = stage
    return send
