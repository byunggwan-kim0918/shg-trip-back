import json
from datetime import datetime, timedelta, timezone

import pytest

from pipeline import countries, cycle, cycle_metrics
from pipeline.web import queue, search


class TestCountries:
    def test_enabled_countries_load_and_validate(self):
        codes = {c.code for c in countries.enabled()}
        assert {"KR", "JP"} <= codes
        kr = countries.load("KR")
        assert kr.currency == "KRW" and kr.every("crawl") == timedelta(hours=1) and kr.every("sites") is None
        assert all(p in search.PROVIDERS for c in countries.enabled() for p in c.search["providers"])

    def test_bad_settings_are_rejected(self, tmp_path):
        base = json.load(open(f"{countries.COUNTRIES_DIR}/KR.json", encoding="utf-8"))
        for change in ({"cadence": {"crawl": "daily"}}, {"cadence": {"unknown": "1d"}}, {"currency": "XXX"},
                       {"country": "kor"}):
            (tmp_path / "KR.json").write_text(json.dumps({**base, **change}), encoding="utf-8")
            with pytest.raises(ValueError):
                countries.load("KR", str(tmp_path))

    def test_new_country_needs_only_a_settings_file(self, tmp_path):
        base = json.load(open(f"{countries.COUNTRIES_DIR}/JP.json", encoding="utf-8"))
        (tmp_path / "TW.json").write_text(json.dumps({**base, "country": "TW", "languages": ["zh-Hant"],
                                                      "timezone": "Asia/Taipei", "currency": "JPY", "sites": []}),
                                          encoding="utf-8")
        assert [c.code for c in countries.enabled(str(tmp_path))] == ["TW"]


REFRESH = queue.refresh_of(countries.load("KR"))


class TestQueueStates:
    def test_complete_places_wait_for_the_refresh_period(self):
        o = queue.decide(1, [], 0, REFRESH)
        assert o.state == "COMPLETE" and o.delay == timedelta(days=30)

    def test_quota_skips_come_back_first(self):
        o = queue.decide(1, ["opening_hours"], 2, REFRESH, quota_skipped=True)
        assert o.state == "QUOTA_WAIT" and o.delay == timedelta(hours=12)

    def test_missing_facts_back_off_by_attempts(self):
        delays = [queue.decide(1, ["menu"], n, REFRESH).delay for n in range(5)]
        assert delays == [timedelta(days=7), timedelta(days=30), timedelta(days=90), timedelta(days=90), timedelta(days=90)]
        assert queue.decide(1, ["menu"], 0, REFRESH).missing == ("menu",)

    def test_unread_pages_and_temporary_failures(self):
        assert queue.decide(1, ["menu"], 0, REFRESH, pages_left=True).state == "URL_FOUND"
        assert queue.decide(1, ["menu"], 0, REFRESH, temp_failed=True).state == "TEMP_FAILED"


class _Conn:
    def __init__(self, row):
        self.row = row

    def execute(self, sql, params=None):
        return self

    def fetchone(self):
        return self.row[:3] if self.row else None

    def fetchall(self):
        return [(self.row[0], self.row[3] if len(self.row) > 3 else "error")] if self.row else []


