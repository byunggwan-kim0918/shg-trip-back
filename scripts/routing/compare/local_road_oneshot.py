"""Compare Valhalla 3.9.3's one-shot CLI and Python actor with the HTTP route fixture."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import resource
import subprocess
import sys
import tempfile
import time

from local_road_tiles import CASES, emit, ms


def request(case):
    _, costing, first, last = case
    return dict(locations=[{'lat': lat, 'lon': lon} for lat, lon in (first, last)],
                costing=costing, units='kilometers',
                date_time={'type': 1, 'value': '2026-12-04T09:00'})


def route_result(response):
    trip = response['trip']
    geometry = [leg['shape'] for leg in trip['legs']]
    return dict(summary=trip['summary'],
                shape_sha256=hashlib.sha256(json.dumps(geometry).encode()).hexdigest(),
                ferry_maneuvers=sum(m['type'] in (28, 29) for leg in trip['legs'] for m in leg['maneuvers']))


def cgroup():
    root = Path('/sys/fs/cgroup')
    fields = ('cpu.stat', 'memory.stat', 'io.stat')
    counters = {field: (root / field).read_text().strip() for field in fields}
    return dict(counters, **{key: int((root / key).read_text()) for key in ('memory.current', 'memory.peak')})


def cli(config, case):
    started = time.monotonic()
    # Current CLI accepts a JSON file. Keep coordinates out of the process argument list.
    with tempfile.NamedTemporaryFile(mode='w', suffix='.json') as query:
        json.dump(request(case), query)
        query.flush()
        process = subprocess.run(['valhalla_service', str(config), 'route', query.name],
                                 capture_output=True, text=True, timeout=4, check=True)
    return dict(case=case[0], route_ms=ms(started), result=route_result(json.loads(process.stdout)))


def batch(config, names):
    started = time.monotonic()
    from valhalla import Actor
    actor = Actor(config)
    initialized = ms(started)
    results = []
    for case in CASES:
        if case[0] in names:
            before = time.monotonic()
            result = route_result(actor.route(request(case)))
            results.append(dict(case=case[0], route_ms=ms(before), result=result))
    emit(actor_ms=initialized, routes=results, peak_rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss)


def run(assets, mode):
    cfg = json.loads((assets / 'valhalla.json').read_text())
    mjolnir = cfg['mjolnir']
    mjolnir.pop('traffic_extract', None)
    mjolnir.update(use_lru_mem_cache=True, lru_mem_cache_hard_control=True, max_cache_size=192 << 20,
                   global_synchronized_cache=True, shortcut_caching=False)
    cfg['logging'] = {'type': 'std_err'}
    with tempfile.TemporaryDirectory(prefix='phase6-oneshot-') as work:
        config = Path(work) / 'valhalla.json'
        config.write_text(json.dumps(cfg))
        before = cgroup()
        stages = (('generation', CASES, 20),
                  ('changed-edit', (CASES[3], CASES[6]), 4),
                  ('different-cities', (CASES[0], CASES[2]), 4))
        for stage, cases, budget in stages:
            started = time.monotonic()
            if mode == 'cli':
                if stage == 'different-cities':
                    with ThreadPoolExecutor(max_workers=2) as pool:
                        rows = list(pool.map(lambda case: cli(config, case), cases))
                else:
                    rows = [cli(config, case) for case in cases]
                detail = dict(routes=rows, peak_rss_kib=resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss)
            else:
                process = subprocess.run([sys.executable, __file__, '--batch', str(config), *(c[0] for c in cases)],
                                         capture_output=True, text=True, timeout=budget, check=True)
                detail = json.loads(process.stdout)
            emit(mode=mode, stage=stage, total_ms=ms(started), budget_seconds=budget, **detail)
        emit(mode=mode, before=before, after=cgroup())


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', nargs='?', choices=('cli', 'actor'))
    parser.add_argument('--assets', type=Path, default=Path('/custom_files'))
    parser.add_argument('--batch', nargs='+')
    args = parser.parse_args()
    if args.batch:
        batch(args.batch[0], args.batch[1:])
    elif args.mode:
        run(args.assets, args.mode)
    else:
        parser.error("choose cli or actor")
