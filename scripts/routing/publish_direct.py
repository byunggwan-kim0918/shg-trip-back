"""Refresh reviewed timetables and publish a versioned S3 pointer."""
import argparse
from collections import Counter, defaultdict
from datetime import datetime, timedelta
import hashlib
from io import BytesIO
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, build_opener, urlopen
from zipfile import BadZipFile, ZipFile
from zoneinfo import ZoneInfo

from direct_index import build as build_gtfs, bundle, write_index
from tago_direct_index import build as build_tago, MIN_RAIL_COVERAGE_PERCENT, SEARCH_OPERATIONS, TagoError

SEOUL = ZoneInfo('Asia/Seoul')
ROOT = 'routing/direct'
INDEX_MAX = 8 << 20
GTFS_SOURCE_MAX = 64 << 20


def public_url(value):
    if not isinstance(value, str):
        raise ValueError('public HTTPS source required')
    url = urlsplit(value)
    if url.scheme != 'https' or not url.hostname or url.username or url.password or url.fragment:
        raise ValueError('public HTTPS source required')
    return url


class SameOriginRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if public_url(req.full_url).netloc != public_url(newurl).netloc:
            raise ValueError('GTFS source redirected outside the approved host')
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def public_gtfs(url):
    public_url(url)
    with build_opener(SameOriginRedirect()).open(url, timeout=12) as response:
        data = response.read(GTFS_SOURCE_MAX + 1)
    if not 0 < len(data) <= GTFS_SOURCE_MAX:
        raise ValueError('missing or oversized GTFS source')
    return data


