"""Compare the pinned Valhalla image's local extract and native HTTP tile modes offline."""
import argparse
from contextlib import ExitStack, contextmanager
import gzip
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import resource
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen


CASES = (
    ('seoul-auto', 'auto', (37.5547, 126.9707), (37.5796, 126.9770)),
    ('seoul-walk', 'pedestrian', (37.5547, 126.9707), (37.5796, 126.9770)),
    ('tokyo-auto', 'auto', (35.6896, 139.7006), (35.6812, 139.7671)),
    ('tokyo-walk', 'pedestrian', (35.6896, 139.7006), (35.6812, 139.7671)),
    ('seoul-busan', 'auto', (37.5547, 126.9707), (35.1151, 129.0415)),
    ('tokyo-yokohama', 'auto', (35.6812, 139.7671), (35.4660, 139.6221)),
    ('incheon-bridge', 'auto', (37.5249, 126.6429), (37.4602, 126.4407)),
    ('tokyo-bay-tunnel', 'auto', (35.5494, 139.7798), (35.4307, 139.9072)),
    ('jeju-udo-ferry', 'auto', (33.4737, 126.9328), (33.5072, 126.9435)),
    ('uno-naoshima-ferry', 'pedestrian', (34.4918, 133.9536), (34.4576, 133.9723)),
    ('busan-fukuoka', 'auto', (35.1151, 129.0415), (33.5902, 130.4207)),
)
TILE_FILE = re.compile(r'[012](?:/[0-9]{3}){2,3}\.gph')


def ms(started):
    return round((time.monotonic() - started) * 1000, 2)


def emit(**values):
    print(json.dumps(values), flush=True)


class TileOrigin(ThreadingHTTPServer):
    def __init__(self, assets, delay_ms):
        super().__init__(('127.0.0.1', 0), Handler)
        self.archive = (assets / 'valhalla_tiles.tar').open('rb')
        self.archive_size = os.fstat(self.archive.fileno()).st_size
        self.loose = assets / 'valhalla_tiles'
        self.requests = []
        self.delay_ms = delay_ms
        self.errors = []

    def server_close(self):
        super().server_close()
        self.archive.close()


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *_):
        pass

    def do_GET(self):
        started = time.monotonic()
        path = self.path.split('/', 3)[-1]
        range_header = self.headers.get('Range')
        if self.server.delay_ms:
            time.sleep(self.server.delay_ms / 1000)
        status, data, content_range = 404, b'', None
        if path == 'tiles.tar':
            match = re.fullmatch(r'bytes=(\d+)-(\d+)', range_header or '')
            status = 416
            if match:
                left, right = map(int, match.groups())
                if 0 <= left <= right < self.server.archive_size and right - left < 128 << 20:
                    data = os.pread(self.server.archive.fileno(), right - left + 1, left)
                    if len(data) != right - left + 1:
                        self.server.errors.append(f'short archive read: {range_header}')
                    status = 206
                    content_range = f'bytes {left}-{right}/{self.server.archive_size}'
        elif TILE_FILE.fullmatch(path):
            try:
                raw = (self.server.loose / path).read_bytes()
                data = gzip.compress(raw, compresslevel=1, mtime=0)
                status = 200
            except FileNotFoundError:
                pass
        self.send_response(status)
        self.send_header('Content-Length', str(len(data)))
        if content_range:
            self.send_header('Content-Range', content_range)
        self.end_headers()
        # Capture the record before exposing the last byte to Valhalla.
        self.server.requests.append((path, range_header, status, len(data), ms(started)))
        try:
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            self.server.errors.append(f'interrupted payload: {self.path}')


def query(port, endpoint, payload=None, timeout=25):
    request = Request(f'http://127.0.0.1:{port}/{endpoint}',
                      None if payload is None else json.dumps(payload).encode(),
                      {'Content-Type': 'application/json'})
    try:
        with urlopen(request, timeout=timeout) as response:
            return response.status, json.load(response)
    except HTTPError as error:
        with error:
            return error.code, json.load(error)
    except TimeoutError:
        return 504, {'error': 'probe timeout'}


def persist_metrics(process):
    proc = Path(f'/proc/{process.pid}')
    gauges = dict(line.split(':', 1) for line in (proc / 'status').read_text().splitlines() if ':' in line)
    io = dict(line.split(':', 1) for line in (proc / 'io').read_text().splitlines())
    cgroup = Path('/sys/fs/cgroup')
    stat = dict(line.split() for line in (cgroup / 'memory.stat').read_text().splitlines())
    return dict(rss_kib=int(gauges['VmRSS'].split()[0]), hwm_kib=int(gauges['VmHWM'].split()[0]),
                process_read_bytes=int(io['read_bytes']), process_rchar=int(io['rchar']),
                cgroup_current=int((cgroup / 'memory.current').read_text()),
                cgroup_peak=int((cgroup / 'memory.peak').read_text()), cgroup_file=int(stat['file']),
                cgroup_anon=int(stat['anon']))


