"""Stage a pinned official feed graph and measure its separate OTP task container."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import signal
import time

from aws_road_probe import counters, deadline, emit, read_json, stage, timed


URL = 'http://127.0.0.1:8080/otp/gtfs/v1'


def sample(query, arrive_by=False):
    variables = {
        'origin': {'location': {'coordinate': {'latitude': 52.5251, 'longitude': 13.3694}}},
        'destination': {'location': {'coordinate': {'latitude': 52.5217, 'longitude': 13.4125}}},
        'dt': '2026-12-04T09:00:00+01:00', 'window': 'PT30M', 'first': 3,
    }
    if arrive_by:
        query = query.replace('earliestDeparture:', 'latestArrival:')
    started = time.monotonic()
    server = read_json(URL, dict(query=query, variables=variables))
    if server.get('errors'):
        raise ValueError('OTP did not return a query result')
    journeys = []
    for edge in server['data']['planConnection']['edges']:
        legs = []
        for leg in edge['node']['legs']:
            if not leg['transitLeg']:
                continue
            legs.append(dict(trip=leg['trip']['gtfsId'], route=leg['route']['gtfsId'],
                             **{'from': leg['from']['stop']['gtfsId'], 'to': leg['to']['stop']['gtfsId']},
                             departure=leg['start']['scheduledTime'], arrival=leg['end']['scheduledTime'],
                             serviceDate=leg['serviceDate'], mode=leg['mode'], transit=True))
        if legs:
            journeys.append(legs)
    if not journeys:
        raise ValueError('official transit sample missing')
    emit('rail_route', arrive_by=arrive_by, ms=timed(started), journeys=journeys)
    return journeys


def main():
    started = time.monotonic()
    signal.signal(signal.SIGALRM, deadline)
    signal.alarm(115)
    folder = Path('/work')
    inputs = json.loads(os.environ['OTP_PILOT_INPUTS'])
    stage(folder, inputs, prefix='assets/otp', allowed=('graph.obj', 'router-config.json', 'otp.jar'))
    ready = time.monotonic()
    (folder / '.ready').touch()
    while True:
        try:
            state = read_json(URL, {'query': '{ serviceTimeRange { start end } }'})
            if state.get('data', {}).get('serviceTimeRange', {}).get('end'):
                break
        except OSError:
            pass
        if timed(ready) > 40_000:
            raise RuntimeError('qualified VBB graph did not become ready')
        time.sleep(.15)
    emit('otp_ready', ms=timed(ready))
    query = os.environ['OTP_PILOT_QUERY']
    first = sample(query)
    if sample(query) != first:
        raise ValueError('same timestamp changed on fixed static GTFS')
    start = time.monotonic()
    with ThreadPoolExecutor(max_workers=2) as pool:
        forward = pool.submit(sample, query)
        reverse = pool.submit(sample, query, True)
        forward.result(timeout=6)
        reverse.result(timeout=6)
    emit('otp_batch', parallel=2, ms=timed(start))
    status = folder / '.proc-status'
    emit('otp_resources', process=status.read_text().splitlines() if status.exists() else [], **counters(folder))
    meta = os.environ.get('ECS_CONTAINER_METADATA_URI_V4')
    if meta:
        by_container = read_json(meta + '/task/stats')
        emit('containers', stats=[dict(memory=raw.get('memory_stats', {}), cpu=raw.get('cpu_stats', {}).get('cpu_usage'),
                                       network=raw.get('networks')) for raw in by_container.values()])
    (folder / '.done').touch()
    emit('finished', wall_ms=timed(started), db_connections=0, valkey_connections=0, provider_calls=0)


if __name__ == '__main__':
    main()
