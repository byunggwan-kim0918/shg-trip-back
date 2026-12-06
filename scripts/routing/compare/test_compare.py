import unittest
from datetime import date, datetime, timezone
import fcntl
import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from zoneinfo import ZoneInfo

from anchored_arrival import candidate_arrivals, egress_seconds, latest_at_stop
from check_gtfs import active, at_time
from stage_data import manifest_entries, stage
from operating_cost import recorded_backend, recorded_otp_demand, shared_backend


class BackendCostTest(unittest.TestCase):
    def test_compute_and_storage_are_separate_from_demand(self):
        self.assertEqual(shared_backend(1000, otp_share=40 / 96)['starts'], 569)
        self.assertAlmostEqual(shared_backend(1000, otp_share=40 / 96)['total'], 7.64, places=2)
        self.assertGreater(shared_backend(1000, otp_share=40 / 96, regions=2)['total'], 10)
        self.assertEqual(shared_backend(1000, otp_share=0)['otp'], 0)
        self.assertAlmostEqual(shared_backend(1000, otp_share=40 / 96, provider=1, database=2, cache=3)['total'],
                               shared_backend(1000, otp_share=40 / 96)['total'] + 6)

    def test_replay_separates_cache_only_direct_and_transfer(self):
        def trip(identifier, providers, hits, route=None):
            return {'id': identifier, 'routes': {'providerCalls': providers, 'cacheHits': hits},
                    'steps': [{'route': route}]}

        def route(modes, basis):
            return {'provider': 'otp-test', 'status': 'FOUND', 'basis': basis,
                    'legs': [{'mode': mode} for mode in modes]}

        records = [
            trip('road', {'valhalla': 1}, {}),
            trip('lookup', {'otp-test': 1}, {}),
            trip('direct', {}, {'otp-test': 1}, route(['WALK', 'RAIL'], 'OFFICIAL_SCHEDULE')),
            trip('transfer', {'otp-test': 2}, {}, route(['RAIL', 'BUS'], 'GTFS_SCHEDULE')),
        ]
        with TemporaryDirectory() as folder:
            path = Path(folder) / 'eval.jsonl'
            path.write_text(''.join(json.dumps(r) + '\n' for r in records))
            counts = recorded_otp_demand([path])
            self.assertEqual(counts['otp_call_trips'], 2)
            self.assertEqual(counts['otp_cache_only_trips'], 1)
            self.assertEqual(counts['otp_direct_candidates'], 1)
            self.assertEqual(counts['official_only_otp_trips'], 1)
            self.assertEqual(counts['otp_complex_trips'], 1)
            self.assertEqual(counts['by_provider'], {'otp-test': {'trips': 2, 'calls': 3, 'cache_hits': 1}})
            self.assertEqual(recorded_backend(4, counts, edits=0, retry=0)['starts'], 2)
            self.assertEqual(recorded_backend(4, counts, edits=0, retry=0)['calls'], 3)
            with self.assertRaisesRegex(ValueError, 'duplicate replay ID'):
                recorded_otp_demand([path, path])


class SourceTimeTest(unittest.TestCase):
    def test_midnight_keeps_service_day_and_seconds(self):
        service = date(2026, 12, 4)
        zone = ZoneInfo('America/New_York')
        scheduled = datetime(2026, 12, 5, 0, 12, 50, tzinfo=zone)
        self.assertEqual(at_time(service, '24:12:50', zone), scheduled.timestamp())
        self.assertTrue(active('night', service, {}, {('night', '20261204'): '1'}))
        self.assertFalse(active('night', scheduled.date(), {}, {('night', '20261204'): '1'}))

    def test_dst_uses_local_noon_on_both_transition_days(self):
        zone = ZoneInfo('America/New_York')
        spring = datetime(2026, 3, 8, 5, 30, 17, tzinfo=timezone.utc)
        autumn = datetime(2026, 11, 1, 6, 30, 17, tzinfo=timezone.utc)
        self.assertEqual(at_time(date(2026, 3, 8), '01:30:17', zone), spring.timestamp())
        self.assertEqual(at_time(date(2026, 11, 1), '01:30:17', zone), autumn.timestamp())

    def test_calendar_removal_overrides_weekly_service(self):
        calendar = {'bus': {'start_date': '20261201', 'end_date': '20261231', 'friday': '1'}}
        self.assertTrue(active('bus', date(2026, 12, 4), calendar, {}))
        self.assertFalse(active('bus', date(2026, 12, 4), calendar, {('bus', '20261204'): '2'}))


