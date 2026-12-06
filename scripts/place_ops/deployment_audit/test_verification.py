import os
import unittest
from contextlib import contextmanager
from unittest.mock import patch

import final_audit as report
from verification_policy import Budget, BudgetError, GateError, search_outcome, storage_progress

class FakeDB:
    @contextmanager
    def transaction(self):
        yield self

    def execute(self, *_):
        return self

    def fetchone(self):
        return (17,)

class VerificationTest(unittest.TestCase):
    def test_cloud_audit_requires_exact_isolated_rds_endpoint(self):
        clone_id = "shg-p6-review-audit1206"
        with patch.dict(os.environ, {
            "P6_LOCAL_FIXTURE": "0",
            "P6_ISOLATED_DB_ID": clone_id,
            "DB_HOST": clone_id + ".abcdef.ap-northeast-2.rds.amazonaws.com",
        }):
            report.check_isolated_database()
            with patch.dict(os.environ, {"DB_HOST": "current-db.abcdef.ap-northeast-2.rds.amazonaws.com"}):
                with self.assertRaisesRegex(GateError, "isolated_rds_endpoint_required"):
                    report.check_isolated_database()

    def simulation(self, *, raw=(77,0), expected='', search_slow='', app_fail='', core_fail='', exhaust=False, v96=True):
        events=[]; time=[0]; order=[]; version=[77]
        budget=Budget(120,clock=lambda:time[0])

        def snapshot(label, **kwargs):
            order.append(label)
            flyway = {'snapshot_baseline':raw,'running_app_baseline':(94,0),
                      'after_conflict':(94,0),'after_v95':(95,0),'after_v96':(96,0)}
            return {'flyway':flyway.get(label,(version[0],0)), 'refs':{'trip':(17,0,'same')},'place_heap':333}

        @contextmanager
        def app(name, *_args, label=None, **kwargs):
            label=label or name
            order.append(('boot',label))
            report.remaining()
            if label==app_fail:
                if label=='v95_first': version[0]=95
                raise GateError('app_boot_or_catalog')
            if label=='baseline_operating': version[0]=94
            if label=='v95_first': version[0]=95
            if label=='v96': version[0]=96
            def req(path, **kwargs):
                if '/search?' in path:
                    if label==search_slow: raise TimeoutError('simulated_read')
                    return 200,{'data':{'content':[{'id':17}]}}
                return 200,{'data':{'id':17}}
            yield req

        def core(_req,label,**kwargs):
            order.append(('core',label))
            if exhaust and label=='baseline_operating': time[0]=120
            if label==core_fail: raise GateError('required_core_failed')

        @contextmanager
        def db():
            yield FakeDB()

        # run_app resolves the same patched app_session as check().
        def cold_probe(_conn):
            order.append('cold_probe')
            return [{'milliseconds':3300,'read_blocks':110},{'milliseconds':.8,'read_blocks':0}]

        changes={'BUDGET':budget,'snapshot':snapshot,'backup_version':lambda:raw,'app_session':app,
                 'emit':lambda **event: events.append(event),'verify_core':core,
                 'db':db,'legacy_inventory':lambda:order.append('legacy_inventory')}
        env={'P6_INCLUDE_V96':'1' if v96 else '0','PILOT_CATALOG_SHA':'mock','PILOT_CATALOG_VERSION':'mock'}
        if expected:
            env['P6_EXPECT_RESTORED_FLYWAY']=expected
        with patch.multiple(report,**changes),patch.dict(os.environ,env):
            with patch.object(report.audit_reference,'cold_probe',side_effect=cold_probe):
                try: report.check()
                except GateError as exc: order.append(str(exc))
        return events,order

    def test_old_backup_with_slow_storage_and_search_keeps_safety_sequence(self):
        events,order=self.simulation(search_slow='baseline_operating')
        terminal=next(e for e in events if e['stage']=='audit_complete')
        self.assertFalse(terminal['search_performance_verified'])
        self.assertEqual(terminal['flyway'],[96,0])
        self.assertIn(('boot','v95_lock_conflict'),order)
        self.assertLess(order.index(('boot','baseline_rollback')),order.index(('boot','v96')))
        self.assertTrue(any(e.get('outcome')=='diagnostic_timeout' for e in events))
        self.assertEqual(events[1]['indexed_reads'][0]['read_blocks'],110)
        self.assertLess(order.index('cold_probe'),order.index('snapshot_baseline'))

    def test_invalid_backup_blocks_all_starts(self):
        events,order=self.simulation(raw=(95,0))
        self.assertIn('unsupported_restored_schema',order)
        self.assertFalse(any(isinstance(e,tuple) and e[0]=='boot' for e in order))

    def test_preflight_can_require_v94_without_booting_an_older_backup(self):
        _, order = self.simulation(raw=(93, 0), expected="94")
        self.assertIn("restored_backup_not_at_expected_flyway", order)
        self.assertNotIn(("boot", "baseline_operating"), order)

    def test_required_baseline_failure_blocks_migration(self):
        events,order=self.simulation(core_fail='baseline_operating')
        self.assertIn('required_core_failed',order)
        self.assertNotIn(('boot','v95_first'),order)

    def test_candidate_failure_still_checks_rollback_and_blocks_v96(self):
        events,order=self.simulation(app_fail='v95_first')
        self.assertIn(('boot','baseline_rollback'),order)
        self.assertNotIn(('boot','v96'),order)
        self.assertTrue(any(e['stage']=='v95_candidate_failure' for e in events))

    def test_rollback_failure_preserves_observed_migration_and_blocks_v96(self):
        events,order=self.simulation(app_fail='baseline_rollback')
        self.assertTrue(any(e['stage']=='v95_migration' for e in events))
        self.assertTrue(any(e['stage']=='previous_app_rollback' and e['status']=='failed' for e in events))
        self.assertNotIn(('boot','v96'),order)

    def test_deadline_disallows_migration_and_budget_rejects_cost(self):
        events,order=self.simulation(exhaust=True)
        self.assertIn('execution_deadline',order)
        self.assertNotIn(('boot','v95_lock_conflict'),order)
        with self.assertRaises(BudgetError):
            Budget(60,estimate=.21,cap=.20)

    def test_v95_only_is_explicit_and_uses_cold_storage_evidence(self):
        events,order=self.simulation(v96=False)
        terminal=next(e for e in events if e['stage']=='audit_complete')
        self.assertEqual(terminal['flyway'],[95,0])
        self.assertFalse(terminal['v96_requested'])
        self.assertNotIn(('boot','v96'),order)
        self.assertTrue(storage_progress({})['sample_required'])

    def test_service_threshold_is_independent_of_diagnostic_window(self):
        self.assertEqual(search_outcome(200,7.2,True),'over_5s')
        self.assertEqual(search_outcome(200,4.9,True),'within_5s')
        self.assertEqual(search_outcome(500,0.2,False),'functional_failure')
        self.assertEqual(search_outcome(None,15,False,timed_out=True),'diagnostic_timeout')


if __name__ == "__main__":
    unittest.main()
