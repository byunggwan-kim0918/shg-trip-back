"""작은 시간표로 MOTIS의 분 단위 탐색과 원본 초 단위 연결을 재현한다."""
import argparse
from datetime import date, datetime
import json
from pathlib import Path
import subprocess
from types import SimpleNamespace
from zipfile import ZipFile
from zoneinfo import ZoneInfo

from check_gtfs import at_time, check_feed, unpack
from measure import run


DAY = date(2026, 12, 4)
ZONE = ZoneInfo('America/New_York')
FEED = 'f000'
STOP_TIMES = {
    'short': [('a', '08:00:05'), ('b', '08:00:45')],
    'too-tight': [('b', '08:02:10'), ('c', '08:04:00')],
    'safe': [('b', '08:03:15'), ('c', '08:05:00')],
    'last': [('a', '24:10:20'), ('b', '24:12:50')],
}
MIN_TRANSFER_SECONDS = 120


def write_fixture(work, port):
    feed = (work / 'seconds.zip').resolve()
    with ZipFile(feed, 'x') as archive:
        archive.writestr('agency.txt', 'agency_id,agency_name,agency_url,agency_timezone\na,Fixture,https://example.org,America/New_York\n')
        archive.writestr('stops.txt', 'stop_id,stop_name,stop_lat,stop_lon\na,A,40.7,-74.01\nb,B,40.71,-74.01\nc,C,40.72,-74.01\n')
        archive.writestr('routes.txt', 'route_id,agency_id,route_short_name,route_long_name,route_type\n'
                         'local,a,1,Fixture,3\n')
        archive.writestr('trips.txt', 'route_id,service_id,trip_id\n' + ''.join(f'local,extra,{trip}\n' for trip in STOP_TIMES))
        archive.writestr('calendar_dates.txt', 'service_id,date,exception_type\nextra,20261204,1\n')
        archive.writestr('transfers.txt', f'from_stop_id,to_stop_id,transfer_type,min_transfer_time\nb,b,2,{MIN_TRANSFER_SECONDS}\n')
        # 정류장 체류는 0초다. 서로 다른 역 사이의 운행시간은 양수여야 한다.
        archive.writestr('stop_times.txt', 'trip_id,arrival_time,departure_time,stop_id,stop_sequence\n'
                         + ''.join(f'{trip},{clock},{clock},{stop},{index * 10}\n'
                                   for trip, stops in STOP_TIMES.items() for index, (stop, clock) in enumerate(stops, 1)))
    config = {'server': {'host': '127.0.0.1', 'port': port, 'n_threads': 1}, 'timetable': {
        'first_day': '2026-12-03', 'num_days': 5, 'adjust_footpaths': False, 'link_stop_distance': 0,
        'default_transfer_time': 2, 'railviz': False, 'with_shapes': False,
        'datasets': {FEED: {'path': str(feed), 'extend_calendar': False}},
    }}
    (work / 'config.yml').write_text(json.dumps(config))
    return feed


def case(label, destination, clock, arrive_by=False):
    return {'id': label, 'from': {'stopId': FEED + '_a'}, 'to': {'stopId': FEED + '_' + destination},
            'departAt': clock, 'arriveBy': arrive_by, 'windowMinutes': 10}


def from_source(legs, query, feed):
    evidence = []
    for leg in legs:
        if not leg['transit']:
            if leg['from'] is None or leg['from'] != leg['to']:
                raise ValueError('unexpected walk between configured fixture stops')
            continue
        _, *key = unpack(leg, 'motis', {FEED: FEED})
        trip, service_day, _, origin, destination = key
        status = next(check_feed(feed, [(leg, key)], ZONE.key))
        stops = dict(STOP_TIMES[trip])
        evidence.append((at_time(service_day, stops[origin], ZONE), at_time(service_day, stops[destination], ZONE), status))
    instant = datetime.fromisoformat(query['departAt']).timestamp()
    return {
        'boardings': [row[2] for row in evidence],
        'meetsRequest': evidence[-1][1] <= instant if query['arriveBy'] else evidence[0][0] >= instant,
        'meetsMinimumTransfer': all(right[0] - left[1] >= MIN_TRANSFER_SECONDS
                                    for left, right in zip(evidence, evidence[1:])),
    }


def main(binary, work, port):
    work.mkdir(parents=True)
    feed = write_fixture(work, port)
    with (work / 'import.log').open('x') as log:
        subprocess.run([str(binary), 'import'], cwd=work, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=30)
    queries = [
        case('sub-minute', 'b', '2026-12-04T07:59:00-05:00'),
        case('tight-transfer', 'c', '2026-12-04T07:59:00-05:00'),
        case('arrive-deadline', 'b', '2026-12-04T08:00:20-05:00', True),
        case('depart-cutoff', 'b', '2026-12-04T08:00:20-05:00'),
        case('last-after-midnight', 'b', '2026-12-05T00:09:00-05:00'),
        case('after-last', 'b', '2026-12-05T00:11:00-05:00'),
        case('calendar-exception-only', 'b', '2026-12-06T07:59:00-05:00'),
    ]
    output = work / 'fixture.json'
    args = SimpleNamespace(engine='motis', data=work, port=port, output=output,
                           command=[str(binary), 'server'], startup_limit=15, query_limit=4)
    result = run(args, queries)
    try:
        for row, query in zip(result['cases'], queries):
            row['sourceChecks'] = [from_source(legs, query, feed) for legs in row.get('journeys', [])]
    finally:
        output.write_text(json.dumps(result, indent=2))
    if result.get('startupFailure'):
        raise RuntimeError(result['startupFailure'])
    for row in result['cases']:
        print(row['id'], row['status'], row['sourceChecks'])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('binary', type=Path)
    parser.add_argument('work', type=Path)
    parser.add_argument('--port', type=int, default=18090)
    args = parser.parse_args()
    main(args.binary.resolve(strict=True), args.work.resolve(), args.port)
