import io
import unittest
from datetime import date, datetime
import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from compare.check_gtfs import active, records
from direct_index import build as build_gtfs, bundle, write_index
from tago_direct_index import as_time, build


class DirectServiceCalendarTest(unittest.TestCase):
    def test_gtfs_keeps_operator_boarding_names(self):
        with TemporaryDirectory() as directory:
            source = Path(directory) / 'operator.zip'
            with ZipFile(source, 'w') as feed:
                feed.writestr('agency.txt', 'agency_timezone\nAsia/Tokyo\n')
                feed.writestr('calendar_dates.txt', 'service_id,date,exception_type\nweekday,20261207,1\n')
                feed.writestr('stops.txt', 'stop_id,stop_name,stop_lat,stop_lon\n'
                                         'station,広島駅,34.397,132.474\n'
                                         'downtown,紙屋町,34.394,132.458\n')
                feed.writestr('routes.txt', 'route_id,route_type\nline,3\n')
                feed.writestr('trips.txt', 'route_id,service_id,trip_id\nline,weekday,trip\n')
                feed.writestr('stop_times.txt', 'trip_id,stop_id,stop_sequence,arrival_time,departure_time\n'
                                              'trip,station,1,10:00:00,10:00:00\n'
                                              'trip,downtown,2,10:15:00,10:15:00\n')
            digest = hashlib.sha256(source.read_bytes()).hexdigest()
            manifest = {'sha256': digest, 'serviceFrom': '20261207', 'serviceTo': '20261207'}
            rights = {'sha256': digest, 'license': 'CC0', 'evidence': 'https://operator.example/dataset',
                      'attribution': 'operator', 'uses': ['fetch', 'store', 'derive', 'serve']}
            index = build_gtfs(source, {'test-feed': manifest}, {'test-feed': rights},
                               'test-feed', date(2026, 12, 7), [('station', 'downtown')])
            self.assertEqual({'station': '広島駅', 'downtown': '紙屋町'}, index['stopNames'])
            self.assertEqual(1, len(index['services']))

    def test_operator_csv_overrides_weekly_calendar(self):
        source = io.BytesIO()
        with ZipFile(source, 'w') as feed:
            feed.writestr('calendar.csv',
                          'service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date\n'
                          'weekday,1,1,1,1,1,0,0,20260101,20261231\n')
            feed.writestr('calendar_dates.csv',
                          'service_id,date,exception_type\nweekday,20261231,2\nholiday,20261231,1\n')
        with ZipFile(source) as feed:
            weekly = {row['service_id']: row for row in records(feed, 'calendar')}
            exceptions = {(row['service_id'], row['date']): row['exception_type']
                          for row in records(feed, 'calendar_dates')}
        self.assertTrue(active('weekday', date(2026, 12, 30), weekly, exceptions))
        self.assertFalse(active('weekday', date(2026, 12, 31), weekly, exceptions))
        self.assertTrue(active('holiday', date(2026, 12, 31), weekly, exceptions))
        self.assertFalse(active('weekday', date(2027, 1, 4), weekly, exceptions))

    def test_rejects_conflicting_calendar_table_names(self):
        source = io.BytesIO()
        with ZipFile(source, 'w') as feed:
            feed.writestr('calendar.txt', 'service_id\nweekday\n')
            feed.writestr('calendar.csv', 'service_id\nholiday\n')
        with ZipFile(source) as feed:
            with self.assertRaisesRegex(ValueError, 'ambiguous GTFS table'):
                list(records(feed, 'calendar'))


class DirectIndexBundleTest(unittest.TestCase):
    def test_tago_midnight_uses_next_calendar_day(self):
        self.assertEqual(datetime.fromisoformat('2026-12-08T00:00:00+09:00'), as_time(202612072400))
        with self.assertRaises(ValueError):
            as_time(202612072499)

    def test_bundle_is_reproducible_and_keeps_the_previous_edition(self):
        with TemporaryDirectory() as directory:
            out = Path(directory)
            first = write_index({'feed': 'jp-example', 'serviceDate': '2026-12-08', 'services': [1]}, out)
            second = write_index({'feed': 'jp-example', 'serviceDate': '2026-12-09', 'services': [2]}, out)
            joined = bundle([second, first], out)
            self.assertEqual(joined, bundle([first, second], out))
            self.assertEqual(['2026-12-08', '2026-12-09'],
                             [index['serviceDate'] for index in json.loads(joined.read_text())])
            self.assertTrue(first.exists())
            with self.assertRaisesRegex(ValueError, 'duplicate'):
                bundle([first, first], out)
            second.write_text('{}')
            with self.assertRaisesRegex(ValueError, 'digest'):
                bundle([second], out)

    def test_tago_uses_only_approved_date_and_exact_passenger_ports(self):
        with TemporaryDirectory() as directory:
            response = Path(directory) / 'official.json'
            approval = {
                'mode': 'ship', 'feed': 'tago-ship-test', 'serviceDate': '20261208',
                'capturedAt': '2026-12-07T07:00:00+09:00', 'validUntil': '2026-12-08T07:00:00+09:00',
                'origin': {'id': 'A', 'name': 'A-port', 'lat': 34.77, 'lng': 126.38},
                'destination': {'id': 'B', 'name': 'B-port', 'lat': 34.74, 'lng': 126.20},
                'rights': {'attribution': 'TAGO', 'license': 'portal',
                           'evidence': 'https://www.data.go.kr/data/15098523/openapi.do',
                           'uses': ['fetch', 'store', 'derive', 'serve']},
            }
            first = {'depPlaceNm': 'A-port', 'arrPlaceNm': 'B-port', 'depPlandTime': 202612080600,
                     'arrPlandTime': '20261208080000', 'vihicleNm': 'boat'}

            def snapshot(rows, total):
                response.write_text(json.dumps({'date': '20261208', 'total': total, 'rows': rows}))
                approval['rights']['sha256'] = hashlib.sha256(response.read_bytes()).hexdigest()

            snapshot([first, dict(first, arrPlaceNm='C-port')], 2)
            index = build(response, approval)
            self.assertEqual('OFFICIAL_SCHEDULE', index['basis'])
            self.assertEqual(['boat'], [s['serviceNumber'] for s in index['services']])
            self.assertNotIn('fare', index['services'][0])
            snapshot([first], 2)
            with self.assertRaisesRegex(ValueError, 'incomplete'):
                build(response, approval)
            snapshot([dict(first, depPlandTime=202612090600)], 1)
            with self.assertRaisesRegex(ValueError, 'service day'):
                build(response, approval)


if __name__ == '__main__':
    unittest.main()
