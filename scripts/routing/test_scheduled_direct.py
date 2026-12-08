from datetime import datetime, timezone
from io import BytesIO
import json
from unittest import TestCase

from botocore.exceptions import ClientError

from scheduled_direct import publish_scopes, slot_key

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

    def test_failed_supplier_does_not_delay_other_publications(self):
        store = Ledger()
        completed = []
        def refresh(scope):
            if scope == SCOPES[0]:
                raise ValueError('source failure')
            completed.append(scope)
        self.assertEqual(publish_scopes(store, 'bucket', 'slot', SCOPES, refresh, lambda _: None), [SCOPES[0]])
        self.assertEqual(tuple(completed), SCOPES[1:])
