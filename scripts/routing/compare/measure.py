"""동일한 공개 장소의 경로 질의를 격리된 OTP와 MOTIS에 보내고 실패를 포함해 계측한다."""
import argparse
from datetime import datetime
import json
import math
import os
from pathlib import Path
import platform
import signal
import socket
import statistics
import sys
import subprocess
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import build_opener, HTTPRedirectHandler, ProxyHandler, Request


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


HTTP = build_opener(ProxyHandler({}), NoRedirect())
ROUTING = Path(__file__).resolve().parents[1]

# 실제 앱이 보내는 요청 필드와 결과 계약을 그대로 사용한다.
provider = ROUTING.parents[1] / ('src/main/java/com/shg/trip/shgtrip/domain/routing/provider/OtpRouteProvider.java')
OTP_QUERY = provider.read_text().split('String QUERY = """', 1)[1].split('"""', 1)[0]


def request(port, path, timeout, payload=None):
    data = None if payload is None else json.dumps(payload).encode()
    req = Request(f'http://127.0.0.1:{port}{path}', data, {'Content-Type': 'application/json'})
    with HTTP.open(req, timeout=timeout) as response:
        return json.load(response)


def otp_request(port, case, timeout):
    def location(point):
        return {'location': {'coordinate': {'latitude': point['lat'], 'longitude': point['lng']}}}

    query = OTP_QUERY.replace('earliestDeparture:', 'latestArrival:') if case.get('arriveBy') else OTP_QUERY
    variables = {'origin': location(case['from']), 'destination': location(case['to']),
                 'dt': case['departAt'], 'window': 'PT' + str(case['windowMinutes']) + 'M', 'first': 3}
    return request(port, '/otp/gtfs/v1', timeout, {'query': query, 'variables': variables})


def motis_request(port, case, timeout):
    def endpoint(point):
        return point.get('stopId') or f"{point['lat']},{point['lng']}"

    params = {
        'fromPlace': endpoint(case['from']), 'toPlace': endpoint(case['to']),
        'time': case['departAt'], 'arriveBy': str(case.get('arriveBy', False)).lower(),
        'timetableView': 'true', 'searchWindow': case['windowMinutes'] * 60,
        'numItineraries': 3, 'maxItineraries': 3, 'useRoutedTransfers': 'true',
    }
    return request(port, '/api/v6/plan?' + urlencode(params), timeout)


def normalize(leg, engine):
    if engine == 'otp':
        return {'trip': (leg.get('trip') or {}).get('gtfsId'), 'mode': leg['mode'],
                'route': (leg.get('route') or {}).get('gtfsId'), 'transit': leg['transitLeg'],
                'from': (leg['from'].get('stop') or {}).get('gtfsId'), 'to': (leg['to'].get('stop') or {}).get('gtfsId'),
                'departure': leg['start']['scheduledTime'], 'arrival': leg['end']['scheduledTime'],
                'serviceDate': leg.get('serviceDate'), 'realtime': leg['realTime'],
                'fareProducts': len(leg.get('fareProducts') or []), 'duration': leg['duration']}
    return {'trip': leg.get('tripId'), 'mode': leg['mode'], 'route': leg.get('routeId'),
            'transit': leg['mode'] not in {'WALK', 'BIKE', 'CAR'},
            'from': leg['from'].get('stopId'), 'to': leg['to'].get('stopId'),
            'departure': leg['scheduledStartTime'], 'arrival': leg['scheduledEndTime'],
            'realtime': leg['realTime'], 'duration': leg['duration']}


def evaluate(port, case, engine, timeout):
    start = time.monotonic()
    result = {'id': case['id']}
    try:
        if engine == 'otp':
            body = otp_request(port, case, timeout)
            plan = (body.get('data') or {}).get('planConnection')
            if body.get('errors') or plan is None:
                messages = [error['message'] for error in body.get('errors', [])]
                status = 'timeout' if any('TIMEOUT!' in message for message in messages) else 'api_error'
                result.update(status=status, errors=messages)
                return result
            result['routingErrors'] = [error['code'] for error in plan['routingErrors']]
            journeys = [edge['node']['legs'] for edge in plan['edges']]
        else:
            body = motis_request(port, case, timeout)
            journeys = [trip['legs'] for trip in body['itineraries']]
        normalized = [[normalize(leg, engine) for leg in journey] for journey in journeys]
        result['journeys'] = [journey for journey in normalized if any(leg['transit'] for leg in journey)]
        result['status'] = 'transit' if result['journeys'] else 'no_transit_result'
    except HTTPError as error:
        result.update(status='http_error', code=error.code)
    except (TimeoutError, URLError) as error:
        cause = error.reason if isinstance(error, URLError) else error
        result.update(status='timeout' if isinstance(cause, TimeoutError) else 'unavailable')
    except (KeyError, ValueError, TypeError):
        result.update(status='api_error')
    finally:
        result['ms'] = round((time.monotonic() - start) * 1000, 2)
    return result


