from pipeline import llm_budget

APIS = {"llm_enrich": {"budget_id": "e", "daily_usd": 0.5, "monthly_usd": 5.0, "zone": "Asia/Seoul"},
        "llm_embedding": {"budget_id": "m", "daily_usd": 0.1, "monthly_usd": 1.0, "zone": "Asia/Seoul"}}


class FakePipeline:
    def __init__(self, redis):
        self.redis = redis
        self.commands = []

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def watch(self, *keys):
        pass

    def multi(self):
        pass

    def get(self, key):
        return self.redis.mget([key])[0]

    def mget(self, keys):
        return self.redis.mget(keys)

    def __getattr__(self, name):
        def enqueue(*args, **kwargs):
            self.commands.append((name, args, kwargs))
        return enqueue

    def execute(self):
        for name, args, kwargs in self.commands:
            getattr(self.redis, name)(*args, **kwargs)


class FakeRedis:
    def __init__(self, broken=False):
        self.data, self.broken = {}, broken

    def mget(self, keys):
        if self.broken:
            raise ConnectionError("valkey down")
        return [self.data.get(k) for k in keys]

    def incrby(self, key, amount):
        if self.broken:
            raise ConnectionError("valkey down")
        self.data[key] = self.data.get(key, 0) + amount
        return self.data[key]

    def pipeline(self):
        return FakePipeline(self)

    def set(self, key, value):
        self.data[key] = value

    def delete(self, key):
        self.data.pop(key, None)

    def expire(self, key, ttl, **kwargs):
        pass


def ledger(redis=None):
    return llm_budget.Ledger(APIS, redis or FakeRedis(), now=lambda: 1796000000)


def test_a_second_country_planning_at_the_same_time_only_gets_what_the_first_did_not_reserve():
    book = ledger()
    first = {"BATCH_ENRICH_ENABLED": "true", "BATCH_EMBEDDING_ENABLED": "false"}
    llm_budget.plan(first, book, 0)
    second = {"BATCH_ENRICH_ENABLED": "true", "BATCH_EMBEDDING_ENABLED": "false"}
    llm_budget.plan(second, book, 0)
    requests = int(first["BATCH_ENRICH_MAX_REQUESTS"]) + int(second.get("BATCH_ENRICH_MAX_REQUESTS", 0))
    assert requests * llm_budget.ENRICH_USD_PER_REQUEST <= 0.5 + 1e-9
    assert second["BATCH_ENRICH_ENABLED"] == "false"


def test_settling_returns_the_unused_reservation_and_keeps_it_when_the_run_never_settles():
    book = ledger()
    env = {"BATCH_ENRICH_ENABLED": "true", "BATCH_EMBEDDING_ENABLED": "false"}
    decision = llm_budget.plan(env, book, 0)
    assert book.remaining("llm_enrich") < 0.001
    log = ("배치 결과 처리 완료 - 성공: 10건, 토큰 input=1000000 output=0 캐시읽음=0 캐시쓰기=0\n"
           "BatchEnrichScheduler 완료 - mode=v1, 보강 성공: 10건, 실패: 0건, 중단 0회")
    log += "\nOpenAI 임베딩 사용량 입력=4000 건수=10"
    llm_budget.mark_dispatched(book, decision)
    spent = llm_budget.settle(book, decision, log)
    assert llm_budget.settle(book, decision, log) == spent
    assert spent["llm_enrich"] == 0.05 and abs(spent["llm_embedding"] - 10 * llm_budget.EMBEDDING_USD_PER_PLACE) < 1e-9
    assert abs(book.remaining("llm_enrich") - 0.45) < 1e-6
    assert abs(book.remaining("llm_embedding") - (0.1 - 10 * llm_budget.EMBEDDING_USD_PER_PLACE)) < 1e-6


def test_enrich_requests_also_respect_the_embedding_budget_for_re_embedding():
    book = ledger()
    book.spend("llm_embedding", 0.1 - 5 * llm_budget.EMBEDDING_USD_PER_PLACE)
    env = {"BATCH_ENRICH_ENABLED": "true", "BATCH_EMBEDDING_ENABLED": "false"}
    llm_budget.plan(env, book, 0)
    assert int(env["BATCH_ENRICH_MAX_REQUESTS"]) <= 5


def test_embedding_runs_in_daily_slices_instead_of_stopping_for_good():
    env = {"BATCH_EMBEDDING_ENABLED": "true"}
    decision = llm_budget.plan(env, ledger(), 1_000_000)
    assert env["BATCH_EMBEDDING_ENABLED"] == "true"
    assert int(env["BATCH_EMBEDDING_MAX_PLACES"]) == decision["embedding_places"] == int(0.1 // llm_budget.EMBEDDING_USD_PER_PLACE)


def test_exhausted_or_unreadable_ledger_turns_paid_stages_off():
    book = ledger()
    book.spend("llm_enrich", 0.5)
    env = {"BATCH_ENRICH_ENABLED": "true", "BATCH_EMBEDDING_ENABLED": "true"}
    llm_budget.plan(env, book, 10)
    assert env["BATCH_ENRICH_ENABLED"] == "false" and env["BATCH_EMBEDDING_ENABLED"] == "true"
    env = {"BATCH_ENRICH_ENABLED": "true", "BATCH_EMBEDDING_ENABLED": "true"}
    llm_budget.plan(env, ledger(FakeRedis(broken=True)), 10)
    assert env["BATCH_ENRICH_ENABLED"] == "false" and env["BATCH_EMBEDDING_ENABLED"] == "false"


def test_request_cap_failure_is_not_a_failure_but_other_stage_failures_are():
    text = "패스당 요청 상한 10건에 닿아 보강 대상이 남음(BATCH_ENRICH_MAX_REQUESTS)"
    assert llm_budget.request_cap_only(text, ["[3/4] 배치 보강"])
    assert not llm_budget.request_cap_only(text, ["[3/4] 배치 보강", "[2/4-웹 사실] 웹 수집 사실·사진 반영"])
    assert not llm_budget.request_cap_only("", ["[3/4] 배치 보강"])


def test_reserved_run_can_be_cancelled_once_but_dispatched_run_cannot():
    import pytest
    book = ledger()
    def reserve(job):
        return llm_budget.plan({"BATCH_ENRICH_ENABLED":"true","BATCH_ENRICH_MAX_REQUESTS":"1"},
                               book, 0, run_id=job, scope="KR:enrich")
    first = reserve("first")
    assert reserve("second")["reserve_failed"]
    llm_budget.cancel_reserved(book, first)
    llm_budget.cancel_reserved(book, first)
    assert book.spent("llm_enrich") == (0, 0)
    second = reserve("second")
    llm_budget.mark_dispatched(book, second)
    with pytest.raises(RuntimeError):
        llm_budget.cancel_reserved(book, second)
    assert reserve("third")["reserve_failed"]
