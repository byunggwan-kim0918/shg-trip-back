"""승인한 GTFS 한 판에서 지정한 운행일·승강장 쌍만 추출한다."""
import argparse
from collections import defaultdict
from datetime import date
import hashlib
import json
from pathlib import Path
from zipfile import ZipFile
from zoneinfo import ZoneInfo

from compare.check_gtfs import active, at_time, records
from compare.check_otp_pilot_inputs import check


def build(source, manifest, rights, feed, day, pairs):
    info = manifest[feed]
    stamp = day.strftime('%Y%m%d')
    # 적재 창이 원본 유효 기간보다 넓은 경우와 평일 대표 시각표를 확정편에서 제외한다.
    for start, end in [('feedStart', 'feedEnd'), ('serviceFrom', 'serviceTo'),
                       ('versionServiceFrom', 'versionServiceTo')]:
        if (info.get(start) and stamp < info[start]) or (info.get(end) and stamp > info[end]):
            raise ValueError('outside original service period')
    if info.get('representativeCalendar') or feed == 'kr-ktdb':
        raise ValueError('representative day is not a dated service')
    audit = check({feed: info}, rights, day.strftime('%Y%m%d'), [feed])
    if not audit['qualified'] or not rights[feed].get('attribution'):
        raise ValueError('missing timetable coverage or rights')
    digest = hashlib.sha256()
    with source.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b''):
            digest.update(chunk)
    if digest.hexdigest() != info['sha256']:
        raise ValueError('unapproved GTFS version')
    targets = defaultdict(set)
    for origin, destination in pairs:
        if not origin or not destination or origin == destination:
            raise ValueError('invalid stop pair')
        targets[origin].add(destination)
    wanted = set(targets).union(*targets.values())
    with ZipFile(source) as gtfs:
        for edition in records(gtfs, 'feed_info'):
            if ((edition.get('feed_start_date') and stamp < edition['feed_start_date'])
                    or (edition.get('feed_end_date') and stamp > edition['feed_end_date'])):
                raise ValueError('outside GTFS feed edition')
        zones = {r['agency_timezone'] for r in records(gtfs, 'agency')}
        if len(zones) != 1:
            raise ValueError('split feeds by agency timezone')
        zone = ZoneInfo(zones.pop())
        stops = {r['stop_id']: r for r in records(gtfs, 'stops') if r['stop_id'] in wanted}
        if stops.keys() != wanted:
            raise ValueError('unknown stop')
        routes = {r['route_id']: r for r in records(gtfs, 'routes')}
        weekly = {r['service_id']: r for r in records(gtfs, 'calendar')}
        exceptions = {(r['service_id'], r['date']): r['exception_type'] for r in records(gtfs, 'calendar_dates')}
        if not weekly and not exceptions:
            raise ValueError('missing GTFS service calendar')
        frequency = {r['trip_id'] for r in records(gtfs, 'frequencies')}
        trips = {r['trip_id']: r for r in records(gtfs, 'trips') if r['trip_id'] not in frequency
                 and active(r['service_id'], day, weekly, exceptions)}
        selected = defaultdict(list)
        for row in records(gtfs, 'stop_times'):
            if row['stop_id'] in wanted and row['trip_id'] in trips:
                selected[row['trip_id']].append(row)
    services = []
    for trip, rows in selected.items():
        route = routes[trips[trip]['route_id']]
        ordered = sorted(rows, key=lambda r: int(r['stop_sequence']))
        for i, a in enumerate(ordered):
            if (a.get('pickup_type') or '0') != '0' or not a['departure_time'] or a.get('timepoint') == '0':
                continue
            for b in ordered[i+1:]:
                if (b['stop_id'] not in targets.get(a['stop_id'], ()) or not b['arrival_time']
                        or int(a['stop_sequence']) >= int(b['stop_sequence']) or b.get('timepoint') == '0'
                        or (b.get('drop_off_type') or '0') != '0'):
                    continue
                start = int(at_time(day, a['departure_time'], zone))
                end = int(at_time(day, b['arrival_time'], zone))
                if end <= start:
                    continue
                access = [trips[trip].get('wheelchair_accessible'),
                          *(stops[r['stop_id']].get('wheelchair_boarding') for r in (a, b))]
                services.append(dict(origin=a['stop_id'], destination=b['stop_id'], trip=trip,
                                     route=route['route_id'], type=int(route['route_type']),
                                     start=start, end=end, accessible=False if '2' in access else
                                     True if all(value == '1' for value in access) else None))
    return dict(feed=feed, sha256=info['sha256'], attribution=rights[feed]['attribution'],
                serviceDate=day.isoformat(), zone=zone.key,
                stops={k: dict(lat=float(r['stop_lat']), lng=float(r['stop_lon'])) for k, r in stops.items()},
                services=services)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('source', 'manifest', 'rights', 'pairs', 'out'):
        parser.add_argument(name, type=Path)
    parser.add_argument('--feed', required=True)
    parser.add_argument('--day', type=date.fromisoformat, required=True)
    args = parser.parse_args()
    index = build(args.source, json.loads(args.manifest.read_text()), json.loads(args.rights.read_text()),
                  args.feed, args.day, json.loads(args.pairs.read_text()))
    data = json.dumps(index, separators=(',', ':'), sort_keys=True).encode()
    if not index['services'] or len(data) > 8 << 20:
        parser.error('empty or oversized direct index')
    args.out.mkdir(parents=True, exist_ok=True)
    path = args.out / (hashlib.sha256(data).hexdigest() + '.json')
    with path.open('xb') as out:
        out.write(data)
    print(path, len(index['services']))
