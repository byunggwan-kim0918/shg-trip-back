"""
자동 수집 운영 점검. 스케줄러(launchd)가 매시간 check를 불러 Hot Pepper 원문 기한 정리와 상태 기록(status.md), 이상 알림을 한다.

  python -m pipeline.ops status            지금 상태(작업별 마지막 실행·다음 실행·실패 원인, 대기열, 확보율, API·LLM 사용량, 원천 판)
  python -m pipeline.ops check --write F   status를 F에 쓰고, 이상이 있으면 알림(macOS 알림 센터, 같은 이상은 6시간에 한 번)
  python -m pipeline.ops purge-hotpepper   Hot Pepper 원문 중 기한(23시간)이 지난 행 삭제

나라별 DSN은 나라 설정 database.dsn_env 환경변수에서 읽는다. 상태를 읽지 못한 항목은 비우지 않고 오류로 적는다.
"""
from __future__ import annotations

import argparse
import glob
import json
import os
import shutil
import subprocess
import time
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo

from . import countries, cycle, llm_budget
from .web.budget import CallBudget, load_apis

# 약관상 24시간 안에 지워야 한다. 점검 주기(30분)와 Docker·DB 기동 대기(최대 약 7분)가 겹쳐도 넘지 않게 22시간에 지운다.
HOTPEPPER_KEEP_HOURS = 22
ALERT_REPEAT = timedelta(hours=6)
FAILURE_STREAK_ALERT = 3
# 수집 작업은 1시간 주기라 이만큼 성공이 없으면 스케줄러·잠자기·DB 문제다.
CRAWL_SILENCE_ALERT = timedelta(hours=6)
LLM_MONTH_ALERT_RATIO = 0.8
MIN_FREE_DISK_GB = 20
# 상태 문서의 시각은 운영자 시간대로 맞춘다(나라 DB마다 세션 시간대가 다르다).
SHOWN_ZONE = ZoneInfo("Asia/Seoul")
LAUNCHD_LABELS = ("com.shgtrip.collect.kr", "com.shgtrip.collect.jp", "com.shgtrip.collect.ops", "com.shgtrip.collect.awake")


def collect():
    """상태 한 벌. {countries: {코드: {...}}, apis: {...}, llm: {...}, launchd: {...}, disk_free_gb}."""
    out = {"at": datetime.now(timezone.utc).isoformat(timespec="seconds"), "countries": {}}
    for config in countries.enabled():
        try:
            out["countries"][config.code] = _country(config)
        except Exception as e:  # noqa: BLE001 - 한 나라 DB를 못 읽어도 나머지 상태는 적는다
            out["countries"][config.code] = {"error": f"{type(e).__name__}: {e}"[:200]}
    out["apis"] = _apis()
    out["llm"] = _llm()
    out["launchd"] = {label.rsplit(".", 1)[1]: _launchd(label) for label in LAUNCHD_LABELS}
    out["disk_free_gb"] = round(shutil.disk_usage(os.path.dirname(__file__)).free / 2**30, 1)
    return out


def _country(config):
    import psycopg
    with psycopg.connect(os.environ[config.database["dsn_env"]], connect_timeout=5) as conn:
        tasks = {}
        for task in countries.TASKS:
            every = config.every(task)
            if every is None:
                continue
            row = conn.execute("""
                SELECT status, started_at, finished_at, left(coalesce(error_message, ''), 2000) FROM batch_runs
                WHERE country = %s AND stage = %s ORDER BY started_at DESC LIMIT 1""", (config.code, cycle.STAGE_PREFIX + task)).fetchone()
            streak = cycle.failure_streak(conn, config.code, task)
            tasks[task] = {"every": config.cadence[task], "failures": streak, **_last(row, every, streak)}
        last_crawl = conn.execute("SELECT max(finished_at) FROM batch_runs WHERE country = %s AND stage = 'cycle:crawl' "
                                  "AND status = 'SUCCESS'", (config.code,)).fetchone()[0]
        summary = conn.execute("SELECT stats -> 'after' FROM batch_runs WHERE country = %s AND stage = 'cycle:summary' "
                               "ORDER BY started_at DESC LIMIT 1", (config.code,)).fetchone()
        usable = (summary[0] or {}).get("usable", {}) if summary else {}
        queue = {state: due for state, due, _ in conn.execute(_QUEUE, {"country": config.code}).fetchall()}
        last_sync = conn.execute("SELECT stats FROM batch_runs WHERE country = %s AND stage = 'cycle:sync' AND status = 'SUCCESS' "
                                 "ORDER BY started_at DESC LIMIT 1", (config.code,)).fetchone()
        apply_budget = conn.execute("SELECT stats -> 'llm_budget' FROM batch_runs WHERE country = %s AND stage = 'cycle:apply' "
                                    "AND status = 'SUCCESS' ORDER BY started_at DESC LIMIT 1", (config.code,)).fetchone()
        hotpepper = conn.execute("SELECT count(*), extract(epoch FROM now() - min(fetched_at)) / 3600 FROM provider_records "
                                 "WHERE provider = 'hotpepper'").fetchone()
    return {"tasks": tasks, "last_crawl_success": last_crawl.astimezone(SHOWN_ZONE).isoformat(timespec="minutes") if last_crawl else None,
            "coverage": {scope: usable.get(scope, {}) for scope in ("catalog", "itinerary")},
            "catalog": _catalog_state(config, (last_sync or [None])[0] or {}),
            "queue_due": queue, "llm_budget": (apply_budget or [None])[0] or {}, "hotpepper": {"rows": hotpepper[0], "oldest_hours": round(hotpepper[1] or 0, 1)},
            "sources": _sources(config)}


