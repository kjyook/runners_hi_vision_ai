import sqlite3
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import unittest

from exposure import record_exposure


def sample(**changes):
    return {'sampleId': 'a', 'sha256': 'pixels', 'boardSha256': 'board',
            'groupId': 'family', 'decodedRgbSha256': 'rgb',
            'exposure': {'eligibleForIndependentFinalTest': True}, **changes}


class ExposureTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name)/'exposure.sqlite3'

    def record(self, rows=None, diagnostic=False):
        return record_exposure(self.path, rows or [sample()], diagnostic=diagnostic,
                               provenance={'fixture': 'test'})

    def test_first_attempt_is_consumed_even_if_inference_never_completes(self):
        first = self.record()
        self.assertEqual(first['previousEventCount'], 0)
        with self.assertRaisesRegex(ValueError, 'previously exposed'):
            self.record()
        with sqlite3.connect(self.path) as db:
            self.assertEqual(db.execute('SELECT COUNT(*) FROM events').fetchone()[0], 1)
        retry = self.record(diagnostic=True)
        self.assertEqual(retry['previousEventCount'], 1)

    def test_renamed_reencoded_or_related_image_cannot_be_a_fresh_test(self):
        self.record()
        fresh = sample(sampleId='new', sha256='new-pixels', boardSha256='new-board',
                       groupId='new-group', decodedRgbSha256='new-rgb')
        for key in ('sha256', 'boardSha256', 'groupId', 'decodedRgbSha256'):
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, 'previously exposed'):
                self.record([{**fresh, key: sample()[key]}])
        # A board file reused as an image is the same source despite field change.
        with self.assertRaisesRegex(ValueError, 'previously exposed'):
            self.record([{**fresh, 'sha256': 'board'}])
        self.assertEqual(self.record([fresh])['previousEventCount'], 0)

    def test_derivative_reuses_an_exposed_file_or_sample_through_a_lineage_alias(self):
        self.record()
        derivative = sample(sampleId='new', sha256='new-pixels', boardSha256='new-board',
                            groupId='new-group', decodedRgbSha256='new-rgb')
        for alias, identity in [('originalSha256', 'pixels'), ('sourceImageSha256', 'pixels'), ('sourceSampleId', 'a'),
                                ('sourceBoardSha256', 'board')]:
            with self.subTest(alias=alias), self.assertRaisesRegex(ValueError, 'previously exposed'):
                self.record([{**derivative, alias: identity}])
        retry = self.record([{**derivative, 'originalSha256': 'pixels'}], diagnostic=True)
        self.assertEqual(retry['previousEventCount'], 1)

    def test_two_new_crops_sharing_one_recorded_original_are_related(self):
        self.record([sample(originalSha256='common-source')])
        derivative = sample(sampleId='new', sha256='new-pixels', boardSha256='new-board',
                            groupId='new-group', decodedRgbSha256='new-rgb',
                            parentSha256='common-source')
        with self.assertRaisesRegex(ValueError, 'previously exposed'):
            self.record([derivative])

    def test_diagnostic_cannot_restore_eligibility_and_records_history(self):
        exposed = sample(exposure={'eligibleForIndependentFinalTest': False})
        with self.assertRaisesRegex(ValueError, 'previously unexposed'):
            self.record([exposed])
        self.record([exposed], diagnostic=True)
        with self.assertRaisesRegex(ValueError, 'previously exposed'):
            self.record([sample()])  # Stale manifest says True, ledger wins.

    def test_concurrent_first_use_has_exactly_one_winner(self):
        def attempt(_):
            try:
                self.record()
                return 'reserved'
            except ValueError:
                return 'rejected'
        with ThreadPoolExecutor(max_workers=2) as pool:
            self.assertCountEqual(list(pool.map(attempt, range(2))), ['reserved', 'rejected'])

    def test_invalid_identity_does_not_create_a_reservation(self):
        for rows in ([sample(), sample()], [sample(groupId=None)], [sample(sha256='')]):
            with self.assertRaises(ValueError):
                self.record(rows)
        self.assertFalse(self.path.exists())

    def test_backfill_is_explicitly_historical_and_never_first_use(self):
        with self.assertRaises(ValueError):
            record_exposure(self.path, [sample()], diagnostic=False, historical=True,
                            provenance={'old': 'observed report'})
        result = record_exposure(self.path, [sample()], diagnostic=True, historical=True,
                                 provenance={'old': 'observed report'})
        self.assertFalse(result['recordedBeforeInference'])
        self.assertTrue(result['historicalBackfill'])


if __name__ == '__main__':
    unittest.main()
