"""
같은 API 키를 쓰는 모든 나라·프로세스가 나눠 쓰는 호출 한도. 경로 엔진의 ProviderCallBudget(Java)과 같은 Valkey 키
(route:budget:{공급자}:m:<분>·d:<날짜>·mo:<달>)와 같은 원자적 스크립트를 써서, 교통·장소 수집이 같은 키를 쓰면 한 카운터를 함께 센다.
키별 전체 한도는 countries/apis.json 한 곳에 둔다. 카운터를 못 읽으면 호출하지 않는다(무료 한도를 넘으면 과금되는 공급자가 있다).
"""
from __future__ import annotations

import json
import os
import time
from datetime import datetime
from zoneinfo import ZoneInfo

APIS_FILE = os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))), "countries",
                         "apis.json")
PREFIX = "route:budget:"
TTLS = (120, 2 * 86400, 40 * 86400)
# Java ProviderCallBudget.TAKE와 같은 스크립트. 분·일·월을 한 번에 확인하고 모두 남아 있을 때만 모두 올린다.
TAKE = """
for i = 1, 3 do
  local limit = tonumber(ARGV[i])
  if limit > 0 then
    local n = tonumber(redis.call('GET', KEYS[i]) or '0')
    if n >= limit then return {i, n} end
  end
end
local out = {0}
for i = 1, 3 do
  if tonumber(ARGV[i]) > 0 then
    local n = redis.call('INCR', KEYS[i])
    if n == 1 then redis.call('EXPIRE', KEYS[i], ARGV[i + 3]) end
    out[#out + 1] = n
  else
    out[#out + 1] = 0
  end
end
return out"""


def load_apis(path=APIS_FILE):
    """{공급자 이름: {budget_id, per_minute, daily, monthly, zone}}. 이름은 search.PROVIDERS·공개 API(kakao_local) 이름이다."""
    with open(path, encoding="utf-8") as f:
        return json.load(f)


class CallBudget:
    def __init__(self, apis=None, client=None, now=time.time):
        self.apis = apis if apis is not None else load_apis()
        self._client = client
        self._now = now

    def _redis(self):
        if self._client is None:
            import redis
            self._client = redis.Redis.from_url(os.environ.get("VALKEY_URL", "redis://localhost:6379/0"),
                                                socket_timeout=2, socket_connect_timeout=2)
        return self._client

    def keys(self, budget_id, zone):
        now = self._now()
        local = datetime.fromtimestamp(now, ZoneInfo(zone))
        base = f"{PREFIX}{{{budget_id}}}:"
        return [base + f"m:{int(now * 1000) // 60000}", base + f"d:{local.date().isoformat()}", base + f"mo:{local:%Y-%m}"]

    def take(self, provider):
        """한 번 쓸 수 있으면 세고 True. 한도 설정이 없는 공급자는 세지 않고 True. 카운터 오류면 False."""
        return self.try_take(provider) is None

    def try_take(self, provider):
        """한 번 쓸 수 있으면 세고 None. 아니면 막힌 이유: minute·day·month(그 한도에 닿음), error(카운터를 못 읽음)."""
        api = self.apis.get(provider)
        if not api:
            return None
        limits = (api.get("per_minute", 0), api.get("daily", 0), api.get("monthly", 0))
        try:
            result = self._redis().eval(TAKE, 3, *self.keys(api["budget_id"], api.get("zone", "UTC")),
                                        *[str(x) for x in limits], *[str(x) for x in TTLS])
        except Exception:  # noqa: BLE001 - 카운터를 못 읽으면 한도를 지킬 수 없어 부르지 않는다
            return "error"
        return None if int(result[0]) == 0 else ("minute", "day", "month")[int(result[0]) - 1]

    def used_today(self, provider):
        api = self.apis.get(provider)
        if not api:
            return None
        try:
            value = self._redis().get(self.keys(api["budget_id"], api.get("zone", "UTC"))[1])
        except Exception:  # noqa: BLE001 - 보고용이라 실패해도 수집은 계속한다
            return None
        return int(value or 0)