def collect_gtfs_sources(review, output, fetch=public_gtfs):
    failures = 0
    candidates = []
    for feed in review.get('gtfs', []):
        if 'sourceUrl' not in feed:
            continue
        try:
            gtfs_period(feed)
            url = feed['sourceUrl']
            public_url(url)
            approved = feed['rights']['sha256']
            if not re.fullmatch(r'[a-f0-9]{64}', approved) or approved != feed['manifest'].get('sha256'):
                raise ValueError('invalid approved GTFS digest')
            data = fetch(url)
            digest = hashlib.sha256(data).hexdigest()
            if digest == approved:
                continue
            with ZipFile(BytesIO(data)) as archive:
                members = set(archive.namelist())
                expected = {'agency.txt', 'routes.txt', 'stops.txt', 'trips.txt', 'stop_times.txt'}
                if not expected <= members or not members & {'calendar.txt', 'calendar_dates.txt'}:
                    raise ValueError('incomplete GTFS source')
            candidates.append({
                'scope': review['scope'], 'feed': feed['feed'],
                'source': public_url(url)._replace(query='').geturl(), 'bytes': len(data),
                'candidateSha256': digest, 'approvedSha256': approved, 'productionApproved': False,
            })
        except (BadZipFile, OSError, ValueError, KeyError):
            failures += 1
    if candidates:
        output.mkdir(parents=True, exist_ok=True)
        (output / (review['scope'] + '.json')).write_text(
            json.dumps(candidates, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if failures:
        raise ValueError(f'{failures} GTFS source checks failed')


def aws(*args):
    call = subprocess.run(['aws', '--no-cli-pager', 's3api', *args, '--output', 'json'],
                          capture_output=True, text=True, timeout=25)
    if call.returncode:
        status = re.search(r'\(([A-Za-z0-9]+)\) when calling', call.stderr)
        raise ValueError(status[1] if status else 'S3 operation failed')
    return json.loads(call.stdout) if call.stdout.strip() else {}


def object_meta(bucket, key):
    try:
        return aws('head-object', '--bucket', bucket, '--key', key)
    except ValueError as error:
        if str(error) in {'404', 'NotFound', 'NoSuchKey'}:
            return None
        raise


def download(bucket, key, out, maximum):
    meta = object_meta(bucket, key)
    if not meta or not 0 < meta['ContentLength'] <= maximum:
        raise ValueError('missing or oversized input')
    aws('get-object', '--bucket', bucket, '--key', key, '--if-match', meta['ETag'], str(out))
    return out


def direct_rows(kind, a, b, day, token=None):
    if token is None:
        token = os.environ['TAGO_SERVICE_KEY']
    path, origin_arg, destination_arg = SEARCH_OPERATIONS[kind]
    values = {'depPlandTime': day, origin_arg: a}
    if destination_arg:
        values[destination_arg] = b
    rows = []
    for page in range(1, 5):
        params = urlencode(dict(values, serviceKey=token, pageNo=page, numOfRows=1000, _type='json'))
        try:
            with urlopen(f'https://apis.data.go.kr/1613000/{path}?{params}', timeout=8) as response:
                data = json.loads(response.read(2 << 20))['response']
            result = str(data['header']['resultCode'])
        except HTTPError as error:
            error.close()
            raise TagoError('http_error', 'TAGO HTTP request failed') from None
        except OSError:
            raise TagoError('transport_error', 'TAGO request failed') from None
        except (ValueError, KeyError, TypeError):
            raise TagoError('invalid_response', 'invalid TAGO response') from None
        if result not in {'0', '00'}:
            raise TagoError('source_rejected', 'TAGO rejected the request')
        try:
            body = data['body']
            total = int(body['totalCount'])
            items = body.get('items')
        except (KeyError, TypeError, ValueError, OverflowError):
            raise TagoError('invalid_response', 'invalid TAGO response body') from None
        page_rows = items.get('item', []) if isinstance(items, dict) else []
        if not isinstance(page_rows, (dict, list)):
            raise TagoError('invalid_response', 'invalid TAGO response items')
        rows.extend([page_rows] if isinstance(page_rows, dict) else page_rows)
        if len(rows) == total:
            capture = {'date': day, 'total': total, 'rows': rows}
            if kind == 'intercity':
                capture['requestedTerminals'] = {'origin': a, 'destination': b}
            return capture
        if not page_rows or len(rows) > total:
            break
    raise TagoError('incomplete_pages', 'incomplete TAGO pagination')


def dates(now, zone, days):
    if not 1 <= days <= 14:
        raise ValueError('invalid service day horizon')
    start = now.astimezone(zone).date()
    return [start + timedelta(days=offset) for offset in range(days)]


def reviewed_stop_locations(index, corrections):
    for stop, correction in corrections.items():
        if stop not in index['stops'] or index['stops'][stop] != correction.get('from'):
            raise ValueError('GTFS stop position differs from the reviewed source')
        target = correction['to']
        if (target.keys() != {'lat', 'lng'} or type(target['lat']) not in {int, float}
                or type(target['lng']) not in {int, float}
                or not -90 <= target['lat'] <= 90 or not -180 <= target['lng'] <= 180):
            raise ValueError('invalid reviewed GTFS stop position')
        public_url(correction.get('evidence'))
        index['stops'][stop] = target


def walk_stops(index, evidence):
    return sorted(stop for stop, url in evidence.items()
                  if stop in index['stops'] and isinstance(url, str) and url.startswith('https://'))


def boarding_places(index, spec):
    result = {}
    for stop, binding in spec.get('boardingPlaces', {}).items():
        if stop not in index['stops']:
            raise ValueError('boarding place is not in the approved stop pair')
        place_id = binding['placeId']
        evidence = binding.get('evidence')
        if (type(place_id) is not int or place_id <= 0 or not isinstance(evidence, str)
                or not evidence.startswith('https://')):
            raise ValueError('unreviewed boarding place')
        result[stop] = place_id
    if len(set(result.values())) != len(result):
        raise ValueError('boarding place resolves to multiple stops')
    return result


def approved_catalog(review, scope):
    if (review.get('schema') != 1 or review.get('scope') != scope
            or review.get('productionApproved', True) is not True):
        raise ValueError('unapproved scope catalog')
    return review


def gtfs_source_key(scope, digest, storage):
    if not re.fullmatch(r'[a-f0-9]{64}', digest):
        raise ValueError('invalid source digest')
    if storage == 'shared':
        return f'{ROOT}/sources/{digest}.zip'
    if storage == 'scope':
        return f'{ROOT}/{scope}/sources/{digest}.zip'
    raise ValueError('invalid GTFS source storage')


def gtfs_period(feed):
    manifest = feed['manifest']
    if not manifest.get('official') or manifest.get('license') != feed['rights'].get('license'):
        raise ValueError('unreviewed GTFS source edition')
    start, end = (manifest[key] for key in ('serviceFrom', 'serviceTo'))
    if not all(re.fullmatch(r'[0-9]{8}', stamp) for stamp in (start, end)):
        raise ValueError('invalid GTFS service period')
    start, end = (datetime.strptime(stamp, '%Y%m%d').date() for stamp in (start, end))
    if end < start:
        raise ValueError('invalid GTFS service period')
    return ZoneInfo(feed['zone']), start, end


def gtfs_catalog_expired(review, now):
    feeds = review.get('gtfs', [])
    return bool(feeds) and not review.get('tago') and all(
        end < now.astimezone(zone).date() for zone, _, end in map(gtfs_period, feeds))


def compile_scope(scope, work, now, load_gtfs, load_tago):
    editions = []
    for feed in scope.get('gtfs', []):
        feed_id = feed['feed']
        zone, start, end = gtfs_period(feed)
        valid_days = [day for day in dates(now, zone, feed['days']) if start <= day <= end]
        if not valid_days:
            continue
        source = load_gtfs(feed['rights']['sha256'])
        for day in valid_days:
            index = build_gtfs(source, {feed_id: feed['manifest']}, {feed_id: feed['rights']},
                               feed_id, day, feed['pairs'])
            if index['zone'] != feed['zone']:
                raise ValueError('GTFS agency timezone differs from the reviewed catalog')
            if index['services']:
                reviewed_stop_locations(index, feed.get('stopLocations', {}))
                index['walkStops'] = walk_stops(index, feed.get('walkEvidence', {}))
                places = boarding_places(index, feed)
                if places:
                    index['boardingPlaces'] = places
                editions.append(write_index(index, work))
    departure_captures = {}
    for spec in scope.get('tago', []):
        if spec['mode'] == 'intercity' and spec['days'] != 1:
            raise ValueError('TAGO intercity is a same-day source')
        for service_date in dates(now, SEOUL, spec['days']):
            day = service_date.strftime('%Y%m%d')
            mode, origin, destination = spec['mode'], spec['origin']['id'], spec['destination']['id']
            if SEARCH_OPERATIONS[mode][2] is None:
                key = (mode, origin, day)
                if key not in departure_captures:
                    departure_captures[key] = load_tago(mode, origin, destination, day)
                raw = departure_captures[key]
            else:
                raw = load_tago(mode, origin, destination, day)
            if not raw['rows']:
                if mode == 'rail':
                    raise ValueError(f'{spec["feed"]} {day}: approved rail route has no departures')
                continue
            capture = work / 'capture.json'
            data = json.dumps(raw, ensure_ascii=False, separators=(',', ':')).encode()
            capture.write_bytes(data)
            approval = dict(spec, serviceDate=day, capturedAt=now.isoformat(),
                            validUntil=(now + timedelta(days=1)).isoformat(),
                            rights=dict(spec['rights'], sha256=hashlib.sha256(data).hexdigest()))
            index = build_tago(capture, approval, allow_no_sailings=mode == 'ship', skip_invalid_rail_times=True)
            if index is None:
                continue
            index['walkStops'] = walk_stops(index, spec.get('walkEvidence', {}))
            places = boarding_places(index, spec)
            if places:
                index['boardingPlaces'] = places
            editions.append(write_index(index, work))
    if not editions and scope.get('tago') and not scope.get('gtfs'):
        raise TagoError('no_departures', 'no TAGO departures to publish')
    return bundle(editions, work)


def active_departures(data, now):
    index = json.loads(data)
    if not isinstance(index, list):
        raise ValueError('invalid index bundle')
    return (service['start'] for edition in index
            if not edition.get('validUntil') or datetime.fromisoformat(edition['validUntil']) > now
            for service in edition['services'])


def usable(data, now):
    return any(start > now.timestamp() for start in active_departures(data, now))


def verified_bundle(bucket, scope, work, digest):
    if not isinstance(digest, str) or not re.fullmatch(r'[a-f0-9]{64}', digest):
        raise ValueError('invalid bundle digest')
    path = download(bucket, f'{ROOT}/{scope}/bundles/{digest}.json', work / 'verify.json', INDEX_MAX)
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError('unexpected bundle digest')
    return data


def write_pointer(bucket, scope, work, current, digest, paused):
    pointer = work / 'current.json'
    pointer.write_text(json.dumps({'schema': 1, 'digest': digest, 'paused': paused}) + '\n')
    aws('put-object', '--bucket', bucket, '--key', f'{ROOT}/{scope}/current.json',
        '--if-match', current['ETag'], '--body', str(pointer), '--content-type', 'application/json')


def withdraw_expired_gtfs(bucket, scope, work, current, state, now):
    digest = state['digest']
    if digest is None or state['paused']:
        return
    if current is None:
        raise ValueError('approved scope pointer is missing')
    # 운행일이 끝나도 24시 이후 출발편은 남아 있을 수 있다.
    if not usable(verified_bundle(bucket, scope, work, digest), now):
        write_pointer(bucket, scope, work, current, None, False)


def rail_coverage(data):
    counts = defaultdict(Counter)
    for edition in json.loads(data):
        if not edition.get('feed', '').startswith('tago-rail-'):
            continue
        for service in edition['services']:
            key = (edition['feed'], service['origin'], service['destination'], service['type'])
            counts[key][edition['serviceDate']] += 1
    return counts


def check_rail_coverage(candidate, previous):
    dates_by_route = defaultdict(set)
    for key, counts in candidate.items():
        dates_by_route[key[:3]].update(counts)
    for key, daily_counts in rail_coverage(previous).items():
        feed, origin, destination, service_type = key
        for day in sorted(dates_by_route[key[:3]]):
            expected = daily_counts.get(day, min(daily_counts.values()))
            actual = candidate.get(key, {}).get(day, 0)
            if actual * 100 < expected * MIN_RAIL_COVERAGE_PERCENT:
                print(f'{feed} {day} {origin}-{destination} type={service_type}: {actual} below floor from {expected}')
                raise ValueError('rail coverage fell below the previous verified timetable')



def publish(bucket, scope, work, current, artifact=None, restore=None, resume=False):
    if current is None:
        raise ValueError('approved scope pointer is missing')
    key = f'{ROOT}/{scope}/current.json'
    digest = restore
    if artifact is not None:
        digest = artifact.stem
        active = download(bucket, key, work / 'active.json', 1024)
        state = json.loads(active.read_bytes())
        if state.get('paused') and not resume:
            raise ValueError('automatic refresh is paused')
        if state.get('digest') == digest and not state.get('paused'):
            return
        now = datetime.now(SEOUL)
        candidate = artifact.read_bytes()
        coverage = rail_coverage(candidate)
        if state.get('digest') and coverage:
            check_rail_coverage(coverage, verified_bundle(bucket, scope, work, state['digest']))
        last_start = max(active_departures(candidate, now), default=None)
        if last_start is None:
            raise ValueError('no usable future departures')
        if last_start <= now.timestamp():
            if resume:
                raise ValueError('no usable future departures')
            previous = state.get('digest')
            if previous is None or not usable(verified_bundle(bucket, scope, work, previous), now):
                print(f'{scope} refresh checked the source; no departures remain; retained the current pointer')
                return
            # The new source has no future service. Stop serving the outdated departures and keep refresh enabled.
            digest = None
            print(f'{scope} refresh checked the source; no departures remain; cleared outdated departures')
        else:
            payload = f'{ROOT}/{scope}/bundles/{digest}.json'
            try:
                aws('put-object', '--bucket', bucket, '--key', payload, '--if-none-match', '*',
                    '--body', str(artifact), '--content-type', 'application/json')
            except ValueError as error:
                if str(error) not in {'PreconditionFailed', '412'}:
                    raise
    if digest is not None:
        if not usable(verified_bundle(bucket, scope, work, digest), datetime.now(SEOUL)):
            raise ValueError('cannot restore an expired index bundle')
    write_pointer(bucket, scope, work, current, digest, artifact is None and digest is None)


def main(argv=None, fetch_tago=direct_rows):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=('refresh', 'resume', 'rollback', 'disable', 'collect'))
    parser.add_argument('--bucket', required=True)
    parser.add_argument('--scope', required=True)
    parser.add_argument('--digest')
    parser.add_argument('--candidate-dir', type=Path)
    args = parser.parse_args(argv)
    if not re.fullmatch(r'[a-z0-9]+(?:-[a-z0-9]+)*', args.scope):
        parser.error('invalid scope')
    if (args.command == 'rollback') != bool(args.digest) or (args.digest and
            not re.fullmatch(r'[a-f0-9]{64}', args.digest)):
        parser.error('rollback requires a known bundle digest')
    if (args.command == 'collect') != (args.candidate_dir is not None):
        parser.error('collect requires --candidate-dir')
    with TemporaryDirectory() as tmp:
        work = Path(tmp)
        if args.command == 'collect':
            config = download(args.bucket, f'{ROOT}/catalog/{args.scope}.json', work / 'catalog.json', 256 << 10)
            review = approved_catalog(json.loads(config.read_bytes()), args.scope)
            collect_gtfs_sources(review, args.candidate_dir)
            print(f'{args.scope} source collection checked')
            return
        current = object_meta(args.bucket, f'{ROOT}/{args.scope}/current.json')
        artifact = None
        if args.command in {'refresh', 'resume'}:
            before = download(args.bucket, f'{ROOT}/{args.scope}/current.json', work / 'before.json', 1024)
            state = json.loads(before.read_bytes())
            if args.command == 'refresh' and state.get('paused'):
                print(f'{args.scope} publication is paused')
                return 'paused'
            config = download(args.bucket, f'{ROOT}/catalog/{args.scope}.json', work / 'catalog.json', 256 << 10)
            review = approved_catalog(json.loads(config.read_bytes()), args.scope)
            now = datetime.now(SEOUL)
            if args.command == 'refresh' and gtfs_catalog_expired(review, now):
                withdraw_expired_gtfs(args.bucket, args.scope, work, current, state, now)
                print(f'{args.scope} refresh completed; approved GTFS service period expired')
                return 'source_expired'

            def load_gtfs(digest):
                key = gtfs_source_key(args.scope, digest, review.get('gtfsSourceStorage', 'shared'))
                return download(args.bucket, key, work / (digest + '.zip'), GTFS_SOURCE_MAX)

            def load_tago(kind, origin, destination, day):
                return fetch_tago(kind, origin, destination, day)

            artifact = compile_scope(review, work, now, load_gtfs, load_tago)
        publish(args.bucket, args.scope, work, current, artifact, args.digest, args.command == 'resume')
    print(f'{args.scope} {args.command} completed')
    return 'checked'


if __name__ == '__main__':
    main()
