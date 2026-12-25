"""Run the existing direct timetable publisher once per scheduled slot."""
import json
import os
import re
from pathlib import Path
import signal
import sys
import time
from datetime import datetime, timedelta, timezone

import publish_direct as publisher
from tago_direct_index import TagoError

UTC = timezone.utc
SLOT_MAX_AGE = timedelta(minutes=30)


def sdk_s3(client, *arguments):
    from botocore.exceptions import ClientError

    operation, *args = arguments
    flags = dict(zip(args[::2], args[1::2]))
    values = {'Bucket': flags['--bucket'], 'Key': flags['--key']}
    for flag, parameter in (('--if-match', 'IfMatch'), ('--if-none-match', 'IfNoneMatch'),
                            ('--content-type', 'ContentType')):
        if flag in flags:
            values[parameter] = flags[flag]
    try:
        if operation == 'head-object':
            return client.head_object(**values)
        if operation == 'get-object':
            get_matched(client, values, Path(args[-1]))
            return {}
        if operation != 'put-object':
            raise ValueError('unsupported S3 operation')
        with Path(flags['--body']).open('rb') as body:
            return client.put_object(**values, Body=body)
    except ClientError as error:
        raise ValueError(error.response['Error']['Code']) from None


def get_matched(client, values, target):
    from shutil import copyfileobj

    with client.get_object(**values)['Body'] as source, target.open('wb') as sink:
        copyfileobj(source, sink)


def slot_key(scheduled_time, now, canary_at=None):
    when = datetime.fromisoformat(scheduled_time.replace('Z', '+00:00'))
    if when.utcoffset() is None:
        raise ValueError('scheduled slot must contain a timezone')
    when = when.astimezone(UTC)
    if not timedelta(0) <= now - when <= SLOT_MAX_AGE:
        raise ValueError('outside scheduled start window')
    if canary_at:
        expected = datetime.fromisoformat(canary_at)
        minutes_after_slot = (when.hour * 60 + when.minute - (3 * 60 + 23)) % 360
        if expected != when or not 30 < minutes_after_slot < 330:
            raise ValueError('canary must match its declared time outside regular slots')
    elif when.minute != 23 or when.hour not in {3, 9, 15, 21} or when.second or when.microsecond:
        raise ValueError('unexpected scheduled slot')
    return when.strftime('%Y%m%dT%H%MZ')


def publish_scopes(client, bucket, slot, scopes, refresh, sleep=time.sleep):
    from botocore.exceptions import ClientError

    failures = []
    for scope in scopes:
        try:
            if not publish_scope(client, bucket, slot, scope, refresh, sleep):
                failures.append(scope)
        except (ClientError, KeyError, OSError, TypeError, ValueError) as error:
            print(f'{scope} publication failed: {type(error).__name__} slot={slot}', flush=True)
            failures.append(scope)
    return failures


def publish_scope(client, bucket, slot, scope, refresh, sleep):
    from botocore.exceptions import ClientError

    key = f'{publisher.ROOT}/execution/{slot}/{scope}.json'
    try:
        claim = client.put_object(Bucket=bucket, Key=key, Body=b'{"state":"running"}', IfNoneMatch='*')['ETag']
    except ClientError as error:
        if error.response['Error']['Code'] not in {'PreconditionFailed', '412'}:
            raise
        with client.get_object(Bucket=bucket, Key=key)['Body'] as data:
            state = json.load(data)['state']
        return state == 'complete'
    state = 'failed'
    outcome = None
    failure = None
    for attempt in range(2):
        try:
            outcome = refresh(scope)
            state = 'complete'
            break
        except (KeyError, OSError, TypeError, ValueError) as error:
            failure = {'type': type(error).__name__, 'attempt': attempt + 1}
            if isinstance(error, TagoError):
                failure['reason'] = error.reason
                if error.row is not None:
                    failure['row'] = error.row
            fields = ''.join(f' {name}={failure[name]}' for name in ('reason', 'row') if name in failure)
            print(f'{scope} refresh attempt {attempt + 1} failed: {type(error).__name__} slot={slot}{fields}', flush=True)
            if attempt == 0:
                sleep(4)
    record = {'state': state, 'outcome': outcome}
    if state == 'failed':
        record['failure'] = failure
    client.put_object(Bucket=bucket, Key=key, Body=json.dumps(record).encode(), IfMatch=claim)
    return state == 'complete'


def main():
    import boto3
    from botocore.config import Config

    signal.alarm(440)
    bucket = os.environ['BUCKET']
    scheduled_time, canary = sys.argv[1:]
    key = slot_key(scheduled_time, datetime.now(UTC), None if canary == '-' else canary)
    scopes = tuple(os.environ['SCOPES'].split(','))
    if len(set(scopes)) != len(scopes) or any(not re.fullmatch(r'[a-z0-9]+(?:-[a-z0-9]+)*', scope) for scope in scopes):
        raise ValueError('invalid configured supplier scopes')
    config = Config(connect_timeout=4, read_timeout=12, retries={'total_max_attempts': 2})
    client = boto3.client('s3', config=config)
    secrets = boto3.client('secretsmanager', config=config)
    publisher.aws = lambda *args: sdk_s3(client, *args)

    token = None

    def fetch_tago(kind, origin, destination, day):
        from botocore.exceptions import ClientError

        nonlocal token
        if token is None:
            try:
                token = secrets.get_secret_value(SecretId=os.environ['TAGO_SECRET_ARN'])['SecretString'].strip()
            except ClientError:
                raise ValueError('TAGO credential is unavailable') from None
            if not token:
                token = None
                raise ValueError('TAGO credential is unavailable')
        return publisher.direct_rows(kind, origin, destination, day, token)

    def refresh(scope):
        args = ['refresh', '--bucket', bucket, '--scope', scope]
        return publisher.main(args, fetch_tago=fetch_tago)

    if publish_scopes(client, bucket, key, scopes, refresh):
        raise SystemExit(1)


if __name__ == '__main__':
    main()
