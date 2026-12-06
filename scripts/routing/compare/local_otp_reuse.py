"""Measure fresh and reused OTP 2.8.1 queries using a prebuilt VBB graph."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import socket
import subprocess
import tempfile
import time
from zoneinfo import ZoneInfo

from check_gtfs import check_feed, unpack
from measure import evaluate, ready


def point(lat, lng):
    return {'lat': lat, 'lng': lng}


def case(name, first, last, arrive_by=False):
    return dict(id=name, departAt='2026-12-04T09:00:00+01:00', windowMinutes=60,
                arriveBy=arrive_by, **{'from': first, 'to': last})


def run(args):
    hauptbahnhof = point(52.5251, 13.3694)
    alexanderplatz = point(52.5217, 13.4125)
    zoo = point(52.5074, 13.3324)
    warschauer = point(52.5050, 13.4490)
    first = case('vbb-directed', hauptbahnhof, alexanderplatz)
    new_route = case('alexanderplatz-zoo', alexanderplatz, zoo)
    batch = (case('hauptbahnhof-warschauer', hauptbahnhof, warschauer),
             case('warschauer-zoo-arrival', warschauer, zoo, arrive_by=True))
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    with tempfile.TemporaryDirectory(prefix='phase6-otp-') as work:
        root = Path(work)
        for name in ('graph.obj', 'router-config.json'):
            (root / name).symlink_to((args.graph / name).resolve(strict=True))
        log = args.out / 'otp-server.log'
        started = time.monotonic()
        with log.open('w') as output:
            process = subprocess.Popen([
                'nice', '-n', '12', str(args.java), '-XX:ActiveProcessorCount=2', '-Xmx2800m',
                '-jar', str(args.jar), '--load', '--bindAddress', '127.0.0.1', '--port', str(port),
                str(root),
            ], stdout=output, stderr=output)
            try:
                while not ready(port, 'otp'):
                    if process.poll() is not None or time.monotonic() - started > 90:
                        raise RuntimeError(log.read_text()[-3000:])
                    time.sleep(.1)
                startup = time.monotonic() - started
                initial = evaluate(port, first, 'otp', 20)
                different = evaluate(port, new_route, 'otp', 20)
                repeated = evaluate(port, first, 'otp', 20)
                held = time.monotonic()
                with ThreadPoolExecutor(max_workers=2) as pool:
                    parallel = list(pool.map(lambda demand: evaluate(port, demand, 'otp', 20), batch))
                parallel_ms = round((time.monotonic() - held) * 1000, 2)
                resources = subprocess.check_output(
                    ['ps', '-o', 'rss=,time=', '-p', str(process.pid)], text=True).split()
            finally:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
    reports = [initial, different, repeated, *parallel]
    requested = []
    for row in reports:
        for journey in row.get('journeys', ()):
            for leg in journey:
                if leg['transit']:
                    feed, *key = unpack(leg, 'otp', {})
                    if feed != 'de-vbb':
                        raise ValueError(f'Unexpected feed: {feed}')
                    requested.append((leg, key))
    audit = Counter(check_feed(args.graph / 'de-vbb.gtfs.zip', requested, ZoneInfo('Europe/Berlin')))
    result = dict(ready_ms=round(startup * 1000, 2), concurrent_pair_ms=parallel_ms,
                  process_rss_kib=int(resources[0]), process_cpu_time=resources[1],
                  graph_bytes=(args.graph / 'graph.obj').stat().st_size,
                  repeat_equal=initial.get('journeys') == repeated.get('journeys'),
                  timetable=dict(audit), cases=reports)
    (args.out / 'otp.json').write_text(json.dumps(result, indent=2) + '\n')
    if not requested or sum(audit.values()) != audit['exact'] or any(row['status'] != 'transit' for row in reports):
        raise ValueError('One or more routes failed or differed from the static timetable')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for path in ('graph', 'java', 'jar', 'out'):
        parser.add_argument(path, type=Path)
    args = parser.parse_args()
    run(args)
