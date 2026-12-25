import json
import hashlib
from io import BytesIO
from datetime import date, datetime, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch
from zipfile import ZipFile
from zoneinfo import ZoneInfo

from publish_direct import (approved_catalog, boarding_places, collect_gtfs_sources, compile_scope, direct_rows,
                            gtfs_catalog_expired, gtfs_source_key, publish, reviewed_stop_locations, withdraw_expired_gtfs)


class DirectPublishTest(TestCase):
    def test_expiry_uses_the_operator_service_day_and_leaves_mixed_scopes_to_compile(self):
        now = datetime(2026, 12, 8, 0, 23, tzinfo=ZoneInfo('Asia/Seoul'))
        manifest = {'official': True, 'license': 'CC0', 'serviceFrom': '20261201', 'serviceTo': '20261207'}
        feed = {'manifest': manifest, 'rights': {'license': 'CC0'}, 'zone': 'Asia/Tokyo'}
        self.assertTrue(gtfs_catalog_expired({'gtfs': [feed]}, now))
        self.assertFalse(gtfs_catalog_expired({'gtfs': [dict(feed, zone='America/Los_Angeles')]}, now))
        self.assertFalse(gtfs_catalog_expired({'gtfs': [feed], 'tago': [{}]}, now))
        self.assertFalse(gtfs_catalog_expired({'gtfs': [dict(feed, manifest=dict(manifest, serviceTo='20261209'))]}, now))

    def test_expired_gtfs_keeps_overnight_service_then_clears_only_the_pointer(self):
        now = datetime(2026, 12, 8, 0, 23, tzinfo=ZoneInfo('Asia/Tokyo'))
        state = {'schema': 1, 'digest': 'a' * 64, 'paused': False}
        with TemporaryDirectory() as tmp, patch('publish_direct.aws') as aws, \
                patch('publish_direct.verified_bundle') as verified:
            work = Path(tmp)
            current = {'ETag': '"active"'}
            verified.return_value = json.dumps([{'services': [{'start': int(now.timestamp() + 1800)}]}]).encode()
            withdraw_expired_gtfs('private', 'jp-reviewed', work, current, state, now)
            aws.assert_not_called()

            withdraw_expired_gtfs('private', 'jp-reviewed', work, current, state, now + timedelta(hours=1))
            args = aws.call_args.args
            self.assertIn('routing/direct/jp-reviewed/current.json', args)
            self.assertIn('"active"', args)
            self.assertEqual({'schema': 1, 'digest': None, 'paused': False},
                             json.loads(Path(args[args.index('--body') + 1]).read_text()))
            self.assertEqual(1, aws.call_count)

    def test_draft_catalog_is_rejected_before_any_source_is_loaded(self):
        approved = {'schema': 1, 'scope': 'kr-tago-land'}
        self.assertEqual(approved_catalog(approved, 'kr-tago-land'), approved)
        draft = {'schema': 1, 'scope': 'jp-kanto-official', 'productionApproved': False}
        with self.assertRaisesRegex(ValueError, 'unapproved scope'):
            approved_catalog(draft, 'jp-kanto-official')
        with self.assertRaisesRegex(ValueError, 'unapproved scope'):
            approved_catalog(approved, 'jp-kanto-official')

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

    def test_intercity_checks_each_terminal_and_requires_proof_for_missing_names(self):
        now = datetime(2026, 12, 10, 6, tzinfo=ZoneInfo('Asia/Seoul'))
        spec = {'mode': 'intercity', 'feed': 'tago-intercity-tested', 'days': 1,
                'origin': {'id': 'A', 'name': '서울남부', 'lat': 37.484, 'lng': 127.014},
                'destination': {'id': 'B', 'name': '태안', 'lat': 36.749, 'lng': 126.301},
                'rights': {'evidence': 'https://www.data.go.kr/data/15098541/openapi.do',
                           'attribution': 'TAGO', 'license': 'portal',
                           'uses': ['fetch', 'store', 'derive', 'serve']}}
        row = {'depPlandTime': '20261210115000', 'arrPlandTime': '20261210143100', 'routeId': 'NAI0'}
        pair = {'origin': 'A', 'destination': 'B'}

        def compile_capture(directory, schedule, requested):
            capture = {'date': '20261210', 'total': 1, 'rows': [schedule], 'requestedTerminals': requested}
            result = compile_scope({'tago': [spec]}, Path(directory), now, None, lambda *_: capture)
            return json.loads(result.read_bytes())[0]['services']

        with TemporaryDirectory() as tmp:
            service, = compile_capture(tmp, row, pair)
            self.assertEqual((service['origin'], service['destination']), ('A', 'B'))
            for names in ({'arrPlaceNm': '태안'}, {'depPlaceNm': '서울남부'},
                          {'depTerminalNm': '서울남부'}, {'arrTerminalNm': '태안'},
                          {'depPlaceNm': '서울남부', 'arrPlaceNm': '태안'}):
                with self.subTest(names=names):
                    self.assertEqual([service], compile_capture(tmp, dict(row, **names), pair))
            partial = dict(row, arrPlaceNm='태안')
            for schedule, requested in [(row, None), (row, {'origin': 'B', 'destination': 'A'}),
                                        (dict(row, routeId=''), pair), (dict(row, depPlaceNm='다른 터미널'), pair),
                                        (dict(row, arrPlaceNm='다른 터미널'), pair),
                                        (partial, None), (partial, {'origin': 'B', 'destination': 'A'}),
                                        (dict(partial, routeId='   '), pair), (dict(partial, routeId=None), pair),
                                        (dict(partial, depPlaceNm=None), pair), (dict(partial, depPlaceNm=''), pair),
                                        (dict(partial, arrTerminalNm='다른 터미널'), pair),
                                        (dict(partial, depterminalnm='다른 터미널'), pair),
                                        (dict(partial, depTerminalId='B'), pair),
                                        (dict(partial, arrTerminalId='A'), pair)]:
                with self.subTest(schedule=schedule, requested=requested), self.assertRaisesRegex(ValueError, 'boarding'):
                    compile_capture(tmp, schedule, requested)
            with self.assertRaisesRegex(ValueError, 'invalid service day'):
                compile_capture(tmp, dict(row, depPlandTime='20261209115000'), pair)
            with self.assertRaisesRegex(ValueError, 'time order'):
                compile_capture(tmp, dict(partial, arrPlandTime='20261210100000'), pair)

    def test_intercity_response_retains_direction_times_fares_and_does_not_relax_express(self):
        now = datetime(2026, 12, 25, 6, tzinfo=ZoneInfo('Asia/Seoul'))
        a = {'id': 'A', 'name': '터미널 A', 'lat': 37.4, 'lng': 127.0}
        b = {'id': 'B', 'name': '터미널 B', 'lat': 36.7, 'lng': 126.3}
        spec = {'mode': 'intercity', 'feed': 'tago-intercity-test', 'days': 1, 'origin': a, 'destination': b,
                'rights': {'evidence': 'https://www.data.go.kr/data/15098541/openapi.do', 'attribution': 'TAGO',
                           'license': 'portal', 'uses': ['fetch', 'store', 'derive', 'serve']}}
        reverse = dict(spec, feed='tago-intercity-test-return', origin=b, destination=a)

        def fetch(kind, origin, destination, day):
            names = {'arrPlaceNm': b['name']} if origin == 'A' else {'depPlaceNm': b['name']}
            row = dict(names, routeId='route', depPlandTime=day + '115000', arrPlandTime=day + '143100', charge=11000)
            payload = {'header': {'resultCode': '00'}, 'body': {'totalCount': 1, 'items': {'item': row}}}
            with patch('publish_direct.urlopen', return_value=BytesIO(json.dumps({'response': payload}).encode())):
                return direct_rows(kind, origin, destination, day, 'test')

        with TemporaryDirectory() as tmp:
            bundle = compile_scope({'tago': [spec, reverse]}, Path(tmp), now, None, fetch)
            services = [edition['services'][0] for edition in json.loads(bundle.read_bytes())]
            self.assertEqual([(s['origin'], s['destination']) for s in services], [('A', 'B'), ('B', 'A')])
            for service in services:
                self.assertEqual(service['end'] - service['start'], 161 * 60)
                self.assertEqual(service['fare']['amount'], 11000)
                self.assertEqual(service['service'], 'INTERCITY_BUS')
            express = dict(spec, mode='express', feed='tago-express-test',
                           rights=dict(spec['rights'], evidence='https://www.data.go.kr/data/15098522/openapi.do'))
            with self.assertRaisesRegex(ValueError, 'boarding'):
                compile_scope({'tago': [express]}, Path(tmp), now, None, fetch)
            with self.assertRaisesRegex(ValueError, 'no TAGO departures'):
                compile_scope({'tago': [spec]}, Path(tmp), now, None, lambda *_: {'rows': []})

    def test_rail_rows_with_unordered_times_do_not_discard_valid_services(self):
        now = datetime(2026, 12, 8, 10, tzinfo=ZoneInfo('Asia/Seoul'))
        spec = {
            'mode': 'rail', 'feed': 'tago-rail-reviewed', 'days': 1,
            'origin': {'id': 'A', 'name': '서울', 'lat': 37.55, 'lng': 126.97},
            'destination': {'id': 'B', 'name': '부산', 'lat': 35.11, 'lng': 129.04},
            'rights': {'evidence': 'https://www.data.go.kr/data/15098552/openapi.do',
                       'attribution': 'TAGO', 'license': 'portal', 'uses': ['fetch', 'store', 'derive', 'serve']},
        }
        valid = {'depplacename': '서울', 'arrplacename': '부산', 'depplandtime': '202612081200',
                 'arrplandtime': '202612081430'}
        overnight = dict(valid, depplandtime='202612082350', arrplandtime='202612090210')
        midnight = dict(valid, depplandtime='202612082400', arrplandtime='202612090400')
        rows = [dict(valid, depplandtime=f'2026120811{i:02d}', trainno=str(i)) for i in range(12)]
        rows += [overnight, midnight, dict(valid, arrplandtime='202612081125'),
                 dict(valid, depplandtime='202612071200'), dict(valid, arrplandtime=None)]
        capture = {'date': '20261208', 'total': len(rows), 'rows': rows}
        with TemporaryDirectory() as tmp:
            path = compile_scope({'tago': [spec]}, Path(tmp), now, None, lambda *_: capture)
            edition, = json.loads(path.read_bytes())
            self.assertEqual(len(edition['services']), 14)
            self.assertEqual(edition['serviceDate'], '2026-12-08')
            for row, expected in ((overnight, '2026-12-09T02:10:00+09:00'),
                                  (midnight, '2026-12-09T04:00:00+09:00')):
                end = datetime.fromisoformat(expected).timestamp()
                self.assertTrue(any(service['end'] == end for service in edition['services']))

            for failed in (rows[-3:], []):
                broken = {'date': '20261208', 'total': len(failed), 'rows': failed}
                with self.assertRaisesRegex(ValueError, 'too many invalid|approved rail route has no departures'):
                    compile_scope({'tago': [spec]}, Path(tmp), now, None, lambda *_: broken)

    def test_train_class_loss_protects_the_live_pointer_before_any_writes(self):
        now = datetime.now(ZoneInfo('Asia/Seoul'))
        route = {'origin': 'A', 'destination': 'B', 'type': 101, 'start': int(now.timestamp()) + 1800}
        edition = {'feed': 'tago-rail-test', 'serviceDate': now.date().isoformat()}
        old = json.dumps([dict(edition, services=[route] * 10)]).encode()
        degraded = json.dumps([dict(edition, services=[dict(route, type=2)] * 10 + [route] * 2)]).encode()
        with TemporaryDirectory() as tmp, patch('publish_direct.download') as download, \
                patch('publish_direct.verified_bundle', return_value=old), patch('publish_direct.aws') as aws:
            work = Path(tmp)
            pointer = work / 'active.json'
            pointer.write_text(json.dumps({'digest': 'a' * 64, 'paused': False}))
            download.return_value = pointer
            artifact = work / ('b' * 64 + '.json')
            artifact.write_bytes(degraded)
            with self.assertRaisesRegex(ValueError, 'rail coverage fell below'):
                publish('bucket', 'kr-tago-rail', work, {'ETag': 'previous'}, artifact)
            aws.assert_not_called()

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

    def test_shared_port_capture_skips_unserved_destination_and_expired_gtfs(self):
        now = datetime(2026, 12, 7, 6, tzinfo=ZoneInfo('Asia/Seoul'))
        origin = {'id': 'mokpo', 'name': '목포', 'lat': 34.78, 'lng': 126.38}
        boarding = {'days': 1, 'mode': 'ship', 'origin': origin,
                    'rights': {'evidence': 'https://www.data.go.kr/data/15098523/openapi.do',
                               'attribution': 'TAGO', 'license': 'portal',
                               'uses': ['fetch', 'store', 'derive', 'serve']}}
        active = dict(boarding, feed='tago-ship-active',
                      destination={'id': 'active', 'name': '외달도', 'lat': 34.77, 'lng': 126.29})
        absent = dict(boarding, feed='tago-ship-absent',
                      destination={'id': 'absent', 'name': '미운항 섬', 'lat': 34.75, 'lng': 126.24})
        expired = {'feed': 'expired', 'days': 1, 'zone': 'Asia/Tokyo',
                   'manifest': {'official': True, 'license': 'CC BY 4.0',
                                'serviceFrom': '20261201', 'serviceTo': '20261206'},
                   'rights': {'license': 'CC BY 4.0', 'sha256': 'a' * 64}}
        row = {'depPlaceNm': '목포', 'arrPlaceNm': '외달도',
               'depPlandTime': 202612071100, 'arrPlandTime': 202612071230}
        with TemporaryDirectory() as tmp, patch('publish_direct.direct_rows') as load_tago, \
                patch('publish_direct.download') as load_gtfs:
            load_tago.return_value = {'date': '20261207', 'total': 1, 'rows': [row]}
            result = compile_scope({'gtfs': [expired], 'tago': [absent, active]}, Path(tmp), now, load_gtfs, load_tago)
            index, = json.loads(result.read_bytes())
            self.assertEqual(index['feed'], active['feed'])
            load_tago.assert_called_once_with('ship', 'mokpo', 'absent', '20261207')
            load_gtfs.assert_not_called()

            del row['arrPlaceNm']
            with self.assertRaisesRegex(ValueError, 'destination differs'):
                compile_scope({'tago': [absent, active]}, Path(tmp), now, load_gtfs, load_tago)

    def test_gtfs_loads_only_dates_in_the_reviewed_edition(self):
        now = datetime(2026, 12, 7, 6, tzinfo=ZoneInfo('Asia/Seoul'))
        manifest = {'official': True, 'license': 'CC BY 4.0',
                    'serviceFrom': '20261208', 'serviceTo': '20261208'}
        rights = {'license': 'CC BY 4.0', 'sha256': 'a' * 64}
        pairs = [['a', 'b']]
        feed = {'feed': 'reviewed', 'days': 3, 'zone': 'Asia/Tokyo',
                'manifest': manifest, 'rights': rights, 'pairs': pairs}
        edition = {'feed': 'reviewed', 'serviceDate': '2026-12-08', 'zone': 'Asia/Tokyo',
                   'stops': {'a': {}, 'b': {}}, 'services': [1]}
        with TemporaryDirectory() as tmp, patch('publish_direct.build_gtfs', return_value=edition) as build:
            source = Path(tmp) / 'source.zip'
            result = compile_scope({'gtfs': [feed]}, Path(tmp), now, lambda digest: source, None)
            build.assert_called_once_with(source, {'reviewed': manifest}, {'reviewed': rights},
                                          'reviewed', date(2026, 12, 8), pairs)
            self.assertEqual(json.loads(result.read_bytes()), [dict(edition, walkStops=[])])

    def test_collects_changed_public_gtfs_for_review_without_publishing(self):
        feed_buffer = BytesIO()
        with ZipFile(feed_buffer, 'w') as archive:
            for table in ('agency', 'routes', 'stops', 'trips', 'stop_times', 'calendar_dates'):
                archive.writestr(f'{table}.txt', 'fixture')
        data = feed_buffer.getvalue()
        digest = hashlib.sha256(data).hexdigest()
        old = 'a' * 64
        source = 'https://transit.example/feed.zip?rid=current'
        manifest = {'official': True, 'serviceFrom': '20261201', 'serviceTo': '20261203',
                    'license': 'CC BY 4.0', 'sha256': old}
        reviewed = {'feed': 'jp-feed', 'sourceUrl': source, 'zone': 'Asia/Tokyo',
                    'manifest': manifest, 'rights': {'license': 'CC BY 4.0', 'sha256': old}}
        with TemporaryDirectory() as tmp, patch('publish_direct.aws') as aws:
            output = Path(tmp) / 'candidate'
            collect_gtfs_sources({'scope': 'jp-feed', 'gtfs': [reviewed]}, output, lambda _: data)
            item = output / 'jp-feed.json'
            approval, = json.loads(item.read_text())
            self.assertEqual(approval['candidateSha256'], digest)
            self.assertEqual(approval['source'], 'https://transit.example/feed.zip')
            self.assertEqual(list(output.iterdir()), [item])
            self.assertFalse(approval['productionApproved'])
            aws.assert_not_called()

            unchanged = dict(reviewed, manifest=dict(manifest, sha256=digest),
                             rights=dict(reviewed['rights'], sha256=digest))
            collect_gtfs_sources({'scope': 'jp-feed', 'gtfs': [unchanged]},
                                 Path(tmp) / 'same', lambda _: data)
            self.assertFalse((Path(tmp) / 'same').exists())
            with self.assertRaisesRegex(ValueError, '1 GTFS source checks failed'):
                collect_gtfs_sources({'scope': 'jp-feed', 'gtfs': [
                    dict(reviewed, sourceUrl='http://transit.example/feed.zip'), reviewed,
                ]}, Path(tmp) / 'partial', lambda _: data)
            self.assertTrue((Path(tmp) / 'partial' / item.name).exists())

    def test_stop_location_requires_matching_gtfs_stop_and_public_evidence(self):
        raw = {'lat': 33.6622398, 'lng': 130.309634}
        reviewed = {'lat': 33.6622492, 'lng': 130.3141669}
        index = {'stops': {'A': raw}}
        correction = {'from': raw, 'to': reviewed, 'evidence': 'https://transit.example/boarding'}
        with self.assertRaisesRegex(ValueError, 'public HTTPS'):
            reviewed_stop_locations(index, {'A': dict(correction, evidence='http://transit.example/boarding')})
        self.assertEqual(index['stops']['A'], raw)
        reviewed_stop_locations(index, {'A': correction})
        self.assertEqual(index['stops']['A'], reviewed)
        with self.assertRaisesRegex(ValueError, 'differs from the reviewed source'):
            reviewed_stop_locations(index, {'A': correction})

    def test_gtfs_scope_storage_keeps_published_source_version_in_its_own_scope(self):
        digest = 'a' * 64
        self.assertEqual(gtfs_source_key('jp-provider', digest, 'shared'),
                         f'routing/direct/sources/{digest}.zip')
        self.assertEqual(gtfs_source_key('jp-provider', digest, 'scope'),
                         f'routing/direct/jp-provider/sources/{digest}.zip')
        with self.assertRaisesRegex(ValueError, 'invalid source digest'):
            gtfs_source_key('jp-provider', '../other/provider', 'scope')
        with self.assertRaisesRegex(ValueError, 'invalid GTFS source storage'):
            gtfs_source_key('jp-provider', digest, 'other-provider')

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

    def test_after_last_departure_refresh_retains_pointer_without_hiding_expiry(self):
        now = datetime(2026, 12, 7, 18, 23, tzinfo=ZoneInfo('Asia/Seoul'))
        timetable = {'validUntil': (now + timedelta(hours=1)).isoformat(),
                     'services': [{'start': int((now - timedelta(minutes=13)).timestamp())}]}
        with TemporaryDirectory() as tmp, patch('publish_direct.aws') as aws, \
                patch('publish_direct.download') as download, patch('publish_direct.datetime') as clock:
            clock.now.return_value = now
            clock.fromisoformat.side_effect = datetime.fromisoformat
            work = Path(tmp)
            pointer = work / 'before.json'
            artifact = work / (('b' * 64) + '.json')
            artifact.write_text(json.dumps([timetable]))
            previous = work / 'previous.json'
            previous.write_text(json.dumps([timetable]))
            digest = hashlib.sha256(previous.read_bytes()).hexdigest()
            pointer.write_text(json.dumps({'schema': 1, 'digest': digest, 'paused': False}))
            download.side_effect = lambda bucket, key, out, size: pointer if key.endswith('current.json') else previous
            current = {'ETag': '"active"'}
            publish('private', 'kr-tago-intercity', work, current, artifact)
            aws.assert_not_called()

            with self.assertRaisesRegex(ValueError, 'no usable future departures'):
                publish('private', 'kr-tago-intercity', work, current, artifact, resume=True)
            timetable['validUntil'] = now.isoformat()
            artifact.write_text(json.dumps([timetable]))
            with self.assertRaisesRegex(ValueError, 'no usable future departures'):
                publish('private', 'kr-tago-intercity', work, current, artifact)
            aws.assert_not_called()

    def test_afterhours_authoritative_refresh_withdraws_outdated_future_departure(self):
        now = datetime(2026, 12, 7, 18, 23, tzinfo=ZoneInfo('Asia/Seoul'))
        with TemporaryDirectory() as tmp, patch('publish_direct.aws') as aws, \
                patch('publish_direct.download') as download, patch('publish_direct.datetime') as clock:
            clock.now.return_value = now
            clock.fromisoformat.side_effect = datetime.fromisoformat
            work = Path(tmp)
            draft = work / (('b' * 64) + '.json')
            draft.write_text(json.dumps([{'services': [{'start': int(now.timestamp()) - 780}]}]))
            previous = work / 'previous.json'
            previous.write_text(json.dumps([{'services': [{'start': int(now.timestamp()) + 3600}]}]))
            pointer = work / 'before.json'
            digest = hashlib.sha256(previous.read_bytes()).hexdigest()
            pointer.write_text(json.dumps({'schema': 1, 'digest': digest, 'paused': False}))
            download.side_effect = lambda bucket, key, out, size: pointer if key.endswith('current.json') else previous

            publish('private', 'kr-tago-intercity', work, {'ETag': '"active"'}, draft)

            args = aws.call_args.args
            self.assertEqual(args[0], 'put-object')
            self.assertIn('"active"', args)
            self.assertEqual(json.loads(Path(args[args.index('--body') + 1]).read_text()),
                             {'schema': 1, 'digest': None, 'paused': False})
            self.assertEqual(aws.call_count, 1)
