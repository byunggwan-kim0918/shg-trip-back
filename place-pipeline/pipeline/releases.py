"""
원천 스냅샷의 새 판을 확인하고 받아 검증한 뒤 지금 판과 바꾼다. 교체하면 snapshots 작업이 매니페스트 지문 변화로 모든 장소를
다시 맞춘다. 받기·검증이 실패하면 지금 판을 그대로 두고 작업을 실패로 남겨 다음 주기가 다시 시도한다.

  overture  S3 릴리스 목록의 최신 판이 매니페스트 판보다 새로우면 나라 범위(releases.overture.where)를 받는다
  osm       Geofabrik 국가 PBF의 md5가 바뀌었고 지금 판이 min_age보다 오래됐으면 받아 osm.extract로 POI를 뽑는다
  fsq       FSQ_ACCESS_TOKEN이 있고 지금 판이 min_age보다 오래됐으면 나라 범위를 받는다(토큰은 30일마다 다시 받는다)
  wikidata  지금 판이 min_age보다 오래됐으면 나라 범위(bbox) 좌표 항목을 받고, 연결 판정에 쓰는 지명·브랜드·사업체·종류 항목 목록을
            함께 만든다(<경로>-area·brand·business·kind.parquet). WDQS 예절(초당 1회)을 지킨다
  atp       All The Places 최신 실행이 바뀌었으면 그 나라 거미(접미사) 파일을 하나씩 받고, 여행 업종 지점이 절반 넘는 거미만 남긴다
            (새 브랜드 거미가 생기면 자동으로 들어온다)

교체 직전 판은 <경로>.prev(ATP는 <폴더>.prev)로 한 벌 남긴다. 나라 설정 sources.<원천>이 교체할 경로다.
"""
from __future__ import annotations

import glob
import hashlib
import json
import os
import re
import shutil
import time
import urllib.parse
import urllib.request
from datetime import datetime, timezone

from . import snapshot, sources
from .web import atp as atp_rules
from .countries import duration

# 새 판 행 수가 지금 판보다 이만큼 넘게 줄면 받다 끊겼거나 범위 조건이 틀린 것으로 보고 바꾸지 않는다.
MAX_SHRINK = 0.2
OVERTURE_LISTING = "https://overturemaps-us-west-2.s3.amazonaws.com/?list-type=2&prefix=release/&delimiter=/"
_OVERTURE_RELEASE = re.compile(r"<Prefix>release/(\d{4}-\d{2}-\d{2}\.\d+)/</Prefix>")
ATP_LATEST = "https://data.alltheplaces.xyz/runs/latest.json"
# 받는 주소는 설정·공급처 응답에서 오므로 이 호스트만 받는다.
ALLOWED_HOSTS = {"overturemaps-us-west-2.s3.amazonaws.com", "download.geofabrik.de", "data.alltheplaces.xyz",
                 "alltheplaces-data.openaddresses.io"}
USER_AGENT = "shg-trip-place-pipeline/1.0 (+source snapshot refresh)"
ATP_FILE_INTERVAL_SECONDS = 1.0
DOWNLOAD_TIMEOUT_SECONDS = 120
MAX_DOWNLOAD_BYTES = 8 << 30
DUCKDB_MEMORY = "3GB"


class Unchanged(Exception):
    """받을 새 판이 없다(실패가 아니다)."""


class Rejected(RuntimeError):
    """받은 판이 검증을 통과하지 못했다. 같은 판을 다시 받지 않게 <경로>.rejected.json에 남긴다."""


def run(config, log=print, now=None):
    """나라 설정 releases의 원천마다 새 판을 확인한다. 하나라도 실패하면 나머지를 다 본 뒤 RuntimeError."""
    now = now or datetime.now(timezone.utc)
    stats, failures = {}, []
    for name, spec in config.raw.get("releases", {}).items():
        target = config.path(config.sources.get(name))
        if not target:
            failures.append(f"{name}: sources.{name} 경로 없음")
            continue
        try:
            stats[name] = REFRESHERS[name](spec, target, now, lambda m, n=name: log(f"[{config.code}] {n}: {m}"))
        except Unchanged as e:
            stats[name] = str(e)
        except Rejected as e:
            failures.append(f"{name}: 판 거부 {e}"[:300])
            log(f"[{config.code}] {name}: 판 거부 {e}")
        except Exception as e:  # noqa: BLE001 - 한 원천 실패로 다른 원천 갱신을 멈추지 않는다
            failures.append(f"{name}: {type(e).__name__}: {e}"[:300])
            log(f"[{config.code}] {name}: 갱신 실패 {e}")
    if failures:
        raise RuntimeError(f"원천 갱신 실패 {failures} (나머지 {stats})")
    return stats


