import copy
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

import numpy as np
from PIL import Image

import field_evaluation as field
import field_review as review
import encoder_features as enc
import dino_spatial as spatial
from exposure import record_exposure


def row(suffix='a', **changes):
    return {'sampleId': 'sample-'+suffix, 'sha256': 'file-'+suffix, 'decodedRgbSha256': 'rgb-'+suffix,
            'orientedRgbSha256': 'oriented-'+suffix, 'groupId': 'group-'+suffix,
            'componentId': 'component-'+suffix, 'subjectGroup': 'subject-'+suffix,
            'sceneGroup': 'scene-'+suffix, 'sourceGroup': 'source-'+suffix, **changes}


class FieldReservationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name); self.ledger = self.root/'ledger.sqlite3'
        record_exposure(self.ledger, [{'sampleId': 'bootstrap', 'sha256': 'old', 'groupId': 'bootstrap'}],
                        diagnostic=True, provenance={'fixture': True})
        self.rows = [row()]

    def reserve(self, rows=None, diagnostic=False, mode='fixture'):
        return field.reserve(self.ledger, rows or self.rows, 'a'*64, 'b'*64, mode=mode, diagnostic=diagnostic)

    def claim(self, reservation, rows=None):
        return field.claim(reservation, rows or self.rows, 'a'*64, 'b'*64)

    def test_fixture_reservation_never_becomes_first_use_field_evidence(self):
        r = self.reserve(); self.assertFalse(r['firstUseFieldEvaluation'])
        with sqlite3.connect(self.ledger) as db:
            self.assertEqual(db.execute('SELECT diagnostic FROM events WHERE event_id=?', (r['eventId'],)).fetchone()[0], 1)

    def test_reservation_is_not_released_after_failure_before_inference(self):
        r = self.reserve(); self.claim(r)
        with self.assertRaisesRegex(ValueError, 'already consumed'): self.claim(r)
        with self.assertRaisesRegex(ValueError, 'Previously exposed'): self.reserve()

    def test_all_field_lineage_dimensions_prevent_new_test_reuse(self):
        self.reserve()
        for key in ('sampleId', 'sha256', 'decodedRgbSha256', 'orientedRgbSha256', 'groupId',
                    'componentId', 'subjectGroup', 'sceneGroup', 'sourceGroup'):
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, 'Previously exposed'):
                self.reserve([row('different', **{key: self.rows[0][key]})])

    def test_field_and_synthetic_exposure_share_the_same_family_identity(self):
        record_exposure(self.ledger, [row('synthetic-first', familyId='synthetic-family')],
                        diagnostic=True, provenance={'fixture': True})
        with self.assertRaisesRegex(ValueError, 'Previously exposed'):
            self.reserve([row('field-second', familyId='synthetic-family')])

        self.reserve([row('field-first', familyId='field-family')])
        derivative = row('synthetic-second', familyId='field-family',
                         exposure={'eligibleForIndependentFinalTest': True})
        with self.assertRaisesRegex(ValueError, 'previously exposed'):
            record_exposure(self.ledger, [derivative], diagnostic=False, provenance={'fixture': True})

    def test_diagnostic_rerun_records_prior_events_and_stays_diagnostic(self):
        self.reserve(); r = self.reserve(diagnostic=True, mode='field')
        self.assertEqual(r['previousEventCount'], 1); self.assertFalse(r['firstUseFieldEvaluation'])
        self.claim(r)

    def test_concurrent_reservation_has_one_winner(self):
        def attempt(_):
            try: self.reserve(); return 'reserved'
            except ValueError: return 'rejected'
        with ThreadPoolExecutor(max_workers=2) as pool:
            self.assertCountEqual(list(pool.map(attempt, range(2))), ['reserved', 'rejected'])

    def test_concurrent_claim_has_one_winner(self):
        reserved = self.reserve()
        def attempt(_):
            try: self.claim(reserved); return 'claimed'
            except ValueError: return 'rejected'
        with ThreadPoolExecutor(max_workers=2) as pool:
            self.assertCountEqual(list(pool.map(attempt, range(2))), ['claimed', 'rejected'])

    def test_new_exposure_after_reservation_invalidates_claim(self):
        r = self.reserve(); self.reserve(diagnostic=True)
        with self.assertRaisesRegex(ValueError, 'after reservation'): self.claim(r)

    def test_diagnostic_prior_history_cannot_be_rewritten_to_hide_a_race(self):
        self.reserve(); r = self.reserve(diagnostic=True); later = self.reserve(diagnostic=True)
        forged = {**r, 'previousEventIds': r['previousEventIds']+[later['eventId']], 'previousEventCount': 2}
        with self.assertRaisesRegex(ValueError, 'provenance differs'): self.claim(forged)

    def test_forged_identity_or_subset_cannot_claim(self):
        rows = [row('a'), row('b')]; r = self.reserve(rows)
        for forged in ({**r, 'candidateSha256': 'c'*64}, {**r, 'eventId': 'not-an-event'},
                       {**r, 'manifestSha256': 'c'*64}, {**r, 'mode': 'field'}):
            with self.subTest(forged=forged), self.assertRaises(ValueError): self.claim(forged, rows)
        with self.assertRaises(ValueError): self.claim(r, rows[:1])
        self.claim(r, rows)

    def test_unknown_or_changed_lineage_cannot_claim(self):
        r = self.reserve()
        with self.assertRaisesRegex(ValueError, 'lineage'): self.claim(r, [row(subjectGroup='other')])
        self.claim(r)

    def test_old_ledger_exposures_are_respected(self):
        record_exposure(self.ledger, self.rows, diagnostic=True, provenance={'oldEvaluator': True})
        with self.assertRaisesRegex(ValueError, 'Previously exposed'): self.reserve()

    def test_invalid_mode_hash_or_missing_ledger_is_rejected(self):
        for mode in ('synthetic', None):
            with self.assertRaises(ValueError): self.reserve(mode=mode)
        with self.assertRaises(ValueError): field.reserve(self.ledger,self.rows,'bad','b'*64,mode='fixture')
        self.ledger.unlink()
        with self.assertRaisesRegex(ValueError, 'ledger required'): self.reserve()


class FieldManifestTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        ledger = self.root/'ledger.sqlite3'
        record_exposure(ledger,[{'sampleId':'old','sha256':'old','groupId':'old'}],diagnostic=True,provenance={'fixture':True})
        image = self.root/'geometry.png'; Image.new('RGB',(8,8),(33,44,55)).save(image)
        self.intake = self.root/'intake.json'; self.dev = self.root/'development.json'; self.candidate = self.root/'candidate.json'
        self.weight = self.root/'weight.bin'; self.weight.write_bytes(b'not a real model, manifest test only')
        results = self.root/'result.json'; results.write_text('{}')
        meta = {'checkpoint':str(self.weight),'sha256':enc.sha(self.weight),'resultPath':str(results),'resultSha256':enc.sha(results)}
        review.write(self.intake,{'collectionId':'fixture','sourceCustodian':'test','captureContext':'geometry fixture',
            'sourceKind':'fixture','samples':[{'sampleId':'shape','path':str(image),'subjectGroup':'subject','sceneGroup':'scene','sourceGroup':'source'}]})
        review.write(self.dev,{'samples':[]})
        review.write(self.candidate,{'candidateId':'fixture','models':{k:meta for k in field.BRANCHES},'classes':list(field.CLASSES),
            'decisionRule':'All four fixed final gated classes must be the same known class; otherwise unknown.',
            'reportedProbabilitySource':'Original calibrated Tiny fusion probability; no new averaging/calibration. Null score when final unknown.',
            'pipelines':{'tiny':enc.tiny_pipeline(),'dinoSpatial':spatial.pipeline({})},'sources':{},'protectedASources':{}})
        packet = review.prepare(self.intake,self.dev,self.candidate,ledger,self.root/'packet',mode='fixture')
        r = {'schema':review.KIND,'packetId':packet['packetId'],'reviewer':{'id':'automated-fixture','kind':'agent'},
            'attestations':{k:False for k in review.ATTESTATIONS},'completedAtUtc':review.utc_now(),
            'samples':[{**review.blank_label(packet['samples'][0]['reviewId']),'study_visual_support':'unknown','reason':'fixture',
                'visibility':{k:'unknown' for k in ('eyes','face','hands','book')},'head':{'yaw':'unknown','pitch':'unknown'},'gaze':'unknown'}]}
        rp = self.root/'review.json'; review.write(rp,r)
        self.manifest = review.finalize(self.root/'packet/packet.json',[rp],self.root/'frozen')
        self.path = self.root/'frozen/manifest.json'

    def change(self, fn):
        data = review.read(self.path); fn(data); self.path.write_text(json.dumps(data))

    def test_fixture_requires_explicit_fixture_flag(self):
        with self.assertRaisesRegex(ValueError,'explicit field/fixture'): field.load_manifest(self.path)
        field.load_manifest(self.path,fixture=True)

    def test_truth_cannot_be_rewritten_after_independent_review(self):
        self.change(lambda d:d['samples'][0].update(study_visual_support='yes'))
        with self.assertRaisesRegex(ValueError,'labels differ'): field.load_manifest(self.path,fixture=True)

    def test_photo_cannot_be_removed(self):
        self.change(lambda d:d['samples'].clear())
        with self.assertRaisesRegex(ValueError,'drop or duplicate'): field.load_manifest(self.path,fixture=True)

    def test_fixture_cannot_claim_human_review(self):
        self.change(lambda d:d['samples'][0].update(humanReviewed=True))
        with self.assertRaisesRegex(ValueError,'masquerade'): field.load_manifest(self.path,fixture=True)

    def test_weight_change_is_rejected(self):
        self.weight.write_bytes(b'changed')
        with self.assertRaises(ValueError): field.load_manifest(self.path,fixture=True)

    def test_post_reservation_validation_preserves_the_own_valid_reservation(self):
        m,_,_ = field.load_manifest(self.path,fixture=True)
        r = field.reserve(m['ledger'],m['samples'],m['candidateSha256'],enc.sha(self.path),mode='fixture')
        field.claim(r,m['samples'],m['candidateSha256'],enc.sha(self.path))
        field.load_manifest(self.path,fixture=True)
        with self.assertRaisesRegex(ValueError,'previously exposed'):
            review.validate_packet(Path(m['packetPath']))


