#!/usr/bin/env python3
"""Offline tests for the explicit single-account erasure primitive."""
import sys
import unittest
from pathlib import Path
from unittest.mock import patch
sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import dev_ai_account_erasure as erase
import dev_ai_single_account_hub_erase as single

A = '11111111-1111-4111-8111-111111111111'
B = '22222222-2222-4222-8222-222222222222'
WHEN = 1700000000
NOW = WHEN + 90000


def row(account=A, sk='DOC#one'):
    return {'pk': {'S': 'ACCT#' + account}, 'sk': {'S': sk}, 'type': {'S': 'DOC'}, 'schemaVersion': {'N': '1'}}


class Tests(unittest.TestCase):
    def setUp(self):
        self.target = erase.Target(None, {'status': 'status', 'hub': 'hub'}, '', '')
        self.status = {'state': 'WITHDRAWN', 'version': '1', 'revoked': True, 'withdrawn_at': WHEN,
                       'markers': (WHEN, WHEN), 'access_history': True}
        self.rows = [row(), row(sk='DOC#two')]
        self.usage = 'CLOSED'
        self.calls = []
        self.failure = None
        self.race = None
        self.patches = [patch.object(erase, 'read_status', side_effect=lambda *a: self.status),
                        patch.object(erase, 'read_document_hub', side_effect=self.read),
                        patch.object(erase, 'transact', side_effect=self.transact)]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)

    def read(self, target, account):
        found = erase.DocumentHub()
        found.usage_status = self.usage
        found.rows = [('DOC', item) for item in self.rows]
        return found

    def transact(self, target, guard, actions):
        self.calls.append((guard, actions))
        if self.race:
            self.race()
            self.race = None
        condition = guard['ConditionCheck']
        values = condition['ExpressionAttributeValues']
        if (self.status['state'] != values[':state']['S'] or self.status['version'] != values[':version']['N']
                or self.status['withdrawn_at'] != int(values[':latest']['N']) or not self.status['revoked']):
            raise RuntimeError('status condition failed')
        if 'ConditionCheck' in actions[0] and self.usage != 'CLOSED':
            raise RuntimeError('closed condition failed')
        if self.failure and len(self.calls) == self.failure:
            raise RuntimeError('simulated transaction failure')
        if 'Update' in actions[0]:
            self.usage = 'CLOSED'
        else:
            key = actions[1]['Delete']['Key']
            self.rows = [item for item in self.rows if (item['pk'], item['sk']) != (key['pk'], key['sk'])]

    def run_one(self, account=A, when=WHEN):
        return single.erase_approved_account(self.target, account, when, now=NOW)

    def test_transactions_are_scoped_and_guarded(self):
        self.assertEqual(self.run_one(), 'DONE')
        self.assertEqual(len(self.calls), 2)
        for guard, actions in self.calls:
            check = guard['ConditionCheck']
            self.assertEqual(check['Key']['accountId']['S'], A)
            self.assertIn('#w = :latest', check['ConditionExpression'])
            self.assertEqual(check['ExpressionAttributeValues'][':latest']['N'], str(WHEN))
            self.assertEqual(check['ExpressionAttributeValues'][':state']['S'], 'WITHDRAWN')
            self.assertIn('ConditionCheck', actions[0])
            self.assertEqual(actions[0]['ConditionCheck']['Key']['pk']['S'], 'ACCT#'+A)
            self.assertEqual(actions[1]['Delete']['Key']['pk']['S'], 'ACCT#'+A)
            self.assertIn('#t = :kind', actions[1]['Delete']['ConditionExpression'])
        self.assertEqual(self.run_one(), 'ALREADY_DONE')

    def test_wrong_account_and_duplicate_stop_before_write(self):
        for rows in ([row(B)], [row(), row()]):
            self.rows = rows
            with self.assertRaises(ValueError): self.run_one()
            self.assertFalse(self.calls)

    def test_mismatch_or_withdrawal_revoked_stops(self):
        for status in (dict(self.status, withdrawn_at=WHEN-1), dict(self.status, state='ACTIVE'), dict(self.status, revoked=False)):
            self.status = status
            with self.assertRaises((ValueError, erase.Stop)): self.run_one()
            self.assertFalse(self.calls)

    def test_partial_failure_and_retry(self):
        self.failure = 2
        with self.assertRaises(RuntimeError): self.run_one()
        self.assertEqual(len(self.rows), 1)
        self.failure = None
        self.assertEqual(self.run_one(), 'DONE')

    def test_open_hub_close_guard_then_delete(self):
        self.usage = 'OPEN'
        self.assertEqual(self.run_one(), 'DONE')
        self.assertIn('Update', self.calls[0][1][0])
        self.assertIn('#w = :latest', self.calls[0][0]['ConditionCheck']['ConditionExpression'])

    def test_status_and_closed_races_abort_before_delete(self):
        for field in ('state', 'withdrawn_at', 'usage'):
            self.status = {'state': 'WITHDRAWN', 'version': '1', 'revoked': True, 'withdrawn_at': WHEN,
                           'markers': (WHEN, WHEN), 'access_history': True}
            self.usage = 'CLOSED'
            self.rows = [row()]
            def change():
                if field == 'usage':
                    self.usage = 'OPEN'
                else:
                    self.status = dict(self.status, **{field: 'ACTIVE' if field == 'state' else WHEN - 1})
            self.race = change
            with self.assertRaises(RuntimeError): self.run_one()
            self.assertEqual(len(self.rows), 1)

    def test_invalid_inputs_stop_before_reads(self):
        for account, when in (('bad', WHEN), (A, WHEN+1), (A, True)):
            with self.assertRaises(ValueError): self.run_one(account, when)
        self.assertFalse(self.calls)

if __name__ == '__main__':
    unittest.main()