class AnchoredArrivalTest(unittest.TestCase):
    def test_walking_seconds_round_up_and_cross_local_date(self):
        road = {'trip': {'status': 0, 'summary': {'time': 422.341}}}
        seconds = egress_seconds(road, 900)
        self.assertEqual(seconds, 423)
        self.assertIsNone(egress_seconds(road, 422))
        case = {'arriveBy': True, 'departAt': '2026-12-05T00:02:00+12:00'}
        self.assertEqual(latest_at_stop(case, seconds).isoformat(), '2026-12-04T23:54:57+12:00')

    def test_rejects_late_arrival_by_instant_and_wrong_station(self):
        limit = latest_at_stop({'arriveBy': True, 'departAt': '2026-12-05T00:02:00+12:00'}, 423)
        station = 'f000_terminal'

        def itinerary(at, stop):
            return {'endTime': at, 'legs': [{'mode': 'REGIONAL_RAIL', 'from': {'stopId': 'f000_city'},
                                            'to': {'stopId': stop}, 'scheduledStartTime': '2026-12-04T11:50:00Z',
                                            'scheduledEndTime': at, 'realTime': False, 'duration': 290}]}

        body = {'itineraries': [itinerary('2026-12-04T11:55:00Z', station),
                               itinerary('2026-12-04T11:54:50Z', 'f000_other_terminal'),
                               itinerary('2026-12-04T11:54:50Z', station)]}
        found = candidate_arrivals(body, station, limit, 423)
        self.assertEqual([row['destinationArrival'] for row in found], ['2026-12-04T12:01:53+00:00'])

    def test_departure_query_cannot_be_treated_as_arrival_deadline(self):
        with self.assertRaises(ValueError):
            latest_at_stop({'arriveBy': False, 'departAt': '2026-12-04T09:00:00+09:00'}, 60)


class PreparedDataTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        folder = Path(temporary.name)
        self.source = folder / 'source'
        self.source.mkdir()
        self.cache = folder / 'cache'
        self.manifest = folder / 'SHA256SUMS'
        (self.source / 'config.yml').write_bytes(b'valid')
        pinned = (hashlib.sha256(b'valid').hexdigest() + '  ./config.yml\n').encode()
        self.manifest.write_bytes(pinned)
        self.version = hashlib.sha256(pinned).hexdigest()

    def test_publishes_once_and_reuses_the_same_version(self):
        path, reused = stage(self.source, self.manifest, self.version, self.cache)
        self.assertFalse(reused)
        self.assertEqual((path / 'config.yml').read_bytes(), b'valid')
        (self.source / 'config.yml').unlink()
        self.assertEqual(stage(self.source, self.manifest, self.version, self.cache), (path, True))

    def test_bad_source_never_publishes_partial_version(self):
        old, _ = stage(self.source, self.manifest, self.version, self.cache)
        updated = self.cache.parent / 'updated-sha256'
        pinned = (hashlib.sha256(b'new data').hexdigest() + '  ./config.yml\n').encode()
        updated.write_bytes(pinned)
        new_version = hashlib.sha256(pinned).hexdigest()
        (self.source / 'config.yml').write_bytes(b'different')
        with self.assertRaisesRegex(ValueError, 'data digest mismatch'):
            stage(self.source, updated, new_version, self.cache)
        self.assertFalse((self.cache / new_version).exists())
        self.assertEqual(stage(self.source, self.manifest, self.version, self.cache), (old, True))

    def test_refuses_to_reuse_modified_local_artifact(self):
        path, _ = stage(self.source, self.manifest, self.version, self.cache)
        (path / 'config.yml').write_bytes(b'different')
        with self.assertRaisesRegex(ValueError, 'existing snapshot was modified'):
            stage(self.source, self.manifest, self.version, self.cache)

    def test_same_version_lock_blocks_overlapping_staging(self):
        self.cache.mkdir()
        with (self.cache / (self.version + '.lock')).open('wb') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaises(BlockingIOError):
                stage(self.source, self.manifest, self.version, self.cache)

    def test_road_manifest_pins_support_assets_as_well_as_tiles(self):
        names = ['valhalla.json', 'valhalla_tiles.tar', 'admins.sqlite', 'timezones.sqlite']
        manifest = ''.join('a' * 64 + '  ' + name + '\n' for name in names).encode()
        self.assertEqual(len(manifest_entries(manifest, road=True)), 4)
        with self.assertRaisesRegex(ValueError, 'incomplete road manifest'):
            manifest_entries(manifest.splitlines()[0], road=True)

    def test_rejects_paths_outside_data_directory(self):
        with self.assertRaisesRegex(ValueError, 'invalid data manifest entry'):
            manifest_entries(('a' * 64 + '  ../config.yml\n').encode())


if __name__ == '__main__':
    unittest.main()
