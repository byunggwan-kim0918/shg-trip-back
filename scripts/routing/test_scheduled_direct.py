from contextlib import redirect_stdout
from datetime import datetime, timezone
from io import BytesIO, StringIO
import json
from unittest import TestCase
from unittest.mock import patch
from urllib.error import HTTPError

from botocore.exceptions import ClientError

from scheduled_direct import publish_scopes, slot_key
from publish_direct import direct_rows
from tago_direct_index import check_intercity_terminals, TagoError

SCOPES = ('kr-tago-rail', 'kr-tago-express', 'kr-tago-intercity', 'jp-hiroshima-hiroden-bus')


class Ledger:
    def __init__(self):
        self.objects = {}

    def put_object(self, *, Bucket, Key, Body, IfNoneMatch=None, IfMatch=None):
        previous = self.objects.get(Key)
        if IfNoneMatch == '*' and previous or IfMatch is not None and previous[0] != IfMatch:
            raise ClientError({'Error': {'Code': 'PreconditionFailed'}}, 'PutObject')
        etag = 'running' if previous is None else 'done'
        self.objects[Key] = etag, Body
        return {'ETag': etag}

    def get_object(self, *, Bucket, Key):
        return {'Body': BytesIO(self.objects[Key][1])}


class ScheduledDirectTest(TestCase):
    def test_slot_is_canonical_and_old_or_unexpected_events_are_rejected(self):
        now = datetime(2026, 12, 8, 3, 26, tzinfo=timezone.utc)
        self.assertEqual(slot_key('2026-12-08T12:23:00+09:00', now), '20261208T0323Z')
        for rejected in ('2026-12-08T03:00:00Z', '2026-12-08T03:24:00Z', '2026-12-08T03:23:00'):
            with self.assertRaises(ValueError):
                slot_key(rejected, now)

    def test_canary_is_allowed_only_at_the_separate_declared_time(self):
        now = datetime(2026, 12, 8, 4, 30, tzinfo=timezone.utc)
        expected = '2026-12-08T13:25:00+09:00'
        self.assertEqual(slot_key('2026-12-08T04:25:00Z', now, expected), '20261208T0425Z')
        with self.assertRaises(ValueError):
            slot_key('2026-12-08T04:24:00Z', now, expected)
        now = datetime(2026, 12, 8, 3, 26, tzinfo=timezone.utc)
        with self.assertRaises(ValueError):
            slot_key('2026-12-08T03:24:00Z', now, '2026-12-08T12:24:00+09:00')

    def test_retries_only_failed_supplier_and_duplicate_does_not_reissue_calls(self):
        store = Ledger()
        calls = []
        def refresh(scope):
            calls.append(scope)
            if scope == SCOPES[0] and calls.count(scope) == 1:
                raise ValueError('source failure')
        self.assertEqual(publish_scopes(store, 'bucket', 'slot', SCOPES, refresh, lambda _: None), [])
        self.assertEqual(calls, [SCOPES[0], *SCOPES])
        self.assertEqual(publish_scopes(store, 'bucket', 'slot', SCOPES, calls.append), [])
        self.assertEqual(calls, [SCOPES[0], *SCOPES])
        self.assertTrue(all(json.loads(body)['state'] == 'complete' for _, body in store.objects.values()))
        self.assertTrue(all('failure' not in json.loads(body) for _, body in store.objects.values()))

    def test_intercity_failure_records_safe_reason_and_keeps_other_scopes_independent(self):
        store = Ledger()
        calls, delays = [], []
        slot = '20261225T0323Z'
        secret = 'sensitive-input'

        def refresh(scope):
            calls.append(scope)
            if scope == 'kr-tago-intercity':
                check_intercity_terminals({'arrPlaceNm': secret, 'routeId': 'route'},
                                          {'id': 'A', 'name': 'First'}, {'id': 'B', 'name': 'Last'},
                                          {'origin': 'A', 'destination': 'B'}, 3)
            return 'checked'

        log = StringIO()
        with redirect_stdout(log):
            for _ in range(2):
                failed = publish_scopes(store, 'bucket', slot, SCOPES, refresh, delays.append)
                self.assertEqual(failed, ['kr-tago-intercity'])
        self.assertEqual(delays, [4])
        self.assertEqual(calls, [*SCOPES[:3], SCOPES[2], SCOPES[3]])
        self.assertEqual(log.getvalue().count('reason=destination_name_mismatch'), 2)
        self.assertIn('slot=' + slot, log.getvalue())
        self.assertNotIn(secret, log.getvalue())
        for scope in SCOPES:
            _, body = store.objects[f'routing/direct/execution/{slot}/{scope}.json']
            self.assertNotIn(secret.encode(), body)
            record = json.loads(body)
            if scope == 'kr-tago-intercity':
                self.assertEqual(record['state'], 'failed')
                self.assertEqual(record['failure'], {'type': 'TagoError', 'attempt': 2,
                                                     'reason': 'destination_name_mismatch', 'row': 3})
            else:
                self.assertEqual(record, {'state': 'complete', 'outcome': 'checked'})

    def test_request_errors_are_classified_without_urls_payloads_or_credentials(self):
        private = 'sensitive-input'
        url = 'https://example.invalid/?serviceKey=' + private
        for error, reason in [(HTTPError(url, 503, private, {}, BytesIO()), 'http_error'),
                              (OSError(url), 'transport_error'), (ValueError(private), 'invalid_response')]:
            store, log = Ledger(), StringIO()
            with self.subTest(reason=reason), patch('publish_direct.urlopen', side_effect=error), redirect_stdout(log):
                def fetch(_):
                    direct_rows('intercity', 'A', 'B', '20261225', private)

                failed = publish_scopes(store, 'bucket', 'slot', ('bus',), fetch, lambda _: None)
                self.assertEqual(failed, ['bus'])
                self.assertIn('reason=' + reason, log.getvalue())
                self.assertNotIn(private, log.getvalue())
                self.assertNotIn(private.encode(), next(iter(store.objects.values()))[1])

    def test_source_error_and_incomplete_page_are_not_a_confirmed_empty_schedule(self):
        for result, body, reason in [('30', {}, 'source_rejected'), ('00', {}, 'invalid_response'),
                                     ('00', {'totalCount': 1, 'items': ''}, 'incomplete_pages')]:
            payload = json.dumps({'response': {'header': {'resultCode': result}, 'body': body}}).encode()
            with self.subTest(reason=reason), patch('publish_direct.urlopen', return_value=BytesIO(payload)):
                with self.assertRaises(TagoError) as raised:
                    direct_rows('intercity', 'A', 'B', '20261225', 'unused')
                self.assertEqual(raised.exception.reason, reason)

    def test_failed_supplier_does_not_delay_other_publications(self):
        store = Ledger()
        completed = []
        def refresh(scope):
            if scope == SCOPES[0]:
                raise ValueError('source failure')
            completed.append(scope)
        self.assertEqual(publish_scopes(store, 'bucket', 'slot', SCOPES, refresh, lambda _: None), [SCOPES[0]])
        self.assertEqual(tuple(completed), SCOPES[1:])