class TestCycleDue:
    NOW = datetime.now(timezone.utc)

    def test_first_run_failed_run_and_stale_running_are_due(self):
        assert cycle.due(_Conn(None), "KR", "crawl", timedelta(days=1), False)
        failed_long_ago = ("FAILED", self.NOW - timedelta(hours=2), self.NOW - timedelta(hours=2))
        assert cycle.due(_Conn(failed_long_ago), "KR", "crawl", timedelta(days=1), False)
        assert cycle.due(_Conn(("RUNNING", self.NOW - timedelta(hours=1), None)), "KR", "crawl", timedelta(days=1), False)

    def test_success_waits_for_cadence_unless_forced(self):
        recent = ("SUCCESS", self.NOW - timedelta(hours=2), self.NOW - timedelta(hours=1))
        assert not cycle.due(_Conn(recent), "KR", "crawl", timedelta(days=1), False)
        assert cycle.due(_Conn(recent), "KR", "crawl", timedelta(days=1), True)
        old = ("SUCCESS", self.NOW - timedelta(days=2), self.NOW - timedelta(days=2))
        assert cycle.due(_Conn(old), "KR", "crawl", timedelta(days=1), False)

    def test_interrupted_runs_are_retried_at_once_but_real_failures_back_off(self):
        just_failed = ("FAILED", self.NOW - timedelta(minutes=5), self.NOW, "TourAPI 한도")
        interrupted = ("FAILED", self.NOW - timedelta(minutes=5), self.NOW, cycle.INTERRUPTED)
        assert not cycle.due(_Conn(just_failed), "KR", "sources", timedelta(days=1), False)
        assert cycle.due(_Conn(interrupted), "KR", "crawl", timedelta(days=1), False)

    def test_failure_backoff_counts_from_when_the_failed_run_ended(self):
        long_failure = ("FAILED", self.NOW - timedelta(hours=3), self.NOW - timedelta(minutes=5), "배치 jar 종료 코드 1")
        assert not cycle.due(_Conn(long_failure), "KR", "apply", timedelta(days=1), False)

    def test_three_interrupted_runs_in_a_row_count_as_failures(self):
        class Rows(_Conn):
            def fetchall(self):
                return [("FAILED", cycle.INTERRUPTED)] * 3
        assert cycle.failure_streak(Rows(None), "KR", "crawl") == 3
        class Two(_Conn):
            def fetchall(self):
                return [("FAILED", cycle.INTERRUPTED)] * 2 + [("SUCCESS", None)]
        assert cycle.failure_streak(Two(None), "KR", "crawl") == 0

    def test_daily_schedule_runs_daily_even_if_the_task_took_hours(self):
        yesterday = ("SUCCESS", self.NOW - timedelta(hours=23, minutes=55), self.NOW - timedelta(hours=22))
        assert cycle.due(_Conn(yesterday), "KR", "crawl", timedelta(days=1), False)

    def test_java_token_lines_add_up(self):
        text = ("배치 결과 처리 완료 - 성공: 1건, 토큰 input=100 output=50 캐시읽음=1000 캐시쓰기=10\n"
                "배치 결과 처리 완료 - 성공: 1건, 토큰 input=200 output=50 캐시읽음=0 캐시쓰기=0\n")
        assert cycle._tokens(text) == {"input": 300, "output": 100, "cache_read": 1000, "cache_write": 10}
        assert cycle._llm_cost({"apply": {"tokens": cycle._tokens(text)}})["web_llm_calls"] == 0


def test_metrics_delta_is_per_scope():
    before = {"db": {"hours": 10, "image": 5}, "itinerary": {"hours": 1}}
    after = {"db": {"hours": 14, "image": 5}, "itinerary": {"hours": 3}}
    assert cycle_metrics.delta(before, after) == {"db": {"hours": 4, "image": 0}, "itinerary": {"hours": 2}}


def test_java_stage_env_turns_off_other_stages(monkeypatch, tmp_path):
    seen = {}

    class Done:
        returncode = 0

    def fake_run(cmd, env, stdout, stderr, timeout=None):
        seen.update(env)
        return Done()

    monkeypatch.setenv("BATCH_WEB_FACTS_ENABLED", "true")
    monkeypatch.setenv("PLACE_BATCH_JAVA_JP", "java -jar x.jar")
    monkeypatch.setattr(cycle.subprocess, "run", fake_run)
    config = countries.load("JP")
    stats = cycle._java("sources")(None, config, "00000000-0000", print, str(tmp_path))
    assert seen["BATCH_WIKIDATA_ENABLED"] == "true" and seen["BATCH_WEB_FACTS_ENABLED"] == "false"
    assert stats["exit"] == 0


def test_country_file_lock_admits_one_process(monkeypatch, tmp_path):
    monkeypatch.setattr(cycle, "LOCK_DIR", str(tmp_path))
    first = cycle._file_lock("ZZ")
    assert first is not None and cycle._file_lock("ZZ") is None
    first.close()
    again = cycle._file_lock("ZZ")
    assert again is not None
    again.close()


def test_sync_writes_to_the_db_only_when_the_country_sets_apply(monkeypatch):
    from types import SimpleNamespace
    from pipeline import sync
    calls = []
    monkeypatch.setattr(sync, "run", lambda conn, config, log, dry_run: calls.append(dry_run) or {})
    for build in ({}, {"sync_mode": "report"}, {"sync_mode": "apply"}):
        cycle._sync(None, SimpleNamespace(raw={"build": dict(build, policy={})}), "run", print, None)
    assert calls == [True, True, False]