_QUEUE = """
    SELECT coalesce(w.state, 'PENDING'), count(*) FILTER (WHERE w.place_id IS NULL OR w.next_attempt_at <= now()), count(*)
    FROM places p LEFT JOIN place_web_status w ON w.place_id = p.id
    WHERE p.active AND p.merged_into_id IS NULL AND p.country = %(country)s GROUP BY 1 ORDER BY 1"""


def _last(row, every, streak):
    if row is None:
        return {"status": "NEVER", "next": "다음 호출"}
    status, started, finished, error = row
    if status == "FAILED" and streak:
        wait = min(every, cycle.FAILED_RETRY_BASE * 2 ** (streak - 1))
    elif status == "RUNNING":
        wait = timedelta(0)
    else:
        wait = max(timedelta(0), every - cycle.DUE_SLACK)
    reason = next((line.strip() for line in reversed(error.splitlines()) if line.strip()), "") if error else ""
    return {"status": status, "started": _shown(started),
            "minutes": round((finished - started).total_seconds() / 60) if finished else None,
            "next": _shown(started + wait) if status != "RUNNING" else "실행 중",
            "error": reason[:200] or None}


def _catalog_state(config, sync_stats):
    from . import catalog
    path = catalog.current(config.code)
    if not path:
        return {}
    try:
        with open(os.path.join(path, "manifest.json"), encoding="utf-8") as f:
            counts = json.load(f).get("counts", {})
    except OSError:
        counts = {}
    version = os.path.basename(path)
    if sync_stats.get("version") != version:
        reports = [name for name in os.listdir(path) if name.endswith(".json") and name.startswith(("report-", "sync-"))]
        sync_stats = {}
        if reports:
            latest = max(reports, key=lambda name: name.split("-", 1)[1])
            try:
                with open(os.path.join(path, latest), encoding="utf-8") as f:
                    sync_stats = json.load(f)
            except (OSError, ValueError):
                pass
    new = sync_stats.get("new", {})
    return {"version": version, "catalog": counts.get("catalog"), "changes": counts.get("changes"),
            "db_linked": sync_stats.get("counts", {}).get("catalog_linked"), "new_waiting": new.get("remaining"),
            "catalog_only": new.get("catalog_only")}


def _shown(at):
    return at.astimezone(SHOWN_ZONE).strftime("%m-%d %H:%M")


def _sources(config):
    out = {}
    for name, value in config.sources.items():
        path = config.path(value.split(",")[0])
        manifest = os.path.join(os.path.dirname(path), "manifest.json") if "*" in path else path + ".manifest.json"
        try:
            with open(manifest, encoding="utf-8") as f:
                m = json.load(f)
            out[name] = {"release": m.get("release") or m.get("input_md5", "")[:12] or None, "fetched_at": m.get("fetched_at"),
                         "rows": m.get("rows") or m.get("features")}
            rejected = (os.path.dirname(path) if "*" in path else path) + ".rejected.json"
            if os.path.exists(rejected):
                with open(rejected, encoding="utf-8") as f:
                    out[name]["rejected"] = json.load(f)
        except OSError:
            out[name] = {"release": None, "note": "매니페스트 없음" if glob.glob(path) else "파일 없음"}
    return out