def transfers(records):
    times = sorted(record[4] for record in records)
    return dict(gets=len(records), range_gets=sum(bool(r[1]) for r in records),
                missing=sum(r[2] == 404 for r in records),
                bytes=sum(r[3] for r in records),
                unique_resources=len({r[1] or r[0] for r in records}),
                tile_origin_p95_ms=times[(95 * len(times) - 1) // 100] if times else None)


@contextmanager
def service(root, args, origin, version, cache):
    assets, mode = args.assets, args.mode
    cfg = json.loads((assets / 'valhalla.json').read_text())
    mjolnir = cfg['mjolnir']
    mjolnir.pop('traffic_extract', None)
    mjolnir.update(use_lru_mem_cache=True, lru_mem_cache_hard_control=True,
                   max_cache_size=args.cache_mib << 20, global_synchronized_cache=True,
                   shortcut_caching=False)
    if mode != 'archive':
        cfg['loki']['use_connectivity'] = False
        mjolnir.pop('tile_extract', None)
        path = 'tiles.tar' if mode == 'range' else '{tilePath}'
        mjolnir.update(tile_dir=str(cache), tile_url_gz=mode == 'gzip',
                       tile_url=f'http://127.0.0.1:{origin.server_port}/{mode}/{version}/{path}')
    cfg['httpd']['service'].update(listen='tcp://127.0.0.1:8002', shutdown_seconds=0, drain_seconds=1)
    config = root / 'config.json'
    config.write_text(json.dumps(cfg))
    log = root / 'valhalla.log'
    request_start = len(origin.requests)
    started = time.monotonic()
    with log.open('w') as output:
        process = subprocess.Popen(['valhalla_service', str(config), '1'], stdout=output, stderr=output)
        try:
            while True:
                try:
                    code, status = query(8002, 'status', timeout=1)
                    if code == 200:
                        break
                except (OSError, ValueError):
                    pass
                if process.poll() is not None or time.monotonic() - started > 30:
                    raise RuntimeError(log.read_text()[-6000:])
                time.sleep(.05)
            if status.get('version') != '3.9.3':
                raise ValueError(f'Unexpected Valhalla version: {status}')
            emit(event='ready', version=version, ready_ms=ms(started), engine=status, cache_mib=args.cache_mib,
                 **transfers(origin.requests[request_start:]), **persist_metrics(process))
            yield process
        finally:
            process.terminate()
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            stats = resource.getrusage(resource.RUSAGE_CHILDREN)
            emit(event='stop', version=version, child_cpu_seconds=round(stats.ru_stime + stats.ru_utime, 3),
                 log_bytes=log.stat().st_size)


def route(case, stage, process, origin):
    name, costing, first, last = case
    before = len(origin.requests)
    start = time.monotonic()
    code, answer = query(8002, 'route', {
        'locations': [{'lat': lat, 'lon': lon} for lat, lon in (first, last)],
        'costing': costing, 'units': 'kilometers',
        'date_time': {'type': 1, 'value': '2026-12-04T09:00'},
    }, timeout=25 if name == 'seoul-busan' else 12)
    elapsed = ms(start)
    if code == 200:
        trip = answer['trip']
        geometry = [leg['shape'] for leg in trip['legs']]
        maneuvers = [m for leg in trip['legs'] for m in leg['maneuvers']]
        result = dict(summary=trip['summary'],
                      shape_sha256=hashlib.sha256(json.dumps(geometry).encode()).hexdigest(),
                      ferry_maneuvers=sum(m['type'] in (28, 29) for m in maneuvers))
    else:
        result = dict(error_code=answer.get('error_code'), error=answer.get('error'))
    emit(event='route', stage=stage, case=name, status=code, response_ms=elapsed,
         result=result, **transfers(origin.requests[before:]), **persist_metrics(process))
    return code


def cache_metrics(cache):
    files = [p.stat() for p in cache.rglob('*.gph*')]
    return dict(cache_files=len(files), cache_bytes=sum(p.st_size for p in files),
                cache_allocated_bytes=sum(p.st_blocks * 512 for p in files))


def run(args):
    with tempfile.TemporaryDirectory(prefix='phase6-tiles-') as directory, TileOrigin(args.assets, args.delay_ms) as origin:
        root = Path(directory)
        threading.Thread(target=origin.serve_forever, daemon=True).start()
        try:
            cache = root / 'v1'
            with ExitStack() as routes:
                process = routes.enter_context(service(root, args, origin, 'v1', cache))
                for case in CASES:
                    code = route(case, 'initial', process, origin)
                    if case == CASES[0] and code == 200:
                        code = route(case, 'same-process', process, origin)
                    if code == 504:
                        routes.close()
                        if case != CASES[-1]:
                            process = routes.enter_context(service(root, args, origin, 'v1', cache))
            if args.mode != 'archive':
                emit(event='cache', version='v1', **cache_metrics(cache))
                with service(root, args, origin, 'v1', cache) as process:
                    route(CASES[0], 'disk-reuse', process, origin)
                new_cache = root / 'v2'
                with service(root, args, origin, 'v2', new_cache) as process:
                    route(CASES[0], 'new-version', process, origin)
                emit(event='cache', version='v2', **cache_metrics(new_cache))
            if origin.errors:
                emit(event='origin-errors', errors=origin.errors)
        finally:
            origin.shutdown()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('archive', 'range', 'gzip'))
    parser.add_argument('--assets', type=Path, default=Path('/custom_files'))
    parser.add_argument('--delay-ms', type=float, default=0)
    parser.add_argument('--cache-mib', type=int, default=192)
    run(parser.parse_args())
