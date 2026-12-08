"""
배치 jar의 유료 모델 단계(장소 보강 LLM 배치·임베딩 OpenAI) 일간·월간 비용 상한. 나라·프로세스가 같은 Valkey 장부를 함께 쓴다.
상한 금액은 countries/apis.json(llm_enrich·llm_embedding) 한 곳에 둔다.

jar를 띄우기 전에 이번 실행이 쓸 수 있는 최대 금액(요청 수 × 상한 쪽 단가)을 장부에 먼저 적고(예약), 끝나면 실제 금액과의 차이만
고친다(정산). 그래서 두 나라가 동시에 돌아도 같은 잔액을 두 번 쓰지 않고, 도중에 끊긴 실행은 예약한 만큼 쓴 것으로 남는다.
장부를 읽거나 적을 수 없으면 두 단계를 끈다. 상한을 모르는 채 유료 호출을 하지 않는다.
"""
from __future__ import annotations

import json
import re
import uuid
from decimal import Decimal, ROUND_CEILING
from datetime import datetime
from zoneinfo import ZoneInfo

from .web.budget import PREFIX, TTLS, CallBudget, load_apis

# 보강 배치 경로 모델(gpt-6-luna) Batch 단가(USD/백만 토큰). 배치 jar LlmBudgetProperties.batchPriceOf와 같고, 캐시 쓰기는 입력의 1.25배다. 실제 청구는 공급처 콘솔이 기준이다.
TOKEN_PRICES = {"input": 0.05, "output": 0.25, "cache_read": 0.005, "cache_write": 0.0625}
# 보강 요청 하나의 상한 금액: 가장 긴 갈래(해외 관광지) 입력 2,000토큰을 모두 캐시 쓰기로, 출력은 EnrichPrompt.MAX_TOKENS(1,024)로 본다.
ENRICH_USD_PER_REQUEST = 2_000 * TOKEN_PRICES["cache_write"] / 1e6 + 1_024 * TOKEN_PRICES["output"] / 1e6
# text-embedding-3-small($0.02/백만 토큰)에 장소 하나 임베딩 입력 상한 400토큰을 곱한 값.
EMBEDDING_USD_PER_PLACE = 400 * 0.02 / 1e6
# 임베딩 대기 수는 jar가 같은 실행에서 비우는 장소(무효화)만큼 늘 수 있어 예약에 이만큼 더 둔다.
EMBEDDING_SLACK = 2_000
MICRO = 1_000_000
TOKEN_LINE = re.compile(r"토큰 input=(\d+) output=(\d+) 캐시읽음=(\d+) 캐시쓰기=(\d+)")
_EMBED_USAGE = re.compile(r"OpenAI 임베딩 사용량 입력=(\d+) 건수=(\d+)")
_EMBEDDED = re.compile(r"EmbeddingBatchJob 완료 - 처리: (\d+)건")
# v1 보강에 성공한 장소는 jar가 그 자리에서 다시 임베딩한다(BatchEnrichScheduler → EmbeddingBatchJob.reembed).
_ENRICHED = re.compile(r"BatchEnrichScheduler 완료 - mode=\w+, 보강 성공: (\d+)건")


class Ledger:
    """공급자별 오늘·이번 달 쓴 금액(마이크로 달러 정수 카운터)."""

    def __init__(self, apis=None, client=None, now=None):
        self.apis = apis if apis is not None else load_apis()
        self._budget = CallBudget(self.apis, client)
        self._now = now or (lambda: datetime.now().timestamp())

    def _keys(self, name):
        api = self.apis[name]
        local = datetime.fromtimestamp(self._now(), ZoneInfo(api.get("zone", "UTC")))
        base = f"{PREFIX}{{{api['budget_id']}}}:usd:"
        return base + f"d:{local.date().isoformat()}", base + f"mo:{local:%Y-%m}"

    def remaining(self, name):
        """남은 금액(USD). 장부를 못 읽으면 None."""
        api = self.apis.get(name)
        if not api:
            return None
        day, month = self.spent(name)
        if day is None:
            return None
        return max(0.0, min(api["daily_usd"] - day, api["monthly_usd"] - month))

    def spend(self, name, usd):
        """금액을 더한다(음수면 예약을 돌려준다). 장부 오류는 그대로 던진다."""
        if not usd or name not in self.apis:
            return
        amount = int(round(usd * MICRO))
        with self._budget._redis().pipeline() as pipe:
            pipe.multi()
            for key, ttl in zip(self._keys(name), TTLS[1:]):
                pipe.incrby(key, amount)
                pipe.expire(key, ttl, nx=True)
            pipe.execute()

    def spent(self, name):
        """(오늘, 이번 달) 쓴 금액. 장부를 못 읽으면 (None, None)."""
        try:
            return tuple(int(v or 0) / MICRO for v in self._budget._redis().mget(self._keys(name)))
        except Exception:  # noqa: BLE001 - 장부를 못 읽으면 남은 금액을 모른다
            return None, None


