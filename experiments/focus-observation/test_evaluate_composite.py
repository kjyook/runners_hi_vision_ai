import itertools
from pathlib import Path
import tempfile
import unittest

import numpy as np

from evaluate_composite import claim_reservation, four_way_decision, assert_planned_cohort
from exposure import record_exposure


class CompositeTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.rows = [{'sampleId': 'new', 'sha256': 'file', 'decodedRgbSha256': 'rgb',
                      'groupId': 'board', 'exposure': {'eligibleForIndependentFinalTest': True}}]

    def reserve(self, diagnostic=False):
        return record_exposure(self.root/'ledger.sqlite3', self.rows, diagnostic=diagnostic,
                               provenance={'candidateSha256': 'candidate', 'manifestSha256': 'manifest'})

    def claim(self, reservation, **changes):
        args = dict(reservation=reservation, rows=self.rows, candidate_sha='candidate',
                    manifest_sha='manifest', claims_dir=self.root/'claims')
        return claim_reservation(**{**args, **changes})

    def test_all_81_branch_combinations_require_four_known_agreements(self):
        cases = np.array(list(itertools.product(range(3), repeat=4)))
        actual = four_way_decision(list(cases.T))
        expected = [c[0] if c[0] != 2 and len(set(c)) == 1 else 2 for c in cases]
        np.testing.assert_array_equal(actual, expected)
        self.assertEqual(int((actual != 2).sum()), 2)

    def test_malformed_decisions_are_rejected(self):
        for parts in ([[0]]*3, [[0], [1, 2], [0], [0]], [[0], [0], [0], [3]],
                      [0, 0, 0, 0], [[0], [0], [np.nan], [0]]):
            with self.subTest(parts=parts), self.assertRaises(ValueError):
                four_way_decision(parts)

    def test_favorable_subset_or_changed_group_cannot_replace_planned_cohort(self):
        plan = {'plannedImages': 3, 'jobs': [{'groupId': 'one', 'plannedCells': 2},
                                            {'groupId': 'two', 'plannedCells': 1}]}
        rows = [{'groupId': 'one'}, {'groupId': 'one'}, {'groupId': 'two'}]
        assert_planned_cohort(plan, rows)
        for altered in (rows[:2], rows+[rows[0]], [rows[0]]*3,
                        [rows[0], rows[1], {'groupId': 'different'}]):
            with self.subTest(rows=altered), self.assertRaisesRegex(ValueError, 'every planned'):
                assert_planned_cohort(plan, altered)

    def test_claim_is_consumed_before_inference_and_cannot_be_reused(self):
        reserved = self.reserve()
        result = self.claim(reserved)
        self.assertTrue(Path(result['claimPath']).is_file())
        self.assertTrue(result['consumedEvenOnFailure'])
        with self.assertRaisesRegex(ValueError, 'already consumed'):
            self.claim(reserved)

    def test_changed_manifest_candidate_or_photo_identity_cannot_claim(self):
        reserved = self.reserve()
        for changes in ({'candidate_sha': 'changed'}, {'manifest_sha': 'changed'},
                        {'rows': [{**self.rows[0], 'sha256': 'changed'}]}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                self.claim(reserved, **changes)
        self.assertFalse((self.root/'claims').exists())
        self.claim(reserved)

    def test_diagnostic_or_stale_proof_does_not_restore_first_use(self):
        reserved = self.reserve()
        self.reserve(diagnostic=True)
        with self.assertRaisesRegex(ValueError, 'another exposure'):
            self.claim(reserved)
        for field, value in (('diagnostic', True), ('recordedBeforeInference', False),
                             ('previousEventCount', 1), ('sampleCount', 2)):
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.claim({**reserved, field: value})


if __name__ == '__main__':
    unittest.main()
