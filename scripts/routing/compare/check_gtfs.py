"""대중교통 구간을 같은 GTFS의 원본 운행·정차·운행일과 교차 확인한다."""
import argparse
from collections import Counter, defaultdict
import csv
from datetime import datetime
import io
import json
from pathlib import Path
import re
from urllib.parse import unquote, urlsplit
import zipfile
from zoneinfo import ZoneInfo


MOTIS_TRIP = re.compile(r'^(\d{8})_\d{1,3}:\d{2}_(f\d{3})_(.+)$')
WEEKDAY = ('monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday', 'sunday')


def records(feed, filename):
    candidates = {filename + '.txt'}
    # Some operators publish the standard calendar columns with a CSV suffix.
    if filename in ('calendar', 'calendar_dates'):
        candidates.add(filename + '.csv')
    entries = [name for name in feed.namelist() if name in candidates]
    if len(entries) > 1:
        raise ValueError(f'ambiguous GTFS table: {filename}')
    if entries:
        with feed.open(entries[0]) as raw:
            yield from csv.DictReader(io.TextIOWrapper(raw, encoding='utf-8-sig', newline=''))


def gtfs_day(day):
    return datetime.strptime(day.replace('-', ''), '%Y%m%d').date()


def unpack(leg, engine, tags):
    if engine == 'motis':
        source_day, tag, trip = MOTIS_TRIP.fullmatch(leg['trip']).groups()
        prefix = tag + '_'
        source = tags[tag]
    else:
        source, trip = leg['trip'].split(':', 1)
        source_day = leg['serviceDate']
        prefix = source + ':'
    ids = [leg[key] for key in ('route', 'from', 'to')]
    if not all(value and value.startswith(prefix) for value in ids):
        raise ValueError('inconsistent feed IDs')
    return source, trip, gtfs_day(source_day), *(value[len(prefix):] for value in ids)


def active(service, day, weekly, exceptions):
    plain = day.strftime('%Y%m%d')
    change = exceptions.get((service, plain))
    if change is not None:
        return change == '1'
    row = weekly.get(service)
    return bool(row and row['start_date'] <= plain <= row['end_date'] and row[WEEKDAY[day.weekday()]] == '1')


def at_time(day, clock, zone):
    hour, minute, second = map(int, clock.split(':'))
    # GTFS는 DST 전환일의 운행일 시작을 현지 정오에서 12시간 뺀 절대 시각으로 정의한다.
    noon = datetime.fromisoformat(f'{day}T12:00:00').replace(tzinfo=zone)
    return noon.timestamp() + ((hour - 12) * 3600 + minute * 60 + second)


def check_feed(path, requested, timezone):
    wanted = {key[0] for _, key in requested}
    with zipfile.ZipFile(path) as source:
        trips = {row['trip_id']: row for row in records(source, 'trips') if row['trip_id'] in wanted}
        services = {row['service_id'] for row in trips.values()}
        times = defaultdict(list)
        for row in records(source, 'stop_times'):
            if row['trip_id'] in trips:
                times[row['trip_id']].append(row)
        weekly = {row['service_id']: row for row in records(source, 'calendar') if row['service_id'] in services}
        exceptions = {(row['service_id'], row['date']): row['exception_type']
                      for row in records(source, 'calendar_dates') if row['service_id'] in services}
        frequency = {row['trip_id'] for row in records(source, 'frequencies') if row['trip_id'] in wanted}
        agency_zones = {row['agency_timezone'] for row in records(source, 'agency')}
    zone = ZoneInfo(next(iter(agency_zones)) if len(agency_zones) == 1 else timezone)
    for leg, (trip, day, route, origin, destination) in requested:
        if trip not in trips or trips[trip]['route_id'] != route:
            yield 'trip_or_route_id_mismatch'
            continue
        if not active(trips[trip]['service_id'], day, weekly, exceptions):
            yield 'service_inactive'
            continue
        ordered = sorted(times[trip], key=lambda row: int(row['stop_sequence']))
        start = datetime.fromisoformat(leg['departure'].replace('Z', '+00:00')).timestamp()
        finish = datetime.fromisoformat(leg['arrival'].replace('Z', '+00:00')).timestamp()
        valid_pairs = [
            (a['departure_time'], b['arrival_time'])
            for i, a in enumerate(ordered)
            if a['stop_id'] == origin and (a.get('pickup_type') or '0') == '0'
            for b in ordered[i + 1:]
            if b['stop_id'] == destination and (b.get('drop_off_type') or '0') == '0'
        ]
        if not valid_pairs:
            yield 'stop_order_or_restriction'
        elif trip in frequency or not all(a and b for a, b in valid_pairs):
            yield 'unsupported_frequency_or_interpolation'
        else:
            timetable = [(at_time(day, a, zone), at_time(day, b, zone)) for a, b in valid_pairs]
            exact = (start, finish) in timetable
            if finish <= start and origin != destination:
                yield 'zero_or_negative_time_in_source' if exact else 'zero_or_negative_time_after_conversion'
            elif not exact and any(max(abs(a - start), abs(b - finish)) < 60 for a, b in timetable):
                yield 'time_mismatch_under_60_seconds'
            else:
                yield 'exact' if exact else 'time_mismatch'


def audit(result, source, timezone):
    manifest = json.loads((source / 'inputs.json').read_text())
    tags = manifest['motisFeedIds']
    config = json.loads((source / 'otp-2.8.1/build-config.json').read_text())
    paths = {entry['feedId']: source / 'inputs' / Path(unquote(urlsplit(entry['source']).path)).name
             for entry in config['transitFeeds']}
    by_feed = defaultdict(list)
    totals = Counter()
    for row in result['cases']:
        for journey in row.get('journeys', []):
            for leg in journey:
                if not leg['transit']:
                    continue
                try:
                    feed, *key = unpack(leg, result['engine'], tags)
                    if feed not in paths:
                        raise ValueError('unknown feed ID')
                    by_feed[feed].append((leg, key))
                except (ValueError, KeyError, TypeError, AttributeError):
                    totals['missing_boarding_identity'] += 1
    breakouts = {feed: dict(Counter(check_feed(paths[feed], requested, timezone))) for feed, requested in sorted(by_feed.items())}
    for counts in breakouts.values():
        totals.update(counts)
    return {'totals': dict(totals), 'feeds': breakouts}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('result', type=Path)
    parser.add_argument('--timezone', required=True)
    args = parser.parse_args()
    print(json.dumps(audit(json.loads(args.result.read_text()), args.source, args.timezone), ensure_ascii=False, indent=2))
