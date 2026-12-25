"""검토된 TAGO 응답을 날짜·탑승 지점이 고정된 직통 인덱스로 변환한다."""
import argparse
from datetime import datetime, timedelta
import hashlib
import json
from pathlib import Path
import re
from zoneinfo import ZoneInfo

from compare.check_otp_pilot_inputs import check
from direct_index import write_index

SEOUL = ZoneInfo('Asia/Seoul')
MIN_RAIL_COVERAGE_PERCENT = 80
SOURCES = {
    'rail': ('15098552', 2, 'TRAIN', 'depplacename', 'arrplacename', 'trainno'),
    'express': ('15098522', 200, 'EXPRESS_BUS', 'depPlaceNm', 'arrPlaceNm', None),
    'intercity': ('15098541', 200, 'INTERCITY_BUS', 'depPlaceNm', 'arrPlaceNm', None),
    'air': ('15098526', 1100, 'DOMESTIC_FLIGHT', None, None, 'vihicleId'),
    'ship': ('15098523', 1000, 'PASSENGER_BOAT', 'depPlaceNm', 'arrPlaceNm', 'vihicleNm'),
}
SEARCH_OPERATIONS = {
    'rail': ('TrainInfo/GetStrtpntAlocFndTrainInfo', 'depPlaceId', 'arrPlaceId'),
    'express': ('ExpBusInfo/GetStrtpntAlocFndExpbusInfo', 'depTerminalId', 'arrTerminalId'),
    'intercity': ('SuburbsBusInfo/GetStrtpntAlocFndSuberbsBusInfo', 'depTerminalId', 'arrTerminalId'),
    'air': ('DmstcFlightNvgInfo/GetFlightOpratInfoList', 'depAirportId', 'arrAirportId'),
    'ship': ('DmstcShipNvgInfo/GetShipOpratInfoList', 'depNodeId', None),
}


class TagoError(ValueError):
    """원천 응답과 예외 본문을 노출하지 않고 수집·검증 실패를 구분한다."""

    def __init__(self, reason, message, row=None):
        super().__init__(message)
        self.reason = reason
        self.row = row


def check_intercity_terminals(row, origin, destination, requested, position):
    pair = {'origin': origin['id'], 'destination': destination['id']}
    if requested is not None and requested != pair:
        raise TagoError('terminal_pair_mismatch', 'TAGO requested boarding points differ', position)
    route = row.get('routeId')
    # 양 끝의 이름은 독립적으로 생략된다. 명시된 값은 조회 쌍으로 덮어쓰지 않는다.
    for prefix, side, stop in (('dep', 'origin', origin), ('arr', 'destination', destination)):
        names = (prefix + 'PlaceNm', prefix + 'TerminalNm', prefix + 'placenm', prefix + 'terminalnm')
        ids = (prefix + 'TerminalId', prefix + 'terminalid')
        if any(row[key] != stop['id'] for key in ids if key in row):
            raise TagoError(side + '_id_mismatch', 'TAGO boarding point ID differs', position)
        present = [row[key] for key in names if key in row]
        if any(name != stop['name'] for name in present):
            raise TagoError(side + '_name_mismatch', 'TAGO boarding point name differs', position)
        if not present and (requested != pair or not isinstance(route, str) or not route.strip()):
            raise TagoError(side + '_unconfirmed', 'TAGO boarding point lacks route evidence', position)


def as_time(value):
    text = str(value).ljust(14, '0') if re.fullmatch(r'[0-9]{12}', str(value)) else str(value)
    if not re.fullmatch(r'[0-9]{14}', text):
        raise ValueError('invalid TAGO timetable timestamp')
    # 고속버스는 다음 날 00:00 출발을 요청 운행일의 24:00으로 표기한다.
    midnight = text[8:] == '240000'
    encoded = text[:8] + '000000' if midnight else text
    parsed = datetime.strptime(encoded, '%Y%m%d%H%M%S').replace(tzinfo=SEOUL)
    return parsed + timedelta(days=1) if midnight else parsed


def service_times(row, day, position):
    stamp = row.get('depPlandTime', row.get('depplandtime'))
    try:
        departure = as_time(stamp)
        arrival = as_time(row.get('arrPlandTime', row.get('arrplandtime')))
    except (ValueError, OverflowError):
        raise TagoError('invalid_timestamp', 'invalid TAGO timetable timestamp', position) from None
    if str(stamp)[:8] != day or not departure < arrival:
        raise TagoError('invalid_service_time', 'TAGO row has an invalid service day or time order', position)
    return departure, arrival