class FieldQualityTests(unittest.TestCase):
    def test_report_cannot_change_truth_or_emit_invalid_probability(self):
        rows = [{'sampleId':'u','componentId':'g','study_visual_support':'unknown','partialBodyConditions':[]}]
        detail = {'sampleId':'u','componentId':'g','truth':'unknown','prediction':'unknown',
                  'rawProbabilities':[.01,.01,.98],'calibratedProbabilities':[.01,.01,.98]}
        for change in ({'truth':'yes'}, {'calibratedProbabilities':[0,0,0]}, {'prediction':'yes'}):
            with self.subTest(change=change), self.assertRaises(ValueError): field.quality_report([{**detail,**change}],rows)

    def test_no_known_examples_does_not_produce_perfect_focus_accuracy(self):
        rows = [{'sampleId':'u','componentId':'g','study_visual_support':'unknown','partialBodyConditions':['face_only']}]
        details = [{'sampleId':'u','componentId':'g','truth':'unknown','prediction':'unknown',
                    'rawProbabilities':[.01,.01,.98],'calibratedProbabilities':[.01,.01,.98]}]
        report = field.quality_report(details,rows)
        self.assertIsNone(report['metrics']['selectiveAccuracy'])
        self.assertFalse(report['overallCriteria']['eligible'])
        self.assertIn('face_only',report['missingOrInsufficientConditions'])
        self.assertFalse(report['operationalReady'])

    def test_partial_known_coverage_uses_fixed_60_percent_target(self):
        rows=[];details=[]
        for i in range(100):
            truth = 'yes' if i<50 else 'unknown';p=[.01,.98,.01] if i<50 else [.01,.01,.98]
            rows.append({'sampleId':str(i),'componentId':str(i),'study_visual_support':truth,'partialBodyConditions':['hands_or_materials_only']})
            details.append({'sampleId':str(i),'componentId':str(i),'truth':truth,'prediction':'yes' if i<35 else 'unknown',
                            'rawProbabilities':p,'calibratedProbabilities':p})
        report=field.quality_report(details,rows)
        self.assertFalse(report['overallCriteria']['checks']['knownCoverage']['passed'])
        part=report['conditionCriteria']['partial_body_union']['checks']['knownCoverage']
        self.assertEqual(part['target'],.6);self.assertTrue(part['passed'])
        self.assertFalse(report['conditionCriteria']['partial_body_union']['sampleSizeSufficientForFinalAssessment'])


if __name__ == '__main__':
    unittest.main()
