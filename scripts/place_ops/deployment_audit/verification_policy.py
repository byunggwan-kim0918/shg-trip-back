"""Safety gates for the isolated deployment rehearsal."""
import time

SERVICE_SECONDS = 5.0
DIAGNOSTIC_SECONDS = 15.0

class GateError(RuntimeError):
    pass

class BudgetError(GateError):
    pass

class Budget:
    def __init__(self, seconds, *, estimate=0, cap=None, clock=time.monotonic):
        self.clock = clock
        self.expires = clock() + seconds
        if seconds <= 0 or (cap is not None and (cap <= 0 or not 0 <= estimate <= cap)):
            raise BudgetError('cost_or_time_budget')

    def remaining(self, requested=DIAGNOSTIC_SECONDS):
        seconds = self.expires - self.clock()
        if seconds < .1:
            raise BudgetError('execution_deadline')
        return min(requested, seconds)

def require(condition, reason):
    if not condition:
        raise GateError(reason)

def starting_schema(value):
    schema, failures = value
    require(schema is not None and 77 <= schema <= 94 and failures == 0, 'unsupported_restored_schema')

def pinned_schema(actual, previous, expected, *, same_heap=False):
    require(actual['flyway'] == (expected, 0), 'flyway_version_or_history_changed')
    require(actual['refs'] == previous['refs'], 'reference_fingerprint_changed')
    if same_heap:
        require(actual['place_heap'] == previous['place_heap'], 'places_heap_rewritten')

def search_outcome(status, seconds, has_result, *, timed_out=False):
    if timed_out:
        return 'diagnostic_timeout'
    if status != 200 or not has_result:
        return 'functional_failure'
    return 'within_5s' if seconds <= SERVICE_SECONDS else 'over_5s'

def storage_progress(database):
    state = database.get('StorageOperationStatus')
    progress = database.get('StorageOperationPercentProgress')
    return {'operation': state, 'progress_percent': progress,
            'sample_required': True}