def overture(spec, target, now, log):
    current = _manifest(target).get("release")
    latest = max(_OVERTURE_RELEASE.findall(_get(OVERTURE_LISTING).decode()), default=None)
    if not latest:
        raise RuntimeError("Overture 릴리스 목록이 비었다")
    if current and latest <= current:
        raise Unchanged(f"판 그대로({current})")
    _skip_rejected(target, latest)
    log(f"새 판 {latest}(지금 {current}) 받기")
    con = _duckdb()
    sources.connect_overture(con)
    tmp = _tmp(target)
    manifest = snapshot.pull(con, sources.OVERTURE, sources.overture_select(latest, spec["where"]), tmp, spec["scope"], latest)
    return _replace(target, tmp, manifest, log, version=latest)


def osm(spec, target, now, log):
    current = _manifest(target)
    if _younger_than(current, spec.get("min_age", "30d"), now):
        raise Unchanged("최소 간격 안")
    url = spec["pbf_url"]
    remote_md5 = _get(url + ".md5").decode().split()[0]
    if remote_md5 == current.get("input_md5"):
        raise Unchanged("PBF 그대로")
    _skip_rejected(target, remote_md5)
    # 두 나라 OSM이 같은 폴더에 있어 받는 자리는 대상마다 따로 둔다.
    work = target + ".download"
    os.makedirs(work, exist_ok=True)
    pbf = os.path.join(work, os.path.basename(urllib.parse.urlsplit(url).path))
    try:
        log(f"PBF 받기 {url}")
        if _download(url, pbf, "md5") != remote_md5:
            _reject(target, remote_md5, "PBF md5가 공급처 값과 다르다")
        from . import osm as osm_extract
        con = _duckdb()
        tmp = _tmp(target)
        manifest = osm_extract.extract(con, pbf, tmp, log=log)
        manifest.update(input_md5=remote_md5, release=remote_md5[:12])
        _write_manifest(tmp, manifest)
        return _replace(target, tmp, manifest, log, version=remote_md5)
    finally:
        shutil.rmtree(work, ignore_errors=True)


def fsq(spec, target, now, log):
    if not os.environ.get("FSQ_ACCESS_TOKEN", "").strip():
        raise Unchanged("FSQ_ACCESS_TOKEN 없음(Places Portal 토큰은 30일마다 다시 받는다)")
    if _younger_than(_manifest(target), spec.get("min_age", "30d"), now):
        raise Unchanged("최소 간격 안")
    import duckdb
    release = f"os-latest@{now.date().isoformat()}"
    con = _duckdb()
    sources.connect_fsq(con)
    tmp = _tmp(target)
    select = sources.fsq_select(spec["where"])
    try:
        manifest = snapshot.pull(con, sources.FSQ, select, tmp, spec["scope"], release)
    except duckdb.HTTPException:
        # 카탈로그가 내준 파일 접근 자격은 받는 도중 만료된다. 다시 붙어 한 번만 더 받는다.
        sources.connect_fsq(con)
        manifest = snapshot.pull(con, sources.FSQ, select, tmp, spec["scope"], release)
    return _replace(target, tmp, manifest, log, version=release)


