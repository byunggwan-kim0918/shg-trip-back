from datetime import datetime, timedelta, timezone

from pipeline import ops

NOW = datetime(2026, 12, 1, 12, tzinfo=timezone.utc)


def status(**country):
    base = {"tasks": {"crawl": {"failures": 0, "status": "SUCCESS", "every": "1h", "next": ""}},
            "last_crawl_success": (NOW - timedelta(hours=1)).isoformat(), "hotpepper": {"rows": 0, "oldest_hours": 0},
            "coverage": {}, "queue_due": {}, "sources": {}}
    base.update(country)
    return {"at": NOW.isoformat(), "countries": {"JP": base}, "apis": {}, "disk_free_gb": 100,
            "llm": {"llm_enrich": {"today_usd": 0.1, "daily_usd": 0.5, "month_usd": 4.5, "monthly_usd": 5.0}},
            "launchd": {"kr": "running", "ops": "not_loaded"}}


def test_alerts_cover_failure_streaks_silence_hotpepper_age_budget_and_scheduler():
    s = status(tasks={"opendata": {"failures": 3, "status": "FAILED", "every": "30d", "next": "", "error": "Refused: 403"}},
               last_crawl_success=(NOW - timedelta(hours=7)).isoformat(), hotpepper={"rows": 5, "oldest_hours": 24.2})
    keys = {key for key, _ in ops.alerts(s, NOW)}
    assert keys == {"JP:opendata", "JP:crawl_silence", "JP:hotpepper", "llm:llm_enrich", "launchd:ops"}


def test_healthy_state_raises_nothing():
    s = status()
    s["llm"]["llm_enrich"]["month_usd"] = 1.0
    s["launchd"]["ops"] = "running"
    assert ops.alerts(s, NOW) == []


def test_same_alert_is_not_repeated_within_six_hours_and_cleared_ones_are_forgotten(tmp_path):
    sent = []
    state = str(tmp_path / "alerts.json")
    found = [("JP:crawl_silence", "멈춤")]
    assert ops.notify(found, state, now=0, send=sent.append) == ["JP:crawl_silence"]
    assert ops.notify(found, state, now=3600, send=sent.append) == []
    assert ops.notify(found, state, now=7 * 3600, send=sent.append) == ["JP:crawl_silence"]
    ops.notify([], state, now=8 * 3600, send=sent.append)
    assert ops.notify(found, state, now=8 * 3600 + 1, send=sent.append) == ["JP:crawl_silence"]
    assert len(sent) == 3


def test_status_document_renders_every_section():
    text = ops.render(status())
    assert "## JP" in text and "API 사용량" in text and "유료 모델 비용" in text


def test_catalog_state_uses_current_report_when_the_last_cycle_belongs_to_an_older_version(tmp_path, monkeypatch):
    import json
    from types import SimpleNamespace
    from pipeline import catalog

    monkeypatch.setattr(catalog, "current", lambda _: str(tmp_path))
    (tmp_path / "manifest.json").write_text('{"counts":{"catalog":5}}')
    (tmp_path / "report-20261201T010000.json").write_text(json.dumps({"counts": {"catalog_linked": 2},
                                                                      "new": {"remaining": 3}}))
    state = ops._catalog_state(SimpleNamespace(code="KR"), {"version": "old", "counts": {"catalog_linked": 20}})
    assert state["db_linked"] == 2 and state["new_waiting"] == 3
