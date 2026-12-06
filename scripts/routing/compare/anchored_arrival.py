"""공식 접근점과 도로망 보행을 사용해 도착 마감 후보를 비교한다."""
import argparse
from datetime import datetime, timedelta
import json
import math
from pathlib import Path
import time

from measure import motis_request, normalize, request


def egress_seconds(road, limit):
    trip = road.get('trip') or {}
    seconds = (trip.get('summary') or {}).get('time')
    if trip.get('status') != 0 or not isinstance(seconds, (int, float)) or not math.isfinite(seconds):
        return None
    return math.ceil(seconds) if 0 < seconds <= limit else None


def latest_at_stop(case, seconds):
    deadline = datetime.fromisoformat(case['departAt'].replace('Z', '+00:00'))
    if case.get('arriveBy') is not True or deadline.tzinfo is None:
        raise ValueError('expected an offset-aware arrival deadline')
    return deadline - timedelta(seconds=seconds)


def candidate_arrivals(body, station_id, station_limit, walk_seconds):
    out = []
    for itinerary in body.get('itineraries', []):
        legs = [normalize(leg, 'motis') for leg in itinerary.get('legs', [])]
        if not legs or not legs[-1]['transit'] or legs[-1]['to'] != station_id or any(leg['realtime'] for leg in legs):
            continue
        at_stop = datetime.fromisoformat(itinerary['endTime'].replace('Z', '+00:00'))
        scheduled = datetime.fromisoformat(legs[-1]['arrival'].replace('Z', '+00:00'))
        if at_stop.tzinfo is None or at_stop != scheduled or at_stop > station_limit:
            continue
        out.append({'destinationArrival': (at_stop + timedelta(seconds=walk_seconds)).isoformat(),
                    'stationArrival': at_stop.isoformat(), 'legs': legs})
    return out


def probe(motis_port, valhalla_port, case, station, max_walk_seconds, timeout=4):
    # 정류장과 실제 목적지 사이의 보행을 먼저 재야 도착 제한이 역에서 끝나지 않는다.
    road = {'locations': [{'lat': p['lat'], 'lon': p['lng']} for p in (station, case['to'])],
            'costing': 'pedestrian', 'units': 'kilometers'}
    begin = time.monotonic()
    result = request(valhalla_port, '/route', timeout, road)
    walking_ms = round((time.monotonic() - begin) * 1000, 2)
    seconds = egress_seconds(result, max_walk_seconds)
    if seconds is None:
        return {'status': 'egress_unverified', 'walkingMs': walking_ms}
    station_limit = latest_at_stop(case, seconds)
    station_case = {**case, 'to': {'stopId': station['stopId']}, 'departAt': station_limit.isoformat()}
    remaining = timeout - (time.monotonic() - begin)
    if remaining <= 0:
        return {'status': 'timeout', 'walkingMs': walking_ms}
    found = motis_request(motis_port, station_case, remaining)
    rows = candidate_arrivals(found, station['stopId'], station_limit, seconds)
    return {'status': 'candidate' if rows else 'no_transit_result', 'stationDeadline': station_limit.isoformat(),
            'walkingSeconds': seconds, 'walkingMs': walking_ms, 'totalMs': round((time.monotonic() - begin) * 1000, 2),
            'distanceKm': result['trip']['summary']['length'], 'candidates': rows}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('request', type=Path, help='도착 질의(case)와 승인된 접근 정류장(station) JSON')
    parser.add_argument('--motis-port', type=int, required=True)
    parser.add_argument('--valhalla-port', type=int, required=True)
    parser.add_argument('--max-walk-seconds', type=int, required=True)
    args = parser.parse_args()
    source = json.loads(args.request.read_text())
    print(json.dumps(probe(args.motis_port, args.valhalla_port, source['case'], source['station'],
                           args.max_walk_seconds), indent=2, ensure_ascii=False))
