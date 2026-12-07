import json
from datetime import datetime, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch
from zoneinfo import ZoneInfo

from publish_direct import boarding_places, compile_scope, publish


class DirectPublishTest(TestCase):
    def test_reviewed_boarding_points_and_same_day_bus_limit(self):
        now = datetime(2026, 12, 7, 6, tzinfo=ZoneInfo('Asia/Seoul'))
        origin = {'id': 'A', 'name': '서울남부', 'lat': 37.484, 'lng': 127.014}
        destination = {'id': 'B', 'name': '태안', 'lat': 36.749, 'lng': 126.301}
        spec = {'mode': 'intercity', 'feed': 'tago-intercity-reviewed', 'origin': origin,
                'destination': destination, 'days': 1, 'walkEvidence': {'A': 'https://info.example/stop'},
                'rights': {'evidence': 'https://www.data.go.kr/data/15098541/openapi.do',
                           'attribution': 'TAGO', 'license': 'portal',
                           'uses': ['fetch', 'store', 'derive', 'serve']}}

        def timetable(kind, a, b, day):
            self.assertEqual((kind, a, b, day), ('intercity', 'A', 'B', '20261207'))
            return {'date': day, 'total': 1, 'rows': [
                {'depPlaceNm': '서울남부', 'arrPlaceNm': '태안',
                 'depPlandTime': 202612071150, 'arrPlandTime': 202612071431}]}

        with TemporaryDirectory() as tmp:
            path = compile_scope({'tago': [spec]}, Path(tmp), now, None, timetable)
            index, = json.loads(path.read_bytes())
            self.assertEqual(index['walkStops'], ['A'])
            self.assertEqual(index['serviceDate'], '2026-12-07')
            self.assertEqual(datetime.fromisoformat(index['validUntil']), now + timedelta(days=1))
            with self.assertRaisesRegex(ValueError, 'same-day'):
                compile_scope({'tago': [dict(spec, days=2)]}, Path(tmp), now, None, timetable)

    def test_boarding_places_require_reviewed_ids_in_the_approved_pair(self):
        index = {'stops': {'a': {}, 'b': {}}}
        binding = {'placeId': 18, 'evidence': 'https://transit.example/boarding/a'}
        self.assertEqual(boarding_places(index, {'boardingPlaces': {'a': binding}}), {'a': 18})
        with self.assertRaisesRegex(ValueError, 'approved stop pair'):
            boarding_places(index, {'boardingPlaces': {'c': binding}})
        with self.assertRaisesRegex(ValueError, 'unreviewed'):
            boarding_places(index, {'boardingPlaces': {'a': {'placeId': 18}}})
        with self.assertRaisesRegex(ValueError, 'multiple stops'):
            boarding_places(index, {'boardingPlaces': {'a': binding, 'b': binding}})

    def test_disable_is_conditional_and_has_no_asset_download(self):
        with TemporaryDirectory() as tmp, patch('publish_direct.aws') as aws:
            def put(*args):
                self.assertIn('--if-match', args)
                self.assertIn('"active"', args)
                self.assertEqual(json.loads(Path(args[args.index('--body') + 1]).read_text()),
                                 {'schema': 1, 'digest': None, 'paused': True})
                return {}

            aws.side_effect = put
            publish('private', 'kr-jp', Path(tmp), {'ETag': '"active"'})
            self.assertEqual(aws.call_count, 1)
            with self.assertRaisesRegex(ValueError, 'pointer is missing'):
                publish('private', 'kr-jp', Path(tmp), None)