def ready(port, engine):
    try:
        if engine == 'otp':
            body = request(port, '/otp/gtfs/v1', 1, {'query': '{ serviceTimeRange { start end } }'})
            return bool(body['data']['serviceTimeRange']['end'])
        request(port, '/api/v1/health', 1)
        return True
    except (KeyError, OSError, ValueError, TypeError):
        return False


def run(args, cases):
    result = {'cases': [], 'system': platform.platform(), 'engine': args.engine}
    with socket.socket() as listen_check:
        listen_check.settimeout(.2)
        if listen_check.connect_ex(('127.0.0.1', args.port)) == 0:
            return dict(result, startupFailure='port_in_use')
    start = time.monotonic()
    with args.output.with_suffix('.log').open('x') as log:
        proc = subprocess.Popen(args.command, cwd=args.data, stdout=log, stderr=subprocess.STDOUT)
        try:
            while not ready(args.port, args.engine):
                if proc.poll() is not None:
                    result['startupFailure'] = 'process_exit'
                    return result
                if time.monotonic() - start >= args.startup_limit:
                    result['startupFailure'] = 'deadline'
                    return result
                time.sleep(.1)
            result['readySeconds'] = round(time.monotonic() - start, 3)
            for case in cases:
                result['cases'].append(evaluate(args.port, case, args.engine, args.query_limit))
        finally:
            if proc.returncode is None:
                io = Path(f'/proc/{proc.pid}/io')
                try:
                    accounting = dict(line.split(':', 1) for line in io.read_text().splitlines())
                    result['diskReadBytes'] = int(accounting['read_bytes'])
                except (OSError, ValueError, KeyError):
                    pass
                # 측정 대상 프로세스의 누적 카운터만 회수한다.
                try:
                    proc.send_signal(signal.SIGKILL)
                except ProcessLookupError:
                    pass
                _, status, stats = os.wait4(proc.pid, 0)
                proc.returncode = os.waitstatus_to_exitcode(status)
                result['peakRssBytes'] = stats.ru_maxrss if platform.system() == 'Darwin' else stats.ru_maxrss * 1024
                result['pageFaults'] = {'minor': stats.ru_minflt, 'major': stats.ru_majflt}
                result['blockInputOperations'] = stats.ru_inblock
                result['cpuSeconds'] = round(stats.ru_utime + stats.ru_stime, 3)
    warm = sorted(row['ms'] for row in result['cases'][1:])
    if warm:
        result['warm'] = {'p50Ms': statistics.median(warm), 'p95Ms': warm[math.ceil(.95 * len(warm)) - 1],
                          'maxMs': warm[-1], 'over4s': sum(ms > 4000 for ms in warm)}
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('engine', choices=('otp', 'motis'))
    parser.add_argument('data', type=Path)
    parser.add_argument('cases', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--port', type=int, required=True)
    parser.add_argument('--startup-limit', type=int, default=240)
    parser.add_argument('--query-limit', type=int, default=15)
    if '--' not in sys.argv:
        parser.error('expected -- followed by the server command')
    split = sys.argv.index('--')
    args = parser.parse_args(sys.argv[1:split])
    args.command = sys.argv[split + 1:]
    cases = [json.loads(line) for line in args.cases.read_text().splitlines() if line.strip()]
    for case in cases:
        if datetime.fromisoformat(case['departAt']).tzinfo is None:
            parser.error('case times must include an offset')
    if not cases or not args.command or not 1 <= args.port <= 65535:
        parser.error('a server command, cases and a valid port are required')
    result = run(args, cases)
    with args.output.open('x') as output:
        json.dump(result, output, indent=2, ensure_ascii=False)
        output.write('\n')
    if result.get('startupFailure'):
        sys.exit(1)