def _apis():
    apis, budget = load_apis(), CallBudget()
    out = {}
    try:
        redis = budget._redis()
        for name, api in apis.items():
            if "budget_id" not in api or name.startswith("llm_"):
                continue
            keys = budget.keys(api["budget_id"], api.get("zone", "UTC"))[1:]
            day, month = (int(v or 0) for v in redis.mget(keys))
            # 월 카운터는 월 한도가 있는 공급자만 센다.
            out[api["budget_id"]] = {"today": day, "daily": api.get("daily"), "month": month if api.get("monthly") else None,
                                     "monthly": api.get("monthly")}
    except Exception as e:  # noqa: BLE001 - 카운터를 못 읽으면 수집도 그 공급자를 부르지 않는다
        out["error"] = f"{type(e).__name__}: {e}"[:200]
    return out


def _llm():
    ledger = llm_budget.Ledger()
    out = {}
    for name in ("llm_enrich", "llm_embedding"):
        day, month = ledger.spent(name)
        api = ledger.apis.get(name, {})
        out[name] = {"today_usd": day, "daily_usd": api.get("daily_usd"), "month_usd": month, "monthly_usd": api.get("monthly_usd")}
    return out


def _launchd(label):
    try:
        text = subprocess.run(["launchctl", "print", f"gui/{os.getuid()}/{label}"], capture_output=True, text=True,
                              timeout=10).stdout
    except (OSError, subprocess.TimeoutExpired):
        return "unknown"
    if not text:
        return "not_loaded"
    state = next((line.split("=", 1)[1].strip() for line in text.splitlines() if line.strip().startswith("state =")), "?")
    exit_code = next((line.split("=", 1)[1].strip() for line in text.splitlines() if "last exit code" in line), "?")
    return f"{state}, last exit {exit_code}"


def alerts(status, now=None):
    """[(키, 문장)]. 키가 같은 알림은 ALERT_REPEAT 안에 다시 보내지 않는다."""
    now = now or datetime.now(timezone.utc)
    out = []
    for code, c in status["countries"].items():
        if "error" in c:
            out.append((f"{code}:db", f"{code} DB를 읽지 못함: {c['error'][:80]}"))
            continue
        for task, t in c["tasks"].items():
            if t["failures"] >= FAILURE_STREAK_ALERT:
                out.append((f"{code}:{task}", f"{code} {task} {t['failures']}회 연속 실패: {(t.get('error') or '')[:80]}"))
        last = c["last_crawl_success"]
        if not last or now - datetime.fromisoformat(last) > CRAWL_SILENCE_ALERT:
            out.append((f"{code}:crawl_silence", f"{code} 수집 성공이 {CRAWL_SILENCE_ALERT}째 없음(마지막 {last})"))
        for name, src in c["sources"].items():
            if src.get("rejected"):
                out.append((f"{code}:release:{name}", f"{code} {name} 새 판 거부: {src['rejected'].get('reason', '')[:80]}"))
        budget = c.get("llm_budget", {})
        if budget.get("embedding_pending") and not budget.get("embedding_places"):
            out.append((f"{code}:embedding_budget", f"{code} 임베딩 대기 {budget['embedding_pending']}곳이 예산 부족으로 밀림"))
        if c["hotpepper"]["oldest_hours"] >= 24:
            out.append((f"{code}:hotpepper", f"{code} Hot Pepper 원문이 {c['hotpepper']['oldest_hours']}시간 지남(24시간 기한)"))
    if "error" in status["apis"]:
        out.append(("valkey", "API 한도 장부(Valkey)를 읽지 못함: 검색·전화 API와 유료 모델 단계가 멈춘다"))
    for name, v in status["llm"].items():
        if v["month_usd"] is not None and v["monthly_usd"] and v["month_usd"] >= v["monthly_usd"] * LLM_MONTH_ALERT_RATIO:
            out.append((f"llm:{name}", f"{name} 이번 달 ${v['month_usd']:.2f} / ${v['monthly_usd']:.2f}"))
    for name, state in status["launchd"].items():
        if state == "not_loaded":
            out.append((f"launchd:{name}", f"스케줄러 작업 {name}이 등록돼 있지 않음"))
    if status["disk_free_gb"] < MIN_FREE_DISK_GB:
        out.append(("disk", f"디스크 남은 공간 {status['disk_free_gb']}GB"))
    return out


def notify(found, state_path, now=None, send=None):
    """새로 생긴(또는 ALERT_REPEAT가 지난) 알림만 보낸다. 반환은 보낸 알림 키."""
    now = time.time() if now is None else now
    send = send or _macos_notification
    try:
        with open(state_path, encoding="utf-8") as f:
            sent = json.load(f)
    except (OSError, ValueError):
        sent = {}
    fresh = [(key, text) for key, text in found if key not in sent or now - sent[key] >= ALERT_REPEAT.total_seconds()]
    for key, text in fresh:
        send(text)
        sent[key] = now
    current = {key for key, _ in found}
    with open(state_path, "w", encoding="utf-8") as f:
        json.dump({k: v for k, v in sent.items() if k in current}, f)
    return [key for key, _ in fresh]