def build(source, approval, *, allow_no_sailings=False, skip_invalid_rail_times=False):
    kind = approval['mode']
    item, route_type, service, dep_name, arr_name, number_key = SOURCES[kind]
    feed = approval['feed']
    day = approval['serviceDate']
    if not re.fullmatch(r'tago-' + kind + r'-[a-z0-9-]+', feed):
        raise ValueError('invalid TAGO feed id')
    evidence = approval['rights']
    raw = source.read_bytes()
    digest = hashlib.sha256(raw).hexdigest()
    if (evidence.get('evidence') != f'https://www.data.go.kr/data/{item}/openapi.do'
            or not evidence.get('attribution')
            or not check({feed: {'sha256': digest}}, {feed: evidence}, day, [])['qualified']):
        raise ValueError('missing TAGO rights or mismatched capture')
    snapshot = json.loads(raw)
    rows = snapshot['rows']
    if snapshot['date'] != day or not rows or int(snapshot['total']) != len(rows):
        raise ValueError('wrong day or incomplete TAGO response')
    captured = datetime.fromisoformat(approval['capturedAt'])
    valid_until = datetime.fromisoformat(approval['validUntil'])
    service_day = datetime.strptime(day, '%Y%m%d').date()
    if (captured.utcoffset() is None or valid_until.utcoffset() is None
            or not captured < valid_until <= captured + timedelta(days=1)
            or captured.astimezone(SEOUL).date() > service_day):
        raise ValueError('invalid TAGO capture validity')
    origin, destination = approval['origin'], approval['destination']
    if (origin['id'] == destination['id'] or not origin['name'] or not destination['name']
            or any(not -90 <= p['lat'] <= 90 or not -180 <= p['lng'] <= 180 for p in (origin, destination))):
        raise ValueError('invalid reviewed boarding points')
    stops = {p['id']: {'lat': p['lat'], 'lng': p['lng']} for p in (origin, destination)}
    names = {p['id']: p['name'] for p in (origin, destination)}
    services = {}
    rejected_rail_times = 0
    quarantine = kind == 'rail' and skip_invalid_rail_times
    for position, row in enumerate(rows, 1):
        try:
            if not isinstance(row, dict):
                raise TagoError('invalid_row', 'invalid TAGO row', position)
            if kind == 'intercity':
                check_intercity_terminals(row, origin, destination, snapshot.get('requestedTerminals'), position)
            else:
                if dep_name and row.get(dep_name, row.get('depTerminalNm')) != origin['name']:
                    raise TagoError('origin_name_mismatch', 'TAGO origin differs from reviewed boarding point', position)
                actual_destination = row.get(arr_name, row.get('arrTerminalNm'))
                if arr_name and actual_destination != destination['name']:
                    if kind == 'ship' and actual_destination:
                        continue  # 선박은 출발항으로 조회하므로 서로 다른 도착항이 섞인다.
                    raise TagoError('destination_name_mismatch', 'TAGO destination differs from reviewed boarding point', position)
            departure, arrival = service_times(row, day, position)
            if kind == 'rail' and arrival.date() > departure.date() + timedelta(days=1):
                raise ValueError('TAGO rail arrival is outside the departure or following day')
        except (AttributeError, ValueError):
            if not quarantine:
                raise
            rejected_rail_times += 1
            continue
        number = str(row[number_key]).strip() if number_key and row.get(number_key) else None
        start, end = int(departure.timestamp()), int(arrival.timestamp())
        # 일부 버스 응답은 편 식별자를 주지 않는다. 이 키는 시간표 레코드 구분에만 사용한다.
        variant = number or row.get('gradeNm')
        trip = f'{start}-{end}' + (f'-{variant}' if variant else '')
        service_type = 101 if kind == 'rail' and row.get('traingradename', '').startswith('KTX') else route_type
        record = dict(origin=origin['id'], destination=destination['id'], trip=trip,
                      route=f"{origin['id']}-{destination['id']}", type=service_type,
                      start=start, end=end, serviceNumber=number,
                      service='HIGH_SPEED_RAIL' if service_type == 101 else service)
        fare_field = {'rail': 'adultcharge', 'air': 'economyCharge'}.get(kind, 'charge')
        charge = str(row.get(fare_field, ''))
        if re.fullmatch(r'[1-9][0-9]*', charge):
            record['fare'] = dict(amount=int(charge), currency='KRW', source=evidence['attribution'],
                                  kind='TICKET_TABLE' if kind in {'air', 'ship'} else 'TICKET_OFFICIAL')
        if trip in services and services[trip] != record:
            raise TagoError('conflicting_service', 'conflicting duplicate TAGO service', position)
        services[trip] = record
    if rejected_rail_times:
        print(f'{feed} {day}: quarantined {rejected_rail_times}/{len(rows)} rail rows with invalid times or stations')
        if (len(rows) - rejected_rail_times) * 100 < len(rows) * MIN_RAIL_COVERAGE_PERCENT:
            raise ValueError('too many invalid TAGO rail rows to publish safely')
    if not services:
        if kind == 'ship' and allow_no_sailings:
            return None
        raise ValueError('no TAGO service for reviewed boarding points')
    return dict(feed=feed, sha256=digest, attribution=evidence['attribution'], serviceDate=service_day.isoformat(),
                zone=SEOUL.key, stops=stops, stopNames=names, basis='OFFICIAL_SCHEDULE',
                capturedAt=captured.isoformat(), validUntil=valid_until.isoformat(),
                services=[services[k] for k in sorted(services)])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for argument in ('response', 'approval', 'out'):
        parser.add_argument(argument, type=Path)
    args = parser.parse_args()
    index = build(args.response, json.loads(args.approval.read_text()))
    print(write_index(index, args.out), len(index['services']))