def _allocate(env, enrich_left, embed_left, pending_embeddings):
    """남은 예산으로 배치 jar 환경을 바꾸고 그만큼을 장부에 예약한다. 반환은 결정과 예약 금액(정산에 쓴다)."""
    enrich_on = env.get("BATCH_ENRICH_ENABLED") == "true"
    embed_on = env.get("BATCH_EMBEDDING_ENABLED") == "true"
    if not (enrich_on or embed_on):
        return {}
    reserved = {"llm_enrich": 0.0, "llm_embedding": 0.0}
    decision = {"remaining": {"llm_enrich": enrich_left, "llm_embedding": embed_left}, "reserved": reserved}
    if enrich_on:
        requests = 0
        if enrich_left is not None and embed_left is not None:
            # 보강한 장소마다 재임베딩이 따라와 임베딩 잔액도 함께 본다.
            requests = int(min(enrich_left / ENRICH_USD_PER_REQUEST, embed_left / EMBEDDING_USD_PER_PLACE))
            configured = int(env.get("BATCH_ENRICH_MAX_REQUESTS") or 0)
            requests = min(requests, configured) if configured > 0 else requests
        if requests < 1:
            env["BATCH_ENRICH_ENABLED"] = "false"
        else:
            env["BATCH_ENRICH_MAX_REQUESTS"] = str(requests)
            reserved["llm_enrich"] += requests * ENRICH_USD_PER_REQUEST
            reserved["llm_embedding"] += requests * EMBEDDING_USD_PER_PLACE
        decision["enrich_requests"] = max(requests, 0)
    if embed_on:
        places = 0
        if embed_left is not None:
            places = min(int((embed_left - reserved["llm_embedding"]) // EMBEDDING_USD_PER_PLACE),
                         pending_embeddings + EMBEDDING_SLACK)
        if places < 1:
            env["BATCH_EMBEDDING_ENABLED"] = "false"
        else:
            env["BATCH_EMBEDDING_MAX_PLACES"] = str(places)
            reserved["llm_embedding"] += places * EMBEDDING_USD_PER_PLACE
        decision["embedding_places"] = max(places, 0)
        decision["embedding_pending"] = pending_embeddings
    return decision


def plan(env, ledger, pending_embeddings, *, run_id=None, scope=None):
    """일·월 잔액과 실행 영수증을 함께 예약한다. 이전 호출 결과가 불명확하면 같은 범위를 다시 보내지 않는다."""
    if not any(env.get(flag) == "true" for flag in ("BATCH_ENRICH_ENABLED", "BATCH_EMBEDDING_ENABLED")):
        return {}
    run_id = run_id or str(uuid.uuid4())
    receipt = PREFIX + "llm:run:" + run_id
    lane = PREFIX + "llm:open:" + (scope or run_id)
    providers = ("llm_enrich", "llm_embedding")
    try:
        client = ledger._budget._redis()
        keys = {name: ledger._keys(name) for name in providers}
        counters = [key for pair in keys.values() for key in pair]
        with client.pipeline() as pipe:
            pipe.watch(receipt, lane, *counters)
            if pipe.get(receipt) or pipe.get(lane):
                raise RuntimeError("이전 실행 영수증 대조 필요")
            balances = pipe.mget(counters)
            remaining = []
            for i, name in enumerate(providers):
                api = ledger.apis[name]
                day, month = (int(x or 0) / MICRO for x in balances[i * 2:i * 2 + 2])
                if min(day, month) < 0:
                    raise ValueError("비용 장부 음수")
                remaining.append(max(0, min(api["daily_usd"] - day, api["monthly_usd"] - month)))
            decision = _allocate(env, *remaining, pending_embeddings)
            if not any(decision["reserved"].values()):
                return decision
            decision.update(receipt=receipt, lane=lane)
            record = dict(state="reserved", lane=lane, keys=keys, reserved=decision["reserved"], created=ledger._now())
            pipe.multi()
            for name in providers:
                amount = round(decision["reserved"][name] * MICRO)
                if amount:
                    for key, ttl in zip(keys[name], TTLS[1:]):
                        pipe.incrby(key, amount)
                        pipe.expire(key, ttl, nx=True)
            pipe.set(receipt, json.dumps(record))
            pipe.set(lane, receipt)
            pipe.execute()
            return decision
    except Exception as exc:
        env["BATCH_ENRICH_ENABLED"] = env["BATCH_EMBEDDING_ENABLED"] = "false"
        return {"reserve_failed": True, "reason": str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__,
                "receipt": receipt}


def mark_dispatched(ledger, decision):
    """응답 유실·프로세스 중단 시 영수증과 예약을 남겨 다음 실행이 결제를 다시 시작하지 않게 한다."""
    if "lane" not in decision:
        return
    receipt, lane = decision["receipt"], decision["lane"]
    with ledger._budget._redis().pipeline() as pipe:
        pipe.watch(receipt, lane)
        record = json.loads(pipe.get(receipt))
        if record["state"] != "reserved" or _string(pipe.get(lane)) != receipt:
            raise RuntimeError("이미 요청됐거나 다른 실행이 맡은 예약")
        record["state"] = "dispatched"
        pipe.multi()
        pipe.set(receipt, json.dumps(record))
        pipe.execute()


def _string(value):
    return value.decode() if isinstance(value, bytes) else value


def actual(log_text):
    """배치 jar 로그로 본 실제 금액. {공급자: USD}."""
    tokens = [sum(int(m.group(i)) for m in TOKEN_LINE.finditer(log_text)) for i in range(1, 5)]
    if sum(int(n) for n in _ENRICHED.findall(log_text)) and not any(tokens):
        raise RuntimeError("공급자 사용량 대조 필요: 보강 토큰 누락")
    enrich = sum(t * p for t, p in zip(tokens, TOKEN_PRICES.values())) / 1e6
    embedded = sum(int(n) for n in _EMBEDDED.findall(log_text)) + sum(int(n) for n in _ENRICHED.findall(log_text))
    usage = _EMBED_USAGE.findall(log_text)
    if sum(int(n) for _, n in usage) < embedded:
        raise RuntimeError("공급자 사용량 대조 필요: 임베딩 토큰 누락")
    return {"llm_enrich": round(enrich, 10), "llm_embedding": round(sum(int(t) for t, _ in usage) * 0.02 / MICRO, 10)}


def settle(ledger, decision, log_text):
    """예약과 실제 금액의 차이를 장부에 고친다. 반환은 실제 금액. 정산을 못 적으면 예약이 남아 더 쓴 쪽으로 남는다."""
    return _finish(ledger, decision, actual(log_text), "dispatched", "settled")


def cancel_reserved(ledger, decision):
    """발송 표시 전에 중단된 예약만 반환한다. 공급자가 처리했을 수 있는 예약은 대조 뒤 정산한다."""
    return _finish(ledger, decision, {"llm_enrich": 0.0, "llm_embedding": 0.0}, "reserved", "cancelled")


def _finish(ledger, decision, spent, expected, final):
    if "lane" not in decision:
        return spent
    receipt, lane = decision["receipt"], decision["lane"]
    with ledger._budget._redis().pipeline() as pipe:
        pipe.watch(receipt, lane)
        record = json.loads(pipe.get(receipt))
        if record["state"] == final:
            if record["spent"] != spent:
                raise RuntimeError("이미 정산한 실행의 사용량 불일치")
            return spent
        if record["state"] != expected or _string(pipe.get(lane)) != receipt:
            raise RuntimeError("정산 가능한 요청 영수증 없음")
        changes = {}
        for name, reserved in record["reserved"].items():
            booked = round(reserved * MICRO)
            for key, ttl in zip(record["keys"][name], TTLS[1:]):
                pipe.watch(key)
                balance = pipe.get(key)
                if booked and balance is None and ledger._now() - record["created"] >= ttl:
                    continue
                if booked and (balance is None or int(balance) < booked):
                    raise RuntimeError("예약 카운터 대조 필요")
                charged = int((Decimal(str(spent[name])) * MICRO).to_integral_value(rounding=ROUND_CEILING))
                diff = charged - booked
                if diff:
                    changes[key] = diff
        record.update(state=final, spent=spent)
        pipe.multi()
        for key, diff in changes.items():
            pipe.incrby(key, diff)
        pipe.set(receipt, json.dumps(record))
        pipe.delete(lane)
        pipe.execute()
    return spent


def request_cap_only(log_text, failed_stages):
    """실패가 보강 요청 상한에 닿은 것뿐이면 True. 남은 대상은 다음 날 예산으로 잇는 정상 상태다."""
    return bool(failed_stages) and all("보강" in s for s in failed_stages) and "BATCH_ENRICH_MAX_REQUESTS" in log_text
