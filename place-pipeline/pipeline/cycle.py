"""
나라별 장소 수집 주기 한 번. 설정(countries/<코드>.json)에 켜진 나라마다 주기가 된 작업을 순서대로 돌린다.

  sources  원천 변경 확인·신규 장소(배치 jar: 관광공사 변경 목록·상세·행사, Wikidata 매칭)
  opendata 지자체 오픈데이터 표준 시설 목록(CKAN, 설정 opendata) → 공식 수준 사실
  crawl    증분 수집 대기열(place_web_status)에서 다음 시각이 지난 장소를 우선순위대로: 주소 모으기 → 검색 → 받기·추출 → 상태
  phones   전화번호 공개 API(카카오 로컬)로 전화 없는 장소. 못 찾은 장소는 90일 뒤에 다시 묻는다
  sites    전문 사이트 목록 수집(설정 sites). 지역 커서로 실행마다 이어서 돈다
  apply    배치 jar: 사실·사진 반영(PlaceWebFactJob)·공용 사진·역할·보강(Haiku)·임베딩. 바뀐 장소만 다시 처리한다

작업마다 배치 실행 이력 batch_runs(stage cycle:<작업>, country)에 RUNNING → SUCCESS/FAILED를 남기고, 주기(cadence)가 지나지 않은 작업은 건너뛴다. 실패한 작업은 다음
실행에서 다시 돈다. 한 나라가 실패해도 다른 나라는 돈다. 나라마다 advisory lock을 잡아 같은 나라를 두 프로세스가 함께 돌리지 않는다.
실행 전후 확보율을 같은 SQL로 재서 개선 폭을 남긴다.

실행: .venv/bin/python -m pipeline.cycle --country all        (나라별 DSN은 설정 database.dsn_env의 환경변수)
      .venv/bin/python -m pipeline.cycle --country KR --task crawl --force
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import time
import traceback
import uuid
from argparse import Namespace
from datetime import datetime, timedelta, timezone

from . import countries, cycle_metrics, llm_budget

# 배치 jar 단계 스위치. 작업마다 모두 끈 뒤 그 작업 설정(java_stages)만 켜서, 다른 단계가 함께 돌지 않게 한다.
JAVA_STAGE_FLAGS = ("BATCH_FOURSQUARE_ENABLED", "BATCH_GATEWAYS_ENABLED", "BATCH_NAME_KO_OVERRIDES_ENABLED",
                    "BATCH_ROLE_BACKFILL_ENABLED", "BATCH_COMMONS_IMAGES_ENABLED", "BATCH_WEB_FACTS_ENABLED",
                    "BATCH_DESTINATIONS_ENABLED", "BATCH_PLACE_LINKS_ENABLED", "BATCH_ENRICH_ENABLED", "BATCH_WIKIDATA_ENABLED",
                    "BATCH_WIKIDATA_LANDMARKS_ENABLED", "BATCH_TOURAPI_ENABLED", "BATCH_TOURAPI_SYNC_ENABLED",
                    "BATCH_TOURAPI_DETAIL_ENABLED", "BATCH_TOURAPI_EVENTS_ENABLED", "BATCH_TOURAPI_ACCESSIBILITY_ENABLED",
                    "BATCH_EMBEDDING_ENABLED")
# 증분 수집 한 묶음의 장소 수. 묶음마다 장소 상태를 저장해 도중에 멈춰도 그만큼만 다시 한다.
CRAWL_CHUNK = 2000
# 스케줄러 호출 시각이 조금 흔들려도 주기가 된 작업으로 본다.
DUE_SLACK = timedelta(hours=1)
FAILED_RETRY_BASE = timedelta(minutes=30)
INTERRUPTED = "프로세스가 끝나지 않고 멈췄다"
INTERRUPTED_LIMIT = 3
# 배치 jar 한 번의 상한. 보강 Batch API 결과 대기(최대 24시간)보다 길게 두어 정상 실행은 끊지 않고 멈춘 jar만 끊는다.
JAVA_TIMEOUT_SECONDS = 26 * 3600
# 나라 잠금 파일. DB advisory lock은 DB가 재시작되면 풀려 같은 나라 주기가 겹칠 수 있어 프로세스 수명의 파일 잠금을 함께 잡는다.
LOCK_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "build", "locks")
# 배치 실행 이력(batch_runs)의 단계 이름. 배치 jar 단계와 같은 표에 남긴다.
STAGE_PREFIX = "cycle:"


class Skip(Exception):
    """이번 실행에서 돌릴 수 없는 작업(설정·환경 없음). 실패가 아니다."""


def due(conn, country, task, every, force):
    """주기가 지났거나 마지막 실행이 실패·중단이면 True. 중단된 RUNNING은 잠금을 잡은 뒤 FAILED로 닫아 둔다(close_interrupted)."""
    if force:
        return True
    row = conn.execute("""
        SELECT status, started_at, finished_at FROM batch_runs
        WHERE country = %s AND stage = %s AND status IN ('SUCCESS', 'FAILED', 'RUNNING')
        ORDER BY started_at DESC LIMIT 1""", (country, STAGE_PREFIX + task)).fetchone()
    if row is None:
        return True
    status, started, finished = row
    now = datetime.now(timezone.utc)
    if status == "RUNNING":
        return True
    if status == "FAILED":
        # 실패가 이어지면(공급처 한도·장애) 매 호출마다 다시 돌지 않게 실패 수만큼 늦춘다. 주기보다 길게 미루지는 않는다.
        # 끝난 시각부터 재야 몇 시간 걸린 실패 작업이 끝나자마자 다시 돌지 않는다.
        streak = failure_streak(conn, country, task)
        return streak == 0 or now - (finished or started) >= min(every, FAILED_RETRY_BASE * 2 ** (streak - 1))
    # 시작 시각으로 잰다. 끝난 시각으로 재면 하루 한 번 부를 때 작업 시간만큼 모자라 이틀에 한 번 돈다.
    return now - started >= every - DUE_SLACK


def failure_streak(conn, country, task):
    """이어진 실패 수. 프로세스가 멈춰 닫은 실행(INTERRUPTED)은 하던 일을 못 끝낸 것이라 바로 다시 돌지만, INTERRUPTED_LIMIT번
    이어지면 그 작업이 프로세스를 죽이는 것으로 보고 실패로 센다(뒤 작업이 영영 못 도는 것을 막는다)."""
    rows = conn.execute("""SELECT status, error_message FROM batch_runs WHERE country = %s AND stage = %s
                           AND status IN ('SUCCESS', 'FAILED') ORDER BY started_at DESC LIMIT 8""",
                        (country, STAGE_PREFIX + task)).fetchall()
    failed = interrupted = 0
    for status, error in rows:
        if status != "FAILED":
            break
        if error == INTERRUPTED:
            interrupted += 1
        else:
            failed += 1
    return failed + (interrupted if interrupted >= INTERRUPTED_LIMIT else 0)


def close_interrupted(conn, country):
    """잠금을 잡았으니 남은 RUNNING은 죽은 프로세스의 것이다. FAILED로 닫아 다음 주기가 그 작업을 다시 돌게 한다."""
    return conn.execute("UPDATE batch_runs SET status = 'FAILED', finished_at = now(), error_message = %s "
                        "WHERE country = %s AND status = 'RUNNING'", (INTERRUPTED, country)).rowcount


def _start(conn, run_id, country, task):
    return conn.execute("INSERT INTO batch_runs (run_id, stage, status, country) VALUES (%s, %s, 'RUNNING', %s) RETURNING id",
                        (run_id, STAGE_PREFIX + task, country)).fetchone()[0]


def _end(conn, row_id, status, stats=None, error=None):
    conn.execute("UPDATE batch_runs SET status = %s, finished_at = now(), stats = %s::jsonb, error_message = %s WHERE id = %s",
                 (status, json.dumps(stats or {}, ensure_ascii=False, default=str), (error or "")[:4000] or None, row_id))


def run_country(config, tasks, force=False, log=print, report_dir=None, places=None, queries=None):
    """한 나라의 주기. (나라 코드, 요약)을 돌려준다. 잠금을 못 잡으면 다른 프로세스가 돌고 있는 것이라 건너뛴다."""
    import psycopg
    dsn = os.environ.get(config.database.get("dsn_env", ""))
    if not dsn:
        return config.code, {"status": "SKIPPED", "reason": f"{config.database.get('dsn_env')} 환경변수 없음"}
    lock = _file_lock(config.code)
    if lock is None:
        return config.code, {"status": "SKIPPED", "reason": "같은 나라 주기가 이미 돌고 있다(파일 잠금)"}
    conn = None
    try:
        conn = psycopg.connect(dsn, autocommit=True)
        from .web import hotpepper
        # 약관상 24시간 안에 지워야 하는 원문은 잠금을 못 잡은 실행·그 작업이 돌지 못한 날(키 없음·앞 작업 지연·실패)에도 지운다.
        hotpepper.purge(conn, config.raw.get("hotpepper", {}).get("cache_hours", 24))
        if not conn.execute("SELECT pg_try_advisory_lock(hashtext(%s))", (f"place-cycle:{config.code}",)).fetchone()[0]:
            return config.code, {"status": "SKIPPED", "reason": "같은 나라 주기가 이미 돌고 있다"}
        close_interrupted(conn, config.code)
        run_id = str(uuid.uuid4())
        started = time.monotonic()
        due_tasks = [t for t in tasks if config.every(t) is not None and due(conn, config.code, t, config.every(t), force)]
        results = {t: ("not_due" if config.every(t) else "not_configured") for t in tasks if t not in due_tasks}
        if not due_tasks:
            return config.code, {"status": "NOT_DUE"}
        before = _metrics(conn, config)
        for task in due_tasks:
            row_id = _start(conn, run_id, config.code, task)
            log(f"[{config.code}] {task} 시작")
            try:
                stats = TASK_RUNNERS[task](conn, _limited(config, places, queries), run_id, log, report_dir)
                _end(conn, row_id, "SUCCESS", stats)
                results[task] = stats
            except Skip as e:
                _end(conn, row_id, "SKIPPED", error=str(e))
                results[task] = {"skipped": str(e)}
            except Exception as e:  # noqa: BLE001 - 한 작업 실패로 같은 나라의 다음 작업·다른 나라를 멈추지 않는다
                _end(conn, row_id, "FAILED", error=traceback.format_exc())
                results[task] = {"failed": f"{type(e).__name__}: {e}"[:300]}
                log(f"[{config.code}] {task} 실패: {e}")
        after = _metrics(conn, config)
        summary = {"run_id": run_id, "seconds": round(time.monotonic() - started), "tasks": results,
                   "before": before, "after": after, "delta": cycle_metrics.delta(before, after)
                   if "error" not in before and "error" not in after else {}, "llm": _llm_cost(results)}
        row_id = _start(conn, run_id, config.code, "summary")
        _end(conn, row_id, "SUCCESS", summary)
        if report_dir:
            os.makedirs(report_dir, exist_ok=True)
            with open(os.path.join(report_dir, f"{config.code}-{run_id[:8]}.json"), "w", encoding="utf-8") as f:
                json.dump(summary, f, ensure_ascii=False, indent=1, default=str)
        return config.code, summary
    finally:
        if conn is not None:
            conn.close()
        lock.close()


def _file_lock(code):
    """나라별 배타 잠금 파일. 잡으면 열린 파일(닫으면 풀린다), 다른 프로세스가 쥐고 있으면 None. 프로세스가 죽으면 OS가 푼다."""
    import fcntl
    os.makedirs(LOCK_DIR, exist_ok=True)
    handle = open(os.path.join(LOCK_DIR, f"cycle-{code}.lock"), "w")
    try:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        handle.close()
        return None
    return handle


def _metrics(conn, config):
    """실행 전후 확보율. 보고용 집계 실패가 수집 작업을 막지 않게 오류를 값으로 남긴다."""
    try:
        return cycle_metrics.snapshot(conn, config)
    except Exception as e:  # noqa: BLE001
        return {"error": f"{type(e).__name__}: {e}"[:300]}


def _limited(config, places, queries):
    """검증 실행용 상한(--places·--queries). 주지 않으면 설정 그대로다."""
    if not places and not queries:
        return config
    import dataclasses
    limits = dict(config.limits, **({"places_per_run": places, "site_areas_per_run": max(1, places // 50),
                                     "hotpepper_cells_per_run": max(1, places // 50)} if places else {}))
    search_conf = dict(config.search, **({"queries_per_run": queries} if queries else {}))
    phones = {k: dict(v, per_run=min(v.get("per_run", places or 1), places or v.get("per_run", 1)))
              for k, v in config.public_apis.items()}
    return dataclasses.replace(config, limits=limits, search=search_conf, public_apis=phones)


def _crawl(conn, config, run_id, log, report_dir):
    """대기열에서 CRAWL_CHUNK곳씩 맡아 묶음마다 상태를 남긴다. 도중에 멈춰도 끝난 묶음의 장소는 다음 실행이 다시 맡지 않는다."""
    from collections import Counter
    from .web import run as web
    from .web.store import Store
    limits, search_conf = config.limits, config.search
    total, queries = limits.get("places_per_run", 20000), search_conf.get("queries_per_run", 1000)
    stats, done = Counter(), 0
    while done < total:
        args = Namespace(
            country=config.code, roles=web.SEARCHABLE_ROLES, regions=None, ids=None, limit=min(CRAWL_CHUNK, total - done),
            seed=1, order="priority", queue=True, overture=config.path(config.sources.get("overture")),
            fsq=config.path(config.sources.get("fsq")), osm=config.path(config.sources.get("osm")),
            wikivoyage=",".join(config.path(x) for x in config.sources["wikivoyage"].split(",")) if config.sources.get("wikivoyage")
            else None, search=bool(search_conf.get("providers")) and queries - stats["search.live_queries"] > 0,
            search_limit=queries - stats["search.live_queries"], search_fanout=search_conf.get("fanout", 2),
            search_interval=None, discover_only=False, kakao_local=0, geonames=config.path(config.admin.get("geonames")),
            images=True, render=True, workers=limits.get("workers", 8), out=None)
        chunk = web.run(args, Store(conn), log=lambda m: log(f"[{config.code}] {m}"))
        stats.update({k: v for k, v in chunk.items() if isinstance(v, (int, float)) and k != "last_target_id"})
        stats["chunks"] += 1
        done += chunk.get("targets", 0)
        if chunk.get("targets", 0) < args.limit:
            break
    return dict(stats)


SNAPSHOT_CHUNK = 20000


def source_fingerprint(config):
    """설정한 원천 스냅샷 판의 지문. 매니페스트가 있으면 그 내용, 없으면 파일 크기·수정 시각."""
    import hashlib
    parts = []
    for name in sorted(config.sources):
        for path in (config.path(p) for p in config.sources[name].split(",")):
            manifest = path + ".manifest.json"
            if "*" in path:
                import glob
                parts += [f"{f}:{os.path.getsize(f)}:{int(os.path.getmtime(f))}".encode() for f in sorted(glob.glob(path))]
            elif os.path.exists(manifest):
                with open(manifest, "rb") as f:
                    parts.append(f.read())
            elif os.path.exists(path):
                st = os.stat(path)
                parts.append(f"{path}:{st.st_size}:{int(st.st_mtime)}".encode())
    return hashlib.sha256(b"\n".join(parts)).hexdigest()[:16]


def _snapshots(conn, config, run_id, log, report_dir):
    """원천 스냅샷 판이 바뀌면 모든 장소를 그 판과 다시 맞춘다(네트워크 없음). 수집 대상이 된 장소만 맞추면
    나중에 들어온 판의 전화·홈페이지가 이미 끝난 장소에는 닿지 않는다. 묶음마다 커서를 남겨 중단 뒤 이어서 돈다."""
    from collections import Counter
    from .web import run as web
    from .web.store import Store
    if not config.sources:
        raise Skip("원천 스냅샷 설정 없음")
    cursor_name = f"snapshots:{config.code}"
    fingerprint = source_fingerprint(config)
    row = conn.execute("SELECT value FROM batch_cursors WHERE name = %s", (cursor_name,)).fetchone()
    state = json.loads(row[0]) if row else {}
    if state.get("fingerprint") == fingerprint and state.get("done"):
        raise Skip(f"원천 판 그대로({fingerprint})")
    after = state.get("after", 0) if state.get("fingerprint") == fingerprint else 0
    stats = Counter()
    while True:
        args = Namespace(
            country=config.code, roles=web.SEARCHABLE_ROLES, regions=None, ids=None, limit=SNAPSHOT_CHUNK, after_id=after,
            seed=1, order="priority", queue=False, overture=config.path(config.sources.get("overture")),
            fsq=config.path(config.sources.get("fsq")), osm=config.path(config.sources.get("osm")),
            wikivoyage=",".join(config.path(x) for x in config.sources["wikivoyage"].split(",")) if config.sources.get("wikivoyage")
            else None, search=False, discover_only=True, offline=True, kakao_local=0, geonames=None, images=False, render=False, out=None)
        chunk = web.run(args, Store(conn), log=lambda m: log(f"[{config.code}] {m}"))
        stats.update({k: v for k, v in chunk.items() if isinstance(v, (int, float)) and k != "last_target_id"})
        stats["chunks"] += 1
        after = chunk.get("last_target_id") or after
        finished = chunk.get("targets", 0) < SNAPSHOT_CHUNK
        if finished and config.sources.get("atp"):
            # 판을 다 돈 표시는 체인 지점까지 남긴 뒤에 쓴다. 그 단계가 실패하면 다음 실행이 다시 돈다.
            from .web import atp
            stats.update({f"atp.{k}": v for k, v in atp.load(Store(conn), config.code, config.path(config.sources["atp"]),
                                                            log=lambda m: log(f"[{config.code}] {m}")).items()})
        conn.execute("INSERT INTO batch_cursors (name, value) VALUES (%s, %s) ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, "
                     "updated_at = now()", (cursor_name, json.dumps({"fingerprint": fingerprint, "after": after, "done": finished})))
        if finished:
            break
    stats["fingerprint"] = fingerprint
    return dict(stats)


def _phones(conn, config, run_id, log, report_dir):
    api = config.public_apis.get("kakao_local")
    if not api:
        raise Skip("전화번호 공개 API 설정 없음")
    from .web import run as web
    from .web.store import Store
    return web.lookup_phones(Store(conn), config.code, api.get("per_run", 1000), log=lambda m: log(f"[{config.code}] {m}"),
                             daily_limit=api.get("daily_limit", 0))


def _sites(conn, config, run_id, log, report_dir):
    if not config.sites:
        raise Skip("전문 사이트 설정 없음")
    from .web import sites
    from .web.fetch import Fetcher
    from .web.geohint import AreaNames
    from .web.store import Store
    geonames = config.path(config.admin.get("geonames"))
    names = AreaNames.load(geonames, prefer_hangul=config.raw.get("local_script") == "hangul") if geonames else None
    out = {}
    for name in config.sites:
        out[name] = sites.run(Store(conn), sites.SITES[name], Fetcher(), config.limits.get("site_areas_per_run"),
                              log=lambda m: log(f"[{config.code}] {m}"), area_names=names)
    return out


def _revalidate(conn, config, run_id, log, report_dir):
    """판정 규칙 판이 바뀌면 이미 확정한 검색·사이트 연결을 저장된 원문으로 다시 판정한다."""
    from .web import revalidate
    from .web.store import Store
    cursor_name = f"revalidate:{config.code}"
    fingerprint = revalidate.fingerprint()
    row = conn.execute("SELECT value FROM batch_cursors WHERE name = %s", (cursor_name,)).fetchone()
    if row and row[0] == fingerprint:
        raise Skip(f"판정 규칙 판 그대로({fingerprint})")
    stats = revalidate.run(Store(conn), config.code, log=lambda m: log(f"[{config.code}] {m}"))
    conn.execute("INSERT INTO batch_cursors (name, value) VALUES (%s, %s) ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value, "
                 "updated_at = now()", (cursor_name, fingerprint))
    return dict(stats, fingerprint=fingerprint)


def _releases(conn, config, run_id, log, report_dir):
    if not config.raw.get("releases"):
        raise Skip("원천 갱신 설정 없음")
    from . import releases
    return releases.run(config, log=log)


def _catalog(conn, config, run_id, log, report_dir):
    """원천 판·구축 규칙·설정(catalog.version)이 바뀌었을 때만 카탈로그를 새로 만든다. 실패하면 직전 판이 그대로 current다."""
    if not config.raw.get("build"):
        raise Skip("카탈로그 구축 설정 없음")
    from . import catalog
    version = catalog.version(config)
    built = catalog.current(config.code)
    if built and os.path.basename(built) == version:
        raise Skip(f"원천 판 그대로({version})")
    manifest = catalog.build(config, version, log=log)
    return {"version": version, **manifest["counts"], "seconds": manifest["total_seconds"]}


def _sync(conn, config, run_id, log, report_dir):
    if not config.raw.get("build"):
        raise Skip("카탈로그 구축 설정 없음")
    from . import sync
    # 동기화 규칙이 검증·승인되기 전에는 DB에 쓰지 않고 판정 결과만 남긴다(build.sync_mode: report | apply).
    apply = config.raw["build"].get("sync_mode", "report") == "apply"
    report = sync.run(conn, config, log=log, dry_run=not apply)
    if "skipped" in report:
        raise Skip(report["skipped"])
    return report


def _core_review(conn, config, run_id, log, report_dir):
    from . import core_rebuild

    out = Path(report_dir or "build/cycles") / f"{config.code}-{run_id[:8]}-core"
    return core_rebuild.review(conn, config.code, out)


def _hotpepper(conn, config, run_id, log, report_dir):
    if "hotpepper" not in config.raw:
        raise Skip("Hot Pepper 설정 없음")
    from .web import hotpepper
    from .web.store import Store
    if not os.environ.get("HOTPEPPER_API_KEY"):
        raise Skip("HOTPEPPER_API_KEY 환경변수 없음")
    return hotpepper.run(Store(conn), config, log=lambda m: log(f"[{config.code}] {m}"),
                         cell_limit=config.limits.get("hotpepper_cells_per_run"))


def _opendata(conn, config, run_id, log, report_dir):
    if not config.raw.get("opendata", {}).get("catalogs"):
        raise Skip("오픈데이터 카탈로그 설정 없음")
    from .web import opendata
    from .web.store import Store
    return opendata.run(Store(conn), config, log=lambda m: log(f"[{config.code}] {m}"))


def _java(stage):
    def runner(conn, config, run_id, log, report_dir):
        command = os.environ.get(config.database.get("java_command_env", ""))
        if not command:
            raise Skip(f"{config.database.get('java_command_env')} 환경변수 없음(배치 jar 실행 명령)")
        env = dict(os.environ)
        env.update({flag: "false" for flag in JAVA_STAGE_FLAGS})
        env.update(config.java_stages.get(stage, {}))
        ledger = llm_budget.Ledger()
        pending = conn.execute("SELECT count(*) FROM places WHERE embedding IS NULL AND active").fetchone()[0] \
            if env.get("BATCH_EMBEDDING_ENABLED") == "true" else 0
        scope = f"{config.code}:{stage}"
        budget = llm_budget.plan(env, ledger, pending, run_id=f"{scope}:{run_id}", scope=scope)
        if budget.get("reserve_failed"):
            raise RuntimeError(f"유료 단계 예약 중단: {budget}")
        if budget:
            log(f"[{config.code}] {stage} 유료 모델 예산 {budget}")
        log_path = os.path.join(report_dir or ".", f"{config.code}-{run_id[:8]}-{stage}.log")
        os.makedirs(os.path.dirname(os.path.abspath(log_path)), exist_ok=True)
        with open(log_path, "w", encoding="utf-8") as out:
            llm_budget.mark_dispatched(ledger, budget)
            code = subprocess.run(shlex.split(command), env=env, stdout=out, stderr=subprocess.STDOUT,
                                  timeout=JAVA_TIMEOUT_SECONDS).returncode
        text = open(log_path, encoding="utf-8", errors="replace").read()
        failed = [name.strip() for group in re.findall(r"실패 단계 \d+개: \[(.*?)\] ===", text) for name in group.split(",")]
        capped = code != 0 and llm_budget.request_cap_only(text, failed)
        incomplete = any(marker in text for marker in ("공급자 사용량 대조 필요", "배치 결과 대기 실패",
                                                       "배치 결과 다운로드 실패", "배치 결과 다운로드 중 예외"))
        if "lane" in budget and ((code != 0 and not capped) or incomplete):
            raise RuntimeError(f"공급자 사용량 대조 필요: {budget['receipt']} (로그 {log_path})")
        stats = {"exit": code, "log": log_path, "tokens": _tokens(text), "failed_stages": failed, "llm_budget": budget,
                 "llm_usd": llm_budget.settle(ledger, budget, text)}
        if code != 0 and llm_budget.request_cap_only(text, failed):
            # 오늘 예산만큼 보강하고 남은 대상은 다음 실행이 잇는다. 실패로 두면 재시도가 같은 날 예산을 다시 찾는다.
            stats["enrich_capped"], code = True, 0
        if stage == "apply" and code == 0:
            stats["applied_places"] = conn.execute(
                "UPDATE place_web_status w SET applied_at = now() FROM places p WHERE p.id = w.place_id AND p.country = %s "
                "AND w.extracted_at IS NOT NULL AND (w.applied_at IS NULL OR w.applied_at < w.extracted_at)",
                (config.code,)).rowcount
        if code != 0:
            raise RuntimeError(f"배치 jar 종료 코드 {code}, 실패 단계 {failed} (로그 {log_path})")
        return stats
    return runner


def _tokens(text):
    total = {"input": 0, "output": 0, "cache_read": 0, "cache_write": 0}
    for m in llm_budget.TOKEN_LINE.finditer(text):
        for key, value in zip(total, m.groups()):
            total[key] += int(value)
    return total


def _llm_cost(results):
    tokens = {"input": 0, "output": 0, "cache_read": 0, "cache_write": 0}
    for stats in results.values():
        for key, value in (stats.get("tokens", {}) if isinstance(stats, dict) else {}).items():
            tokens[key] += value
    usd = sum(tokens[k] * llm_budget.TOKEN_PRICES[k] / 1e6 for k in tokens)
    return {"tokens": tokens, "estimated_usd": round(usd, 4), "web_llm_calls": 0}


TASK_RUNNERS = {"sources": _java("sources"), "opendata": _opendata, "releases": _releases, "catalog": _catalog, "sync": _sync, "snapshots": _snapshots, "revalidate": _revalidate, "hotpepper": _hotpepper, "crawl": _crawl, "phones": _phones, "sites": _sites, "apply": _java("apply"), "core_review": _core_review}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--country", default="all", help="국가 코드 또는 all(설정에서 enabled인 나라)")
    parser.add_argument("--task", action="append", choices=countries.TASKS, help="이 작업만(여러 번 줄 수 있다)")
    parser.add_argument("--force", action="store_true", help="주기가 지나지 않아도 돌린다")
    parser.add_argument("--report-dir", default="build/cycles")
    parser.add_argument("--places", type=int, help="검증용: 이번 실행에서 맡을 장소 수 상한")
    parser.add_argument("--queries", type=int, help="검증용: 이번 실행에서 보낼 검색 질의 수 상한")
    args = parser.parse_args()
    targets = countries.enabled() if args.country == "all" else [countries.load(args.country)]
    tasks = args.task or list(countries.TASKS)
    summaries = {}
    for config in targets:
        try:
            code, summary = run_country(config, tasks, args.force, report_dir=args.report_dir, places=args.places,
                                        queries=args.queries)
        except Exception as e:  # noqa: BLE001 - 한 나라의 접속·잠금 오류로 다른 나라를 멈추지 않는다
            code, summary = config.code, {"status": "FAILED", "error": f"{type(e).__name__}: {e}"[:300]}
        summaries[code] = summary
        print(json.dumps({code: cycle_metrics.brief(summary)}, ensure_ascii=False, default=str))
    return summaries


if __name__ == "__main__":
    main()