def _macos_notification(text):
    script = f"display notification {json.dumps(text, ensure_ascii=False)} with title \"shg 장소 수집\""
    subprocess.run(["osascript", "-e", script], capture_output=True, timeout=10)


def render(status):
    """사람이 읽는 상태 문서(Markdown)."""
    lines = [f"# 장소 자동 수집 상태 ({status['at']})", ""]
    lines.append("스케줄러: " + ", ".join(f"{k} {v}" for k, v in status["launchd"].items()) + f" · 디스크 여유 {status['disk_free_gb']}GB")
    for code, c in status["countries"].items():
        lines += ["", f"## {code}"]
        if "error" in c:
            lines.append(f"DB 오류: {c['error']}")
            continue
        lines += ["", "| 작업 | 주기 | 마지막 | 상태 | 분 | 다음 | 연속 실패 | 실패 원인 |", "|---|---|---|---|---|---|---|---|"]
        for task, t in c["tasks"].items():
            lines.append(f"| {task} | {t['every']} | {t.get('started', '')} | {t['status']} | {t.get('minutes') or ''} | "
                         f"{t['next']} | {t['failures']} | {(t.get('error') or '').replace('|', '/')[:120]} |")
        cov = c["coverage"]
        fields = ("places", "hours", "closed_days", "website", "phone", "image_shown", "menu", "fee_confirmed_free", "fee_paid")
        lines += ["", "| 확보(마지막 실행 뒤) | " + " | ".join(fields) + " |", "|---" * (len(fields) + 1) + "|"]
        for scope in ("catalog", "itinerary"):
            lines.append(f"| {scope} | " + " | ".join(str(cov.get(scope, {}).get(f, "")) for f in fields) + " |")
        lines += ["", "수집 대기(지금 맡을 장소): " + ", ".join(f"{k} {v:,}" for k, v in c["queue_due"].items()),
                  f"마지막 수집 성공: {c['last_crawl_success']} · Hot Pepper 원문 {c['hotpepper']['rows']}행, 가장 오래된 것 "
                  f"{c['hotpepper']['oldest_hours']}시간",
                  "카탈로그: " + (", ".join(f"{k} {v}" for k, v in c.get("catalog", {}).items()) or "없음"),
                  "원천 판: " + ", ".join(f"{k} {v.get('release')} ({(v.get('fetched_at') or '')[:10]})" for k, v in c["sources"].items())]
    lines += ["", "## API 사용량(오늘·이번 달 / 한도)", ""]
    for key, v in status["apis"].items():
        lines.append(f"- {key}: {v}" if key == "error" else
                     f"- {key}: 오늘 {v['today']:,} / {v['daily'] or '-'}" + (f" · 이번 달 {v['month']:,} / {v['monthly']}" if v["monthly"] else ""))
    lines += ["", "## 유료 모델 비용(오늘·이번 달 / 상한, USD 견적)", ""]
    for name, v in status["llm"].items():
        lines.append(f"- {name}: {_usd(v['today_usd'])} / {v['daily_usd']} · {_usd(v['month_usd'])} / {v['monthly_usd']}")
    return "\n".join(lines) + "\n"


def _usd(value):
    return "읽지 못함" if value is None else f"${value:.4f}"


def purge_hotpepper():
    import psycopg
    from .web import hotpepper
    out = {}
    for config in countries.enabled():
        if "hotpepper" not in config.raw:
            continue
        with psycopg.connect(os.environ[config.database["dsn_env"]], autocommit=True, connect_timeout=5) as conn:
            out[config.code] = hotpepper.purge(conn, HOTPEPPER_KEEP_HOURS)
    return out


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("status")
    check = sub.add_parser("check")
    check.add_argument("--write", required=True, help="상태 문서 경로")
    check.add_argument("--alert-state", help="보낸 알림 기록(기본: 상태 문서 옆 alerts.json)")
    sub.add_parser("purge-hotpepper")
    args = parser.parse_args()
    if args.command == "purge-hotpepper":
        print(json.dumps(purge_hotpepper()))
        return
    status = collect()
    if args.command == "status":
        print(render(status))
        return
    tmp = args.write + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(render(status))
    os.replace(tmp, args.write)
    sent = notify(alerts(status), args.alert_state or os.path.join(os.path.dirname(args.write), "alerts.json"))
    print(json.dumps({"alerts_sent": sent}, ensure_ascii=False))


if __name__ == "__main__":
    main()