def atp(spec, target, now, log):
    folder = os.path.dirname(target)
    current = _read_json(os.path.join(folder, "manifest.json"))
    latest = json.loads(_get(ATP_LATEST))
    run_id = latest["run_id"]
    if run_id == current.get("release"):
        raise Unchanged(f"실행 그대로({run_id})")
    _skip_rejected(folder, run_id)
    base = latest["output_url"].rsplit("/", 1)[0]
    results = json.loads(_get(latest["stats_url"]))["results"]
    suffix = spec["suffix"]
    spiders = sorted(r["spider"] for r in results if r["spider"].endswith(suffix) and r.get("features", 0) > 0)
    if not spiders:
        raise RuntimeError(f"실행 {run_id}에 {suffix} 거미가 없다")
    tmp = folder + ".tmp"
    shutil.rmtree(tmp, ignore_errors=True)
    os.makedirs(tmp)
    files, excluded, failed = {}, [], []
    # 여행 업종이 아니라고 본 거미는 다음 실행부터 받지 않는다(일본은 거미 대부분이 은행·약국·주유소라 매번 받으면 수백 MB다).
    known_other = set(current.get("excluded", []))
    for spider in spiders:
        if not re.fullmatch(r"[a-z0-9_]+", spider) or spider in known_other:
            continue
        path = os.path.join(tmp, f"{spider}.geojson")
        try:
            digest = _download(f"{base}/output/{spider}.geojson", path, "sha256")
            features = len(_read_json(path).get("features", []))
        except (OSError, ValueError, RuntimeError) as e:
            # 거미 파일 하나가 깨져도 나머지는 새 판으로 바꾸고, 그 거미는 지금 판 파일을 그대로 둔다.
            failed.append(spider)
            log(f"{spider} 받기 실패, 지금 판 유지: {e}")
            old = os.path.join(folder, f"{spider}.geojson")
            if os.path.exists(old) and os.path.basename(old) in current.get("files", {}):
                shutil.copy2(old, path)
                files[os.path.basename(path)] = current["files"][os.path.basename(old)]
            continue
        if features and atp_rules.travel_share(path) >= atp_rules.TRAVEL_SHARE:
            files[os.path.basename(path)] = {"features": features, "sha256": digest}
        else:
            excluded.append(spider)
            os.remove(path)
        time.sleep(ATP_FILE_INTERVAL_SECONDS)
    manifest = {"source": "atp", "license": "CC0-1.0", "terms_url": "https://www.alltheplaces.xyz/", "release": run_id,
                "fetched_at": now.isoformat(timespec="seconds"), "files": files,
                "excluded": sorted(known_other & set(spiders) | set(excluded)),
                "features": sum(f["features"] for f in files.values())}
    try:
        _check_rows(current.get("features"), manifest["features"])
    except RuntimeError as e:
        shutil.rmtree(tmp, ignore_errors=True)
        _reject(folder, run_id, str(e))
    with open(os.path.join(tmp, "manifest.json"), "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=1)
    shutil.rmtree(folder + ".prev", ignore_errors=True)
    if os.path.isdir(folder):
        os.replace(folder, folder + ".prev")
    os.replace(tmp, folder)
    log(f"교체 {current.get('release')} → {run_id}, 거미 {len(files)}개 {manifest['features']}곳")
    return {"release": run_id, "spiders": len(files), "features": manifest["features"], "failed_spiders": failed}


def wikidata(spec, target, now, log):
    age = spec.get("min_age", "30d")
    if _younger_than(_manifest(target), age, now):
        raise Unchanged("최소 간격 안")
    # 판 이름이 받은 날짜라 같은 판 비교로는 거부를 기억하지 못한다. 거부한 뒤 최소 간격 동안 WDQS를 다시 부르지 않는다.
    rejected = _read_json(target + ".rejected.json")
    if rejected.get("at") and now - datetime.fromisoformat(rejected["at"]) < duration(age):
        raise Unchanged(f"검증에 실패한 판 그대로({rejected.get('reason')})")
    from types import SimpleNamespace
    from . import wikidata as wd
    lists = {"area": wd.write_area_qids, "brand": wd.write_brand_qids, "business": wd.write_business_qids,
             "kind": wd.write_kind_qids}
    for name in lists:
        for leftover in glob.glob(wikidata_list(target, name) + ".tmp*"):
            os.remove(leftover)
    lon0, lat0, lon1, lat1 = spec["bbox"]
    area = SimpleNamespace(name=spec["scope"], country=spec["country"], lon0=lon0, lat0=lat0, lon1=lon1, lat1=lat1)
    tmp = _tmp(target)
    manifest = wd.pull(area, tmp, log=lambda m: None)
    _validate(target, tmp, manifest, version=manifest["release"])
    import duckdb
    qids = [r[0] for r in duckdb.sql(f"SELECT qid FROM read_parquet('{tmp}')").fetchall()]
    for name, write in lists.items():
        log(f"{name} 항목 목록 {len(qids)}개 묻기")
        write(qids, wikidata_list(target, name) + ".tmp")
    # 목록을 먼저 바꾸고 스냅샷을 마지막에 바꾼다. 사이에 멈추면 스냅샷 매니페스트가 옛 판이라 다음 실행이 둘 다 다시 받는다.
    for name in lists:
        for suffix in ("", ".manifest.json"):
            os.replace(wikidata_list(target, name) + ".tmp" + suffix, wikidata_list(target, name) + suffix)
    return _replace(target, tmp, manifest, log, version=manifest["release"])


def wikidata_list(target, name):
    """스냅샷 경로 옆 항목 목록 경로(korea.parquet → korea-area.parquet)."""
    root, ext = os.path.splitext(target)
    return f"{root}-{name}{ext}"


REFRESHERS = {"overture": overture, "osm": osm, "fsq": fsq, "atp": atp, "wikidata": wikidata}


def _replace(target, tmp, manifest, log, version):
    """검증을 통과하면 지금 판을 .prev로 밀고 새 판을 제자리에 둔다. 매니페스트를 나중에 바꿔 지문이 반쯤 바뀐 판을 보지 않게 한다."""
    old = _manifest(target)
    _validate(target, tmp, manifest, version)
    if os.path.exists(target):
        os.replace(target, _prev(target))
        if os.path.exists(target + ".manifest.json"):
            os.replace(target + ".manifest.json", _prev(target) + ".manifest.json")
    os.replace(tmp, target)
    os.replace(tmp + ".manifest.json", target + ".manifest.json")
    if os.path.exists(target + ".rejected.json"):
        os.remove(target + ".rejected.json")
    log(f"교체 {old.get('release') or old.get('fetched_at')} → {manifest.get('release')}, {old.get('rows')} → {manifest['rows']}행")
    return {"release": manifest.get("release"), "rows": manifest["rows"], "previous_rows": old.get("rows")}


def _validate(target, tmp, manifest, version):
    """행 수·열이 기준을 못 넘으면 받은 파일을 지우고 거부를 남긴다(Rejected)."""
    try:
        _check_rows(_manifest(target).get("rows"), manifest.get("rows"))
        _check_columns(target, tmp)
    except RuntimeError as e:
        for leftover in glob.glob(tmp + "*"):
            os.remove(leftover)
        _reject(target, version, str(e))


def _skip_rejected(target, version):
    rejected = _read_json(target + ".rejected.json")
    if rejected.get("version") == version:
        raise Unchanged(f"검증에 실패한 판 {version} 그대로({rejected.get('reason')})")


def _reject(target, version, reason):
    with open(target + ".rejected.json", "w", encoding="utf-8") as f:
        json.dump({"version": version, "reason": reason, "at": datetime.now(timezone.utc).isoformat(timespec="seconds")}, f,
                  ensure_ascii=False)
    raise Rejected(f"{version}: {reason}")


def _check_rows(old_rows, new_rows):
    if not new_rows:
        raise RuntimeError("새 판이 비었다")
    if old_rows and new_rows < old_rows * (1 - MAX_SHRINK):
        raise RuntimeError(f"새 판 행 수가 너무 줄었다({old_rows} → {new_rows})")


def _check_columns(target, tmp):
    """수집기가 읽는 열이 새 판에서 빠지면 바꾸지 않는다. 새로 생긴 열은 괜찮다."""
    if not os.path.exists(target):
        return
    import duckdb
    con = duckdb.connect()
    columns = lambda p: {r[0] for r in con.execute("SELECT name FROM parquet_schema(?)", [p]).fetchall()}  # noqa: E731
    missing = columns(target) - columns(tmp)
    if missing:
        raise RuntimeError(f"새 판에 없는 열 {sorted(missing)[:10]}")


def _get(url, limit=64 << 20):
    _check_host(url)
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=DOWNLOAD_TIMEOUT_SECONDS) as r:
        _check_host(r.geturl())
        body = r.read(limit + 1)
    if len(body) > limit:
        raise RuntimeError(f"응답이 너무 크다 {url}")
    return body


def _download(url, path, algorithm):
    """파일로 받으며 해시를 잰다. 반환은 hexdigest. 중간에 끊기면 부분 파일을 지운다."""
    _check_host(url)
    digest = hashlib.new(algorithm)
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    size = 0
    try:
        with urllib.request.urlopen(request, timeout=DOWNLOAD_TIMEOUT_SECONDS) as r, open(path, "wb") as out:
            _check_host(r.geturl())
            expected = r.headers.get("Content-Length")
            for block in iter(lambda: r.read(1 << 20), b""):
                size += len(block)
                if size > MAX_DOWNLOAD_BYTES:
                    raise RuntimeError(f"파일이 너무 크다 {url}")
                digest.update(block)
                out.write(block)
        if expected and expected.isdigit() and int(expected) != size:
            raise RuntimeError(f"받다 끊겼다 {url} ({size}/{expected})")
    except BaseException:
        if os.path.exists(path):
            os.remove(path)
        raise
    return digest.hexdigest()


def _check_host(url):
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != "https" or parts.hostname not in ALLOWED_HOSTS:
        raise RuntimeError(f"허용하지 않은 원천 주소 {url[:120]}")


def _duckdb():
    import duckdb
    con = duckdb.connect()
    con.execute(f"SET memory_limit = '{DUCKDB_MEMORY}'")
    con.execute("SET enable_progress_bar = false")
    return con


def _younger_than(manifest, age, now):
    fetched = manifest.get("fetched_at")
    if not fetched:
        return False
    return now - datetime.fromisoformat(fetched) < duration(age)


def _manifest(target):
    return _read_json(target + ".manifest.json") if target else {}


def _read_json(path):
    if not os.path.exists(path):
        return {}
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def _write_manifest(path, manifest):
    with open(path + ".manifest.json", "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)


def _tmp(target):
    tmp = target + ".tmp"
    for leftover in glob.glob(tmp + "*"):
        os.remove(leftover)
    return tmp


def _prev(target):
    root, ext = os.path.splitext(target)
    return f"{root}.prev{ext}"
