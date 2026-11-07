import copy
from datetime import datetime, timezone
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from PIL import Image, ImageOps, PngImagePlugin

import field_review as field
from exposure import record_exposure


class FieldReviewTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.intake = self.root/'intake.json'; self.dev = self.root/'dev.json'
        self.candidate = self.root/'candidate.json'; self.ledger = self.root/'ledger.sqlite3'
        self.samples = []
        for i in range(3):
            path = self.root/f'secret-source-{i}.png'
            Image.new('RGB', (8, 8), (i*70, 12, 23)).save(path)
            self.samples.append({'sampleId': f'source-{i}', 'path': str(path),
                'subjectGroup': 'same-person' if i < 2 else 'person-2',
                'sceneGroup': f'scene-{i}', 'sourceGroup': f'capture-{i}',
                'prediction': 'SECRET-PREDICTION', 'study_visual_support': 'SECRET-LABEL'})
        self.write(self.intake, {'collectionId': 'collection', 'sourceCustodian': 'custodian',
            'captureContext': 'fixture only', 'sourceKind': 'fixture', 'samples': self.samples})
        self.write(self.dev, {'samples': []})
        self.write(self.candidate, {'candidateId': 'FIXTURE-CANDIDATE', 'models': {}, 'sources': {}, 'protectedASources': {}})
        record_exposure(self.ledger, [{'sampleId': 'old', 'sha256': 'old-file', 'groupId': 'old-group'}],
                        diagnostic=True, provenance={'testOnly': True})

    @staticmethod
    def write(path, data):
        path.write_text(json.dumps(data))

    def prepare(self, name='packet'):
        packet = field.prepare(self.intake, self.dev, self.candidate, self.ledger, self.root/name, mode='fixture')
        return packet, self.root/name/'packet.json'

    def review(self, packet, actor='fixture-reviewer'):
        labels = []
        for row in packet['samples']:
            labels.append({**field.blank_label(row['reviewId']), 'study_visual_support': 'unknown',
                'reason': 'Programmatic fixture; not a real image judgment.',
                'visibility': {p: 'unknown' for p in ('eyes', 'face', 'hands', 'book')},
                'head': {'yaw': 'unknown', 'pitch': 'unknown'}, 'gaze': 'unknown',
                'partialBodyConditions': ['torso_or_back_only']})
        return {'schema': field.KIND, 'packetId': packet['packetId'],
            'reviewer': {'id': actor, 'kind': 'agent'},
            'attestations': {k: False for k in field.ATTESTATIONS},
            'completedAtUtc': datetime.now(timezone.utc).isoformat(), 'samples': labels}

    def test_packet_is_blind_and_original_image_bytes_unchanged(self):
        packet, path = self.prepare(); html = (path.parent/'review/index.html').read_text()
        for hidden in ('SECRET-PREDICTION', 'SECRET-LABEL', 'FIXTURE-CANDIDATE', 'secret-source-', 'same-person'):
            self.assertNotIn(hidden, html)
        for row in packet['samples']:
            self.assertEqual(field.file_sha(path.parent/'review'/row['reviewImage']), row['sha256'])
            self.assertNotIn('study_visual_support', row)
        self.assertFalse(packet['modelInferencePerformed'])

    def test_subject_and_scene_lineage_are_transitive(self):
        packet, _ = self.prepare(); rows = {r['sampleId']: r for r in packet['samples']}
        self.assertEqual(rows['source-0']['componentId'], rows['source-1']['componentId'])
        self.assertNotEqual(rows['source-0']['componentId'], rows['source-2']['componentId'])

    def test_duplicate_content_is_rejected_even_with_different_ids(self):
        intake = field.read(self.intake); intake['samples'][1]['path'] = intake['samples'][0]['path']; self.write(self.intake, intake)
        with self.assertRaisesRegex(ValueError, 'Duplicate'): self.prepare()
        self.assertFalse((self.root/'packet').exists())

    def test_development_overlap_by_rgb_or_subject_is_rejected(self):
        with Image.open(self.samples[0]['path']) as image:
            rgb = field.rgb_sha(image)
        for source in ({'decodedRgbSha256': rgb}, {'subjectGroup': 'same-person'}):
            self.write(self.dev, {'samples': [source]})
            with self.subTest(source=source), self.assertRaisesRegex(ValueError, 'overlaps development'): self.prepare()

    def test_original_file_hash_blocks_development_overlap_for_a_distinct_crop(self):
        original = self.root/'development-original.png'
        image = Image.new('RGB', (12, 8), (170, 40, 80))
        with Image.open(self.samples[0]['path']) as crop:
            image.paste(crop, (2, 0))
        image.save(original)
        original_hash = field.file_sha(original)
        self.write(self.dev, {'samples': [{'sampleId': 'development-original', 'path': str(original),
            'sha256': original_hash, 'decodedRgbSha256': field.rgb_sha(image), 'groupId': 'development-group'}]})
        intake = field.read(self.intake)
        intake['samples'][0]['originalSha256'] = original_hash
        self.write(self.intake, intake)
        with self.assertRaisesRegex(ValueError, 'overlaps development'):
            self.prepare()
        self.assertFalse((self.root/'packet').exists())

    def test_parent_sample_blocks_exposure_overlap_for_a_distinct_image(self):
        previous = self.root/'exposed-parent.png'
        image = Image.new('RGB', (10, 8), (200, 100, 50))
        image.save(previous)
        record_exposure(self.ledger, [{'sampleId': 'exposed-parent', 'sha256': field.file_sha(previous),
            'decodedRgbSha256': field.rgb_sha(image), 'groupId': 'exposed-parent-group'}],
            diagnostic=True, provenance={'testOnly': True})
        intake = field.read(self.intake)
        intake['samples'][0]['parentSampleId'] = 'exposed-parent'
        self.write(self.intake, intake)
        with self.assertRaisesRegex(ValueError, 'previously exposed'):
            self.prepare()
        self.assertFalse((self.root/'packet').exists())

    def test_explicit_group_cannot_differ_from_the_source_group(self):
        intake = field.read(self.intake)
        intake['samples'][0]['groupId'] = 'old-group'
        self.write(self.intake, intake)
        with self.assertRaisesRegex(ValueError, 'groupId must match sourceGroup'):
            self.prepare()
        self.assertFalse((self.root/'packet').exists())

    def test_supported_lineage_stays_private_and_keeps_computed_identities(self):
        aliases = {'parentSampleId': 'private-parent-sample', 'sourceSampleId': 'private-source-sample',
            'originalSampleId': 'private-original-sample', 'parentSha256': 'private-parent-hash',
            'sourceSha256': 'private-source-hash', 'sourceImageSha256': 'private-source-image-hash',
            'originalSha256': 'private-original-hash', 'boardSha256': 'private-board-hash',
            'sourceBoardSha256': 'private-source-board-hash', 'familyId': 'private-family'}
        forged = {'sha256': 'forged-file', 'decodedRgbSha256': 'forged-rgb',
                  'orientedRgbSha256': 'forged-oriented-rgb', 'componentId': 'forged-component'}
        intake = field.read(self.intake)
        source = intake['samples'][0]
        source.update(aliases, **forged, groupId=source['sourceGroup'], prompt='SECRET-PROMPT',
                      labels={'value': 'SECRET-LABELS'})
        self.write(self.intake, intake)
        packet, path = self.prepare()
        self.assertEqual(field.read(path), packet)
        review_path = self.root/'review.json'
        self.write(review_path, self.review(packet))
        final = field.finalize(path, [review_path], self.root/'final')
        for samples in (packet['samples'], final['samples']):
            row = next(r for r in samples if r['sampleId'] == source['sampleId'])
            self.assertEqual({key: row[key] for key in aliases}, aliases)
            self.assertEqual(row['groupId'], source['sourceGroup'])
            self.assertEqual(row['sha256'], field.file_sha(Path(source['path'])))
            with Image.open(source['path']) as image:
                self.assertEqual(row['decodedRgbSha256'], field.rgb_sha(image))
                self.assertEqual(row['orientedRgbSha256'], field.rgb_sha(ImageOps.exif_transpose(image)))
            self.assertTrue(row['componentId'].startswith('field-component-'))
            self.assertTrue({'prediction', 'prompt', 'labels'}.isdisjoint(row))
        for public in ('index.html', 'blank-review.json'):
            rendered = (path.parent/'review'/public).read_text()
            for hidden in (*aliases.values(), *forged.values(), 'SECRET-PROMPT', 'SECRET-LABELS',
                           'SECRET-PREDICTION', source['sampleId'], source['sourceGroup']):
                self.assertNotIn(hidden, rendered)

    def test_reencoded_duplicate_is_rejected_by_pixels(self):
        with Image.open(self.samples[0]['path']) as image:
            metadata = PngImagePlugin.PngInfo(); metadata.add_text('fixture', 'different container')
            image.save(self.samples[1]['path'], pnginfo=metadata)
        self.assertNotEqual(field.file_sha(Path(self.samples[0]['path'])), field.file_sha(Path(self.samples[1]['path'])))
        with self.assertRaisesRegex(ValueError, 'Duplicate'): self.prepare()

    def test_exif_orientation_does_not_hide_a_duplicate(self):
        image = Image.new('RGB', (4, 8), (10, 20, 30)); image.putpixel((1, 2), (220, 30, 40))
        exif = image.getexif(); exif[274] = 6
        image.save(self.samples[0]['path'], exif=exif)
        with Image.open(self.samples[0]['path']) as stored:
            ImageOps.exif_transpose(stored).save(self.samples[1]['path'])
        with self.assertRaisesRegex(ValueError, 'Duplicate'): self.prepare()

    def test_existing_exposure_is_authoritative_and_read_only(self):
        before = field.file_sha(self.ledger)
        packet, _ = self.prepare()
        self.assertEqual(field.file_sha(self.ledger), before)
        row = packet['samples'][0]
        record_exposure(self.ledger, [row], diagnostic=True, provenance={'testOnly': True})
        with self.assertRaisesRegex(ValueError, 'previously exposed'): self.prepare('another')

    def test_missing_ledger_is_not_assumed_clean(self):
        self.ledger.unlink()
        with self.assertRaisesRegex(ValueError, 'ledger is required'): self.prepare()

    def test_fixture_origin_cannot_be_prepared_as_field(self):
        with self.assertRaisesRegex(ValueError, 'Source kind'):
            field.prepare(self.intake, self.dev, self.candidate, self.ledger, self.root/'out', mode='field')

    def test_candidate_or_photo_change_invalidates_packet(self):
        _, path = self.prepare()
        self.candidate.write_text('{}')
        with self.assertRaisesRegex(ValueError, 'source changed'): field.validate_packet(path)

    def test_review_artifact_change_is_detected(self):
        _, path = self.prepare(); (path.parent/'review/index.html').write_text('altered')
        with self.assertRaisesRegex(ValueError, 'artifact changed'): field.validate_packet(path)

    def test_candidate_weights_are_pinned_through_review_finalization(self):
        weight = self.root/'fixture-weight.bin'; weight.write_bytes(b'fixture only, not a model')
        result = self.root/'fixture-result.json'; result.write_text('{}')
        candidate = field.read(self.candidate)
        candidate['models'] = {'fixture': {'checkpoint': str(weight), 'sha256': field.file_sha(weight),
            'resultPath': str(result), 'resultSha256': field.file_sha(result)}}
        self.write(self.candidate, candidate)
        _, path = self.prepare()
        weight.write_bytes(b'changed fixture')
        with self.assertRaisesRegex(ValueError, 'source changed'): field.validate_packet(path)

    def test_packet_cannot_silently_drop_a_photo_and_rewrite_count(self):
        packet, path = self.prepare(); packet['samples'].pop(); packet['plannedImages'] -= 1
        self.write(path, packet)
        with self.assertRaisesRegex(ValueError, 'integrity proof'): field.validate_packet(path)

    def test_late_exposure_before_finalize_invalidates_packet(self):
        packet, path = self.prepare()
        record_exposure(self.ledger, [packet['samples'][0]], diagnostic=True, provenance={'testOnly': True})
        with self.assertRaisesRegex(ValueError, 'previously exposed'): field.validate_packet(path)

    def test_unwritten_label_is_not_automatically_unknown(self):
        packet, _ = self.prepare(); review = self.review(packet); review['samples'][0]['study_visual_support'] = None
        with self.assertRaisesRegex(ValueError, 'Unwritten'): field.validate_review(review, packet)

    def test_review_cannot_drop_duplicate_or_replace_a_photo(self):
        packet, _ = self.prepare()
        for action in ('drop', 'duplicate', 'replace'):
            review = self.review(packet)
            if action == 'drop': review['samples'].pop()
            elif action == 'duplicate': review['samples'][1] = review['samples'][0]
            else: review['samples'][0]['reviewId'] = 'other'
            with self.subTest(action=action), self.assertRaisesRegex(ValueError, 'every planned'): field.validate_review(review, packet)

    def test_nonvisible_eyes_cannot_be_given_known_gaze(self):
        packet, _ = self.prepare(); review = self.review(packet); review['samples'][0]['gaze'] = 'down'
        with self.assertRaisesRegex(ValueError, 'Nonvisible eyes'): field.validate_review(review, packet)

    def test_nonvisible_face_cannot_be_given_known_head_direction(self):
        packet, _ = self.prepare(); review = self.review(packet); review['samples'][0]['head']['pitch'] = 'down'
        with self.assertRaisesRegex(ValueError, 'Nonvisible face'): field.validate_review(review, packet)

    def test_known_study_is_not_overwritten_when_only_hands_are_visible(self):
        packet, _ = self.prepare(); review = self.review(packet); row = review['samples'][0]
        row.update(study_visual_support='yes', reason='Fixture assertion of visible writing contact')
        row['visibility'].update(hands='visible', book='visible', eyes='out_of_frame', face='out_of_frame')
        result = field.validate_review(review, packet)
        self.assertEqual(result[row['reviewId']]['study_visual_support'], 'yes')

    def test_agent_or_missing_independence_is_not_field_human_evidence(self):
        packet, _ = self.prepare(); review = self.review(packet); field_packet = {**packet, 'mode': 'field'}
        with self.assertRaisesRegex(ValueError, 'Agent labels'): field.validate_review(review, field_packet)
        review['reviewer']['kind'] = 'human'
        with self.assertRaisesRegex(ValueError, 'independent review'): field.validate_review(review, field_packet)

    def test_review_timestamp_cannot_predate_packet(self):
        packet, _ = self.prepare(); review = self.review(packet); review['completedAtUtc'] = '2001-01-01T00:00:00+00:00'
        with self.assertRaisesRegex(ValueError, 'after packet'): field.validate_review(review, packet)

    def test_conflicting_reviews_keep_cohort_and_require_adjudication(self):
        packet, path = self.prepare(); a = self.review(packet, 'a'); b = self.review(packet, 'b')
        b['samples'][0]['study_visual_support'] = 'yes'
        ap, bp = self.root/'a.json', self.root/'b.json'; self.write(ap,a); self.write(bp,b)
        result = field.finalize(path, [ap,bp], self.root/'pending')
        self.assertEqual(result['status'], 'needs-adjudication'); self.assertEqual(result['plannedImages'], 3)
        self.assertEqual(result['excludedPhotos'], 0); self.assertFalse((self.root/'pending/manifest.json').exists())
        cp = self.root/'c.json'; c = self.review(packet, 'c'); self.write(cp,c)
        final = field.finalize(path, [ap,bp], self.root/'resolved', adjudication_path=cp)
        self.assertEqual(len(final['samples']), 3); self.assertEqual(final['conflictCount'], 1)
        self.assertEqual(sum(r['adjudicated'] for r in final['samples']), 1)
        self.assertTrue(all(not r['humanReviewed'] for r in final['samples']))
        self.assertTrue(all(not r['exposure']['eligibleForIndependentFinalTest'] for r in final['samples']))

    def test_same_reviewer_cannot_masquerade_as_two_independent_reviews(self):
        packet, path = self.prepare(); ap = self.root/'a.json'; self.write(ap,self.review(packet))
        with self.assertRaisesRegex(ValueError, 'Duplicate reviewer'): field.finalize(path,[ap,ap],self.root/'out')

    def test_unreviewed_packet_and_fixture_never_claim_operational_ready(self):
        packet, path = self.prepare()
        with self.assertRaisesRegex(ValueError, 'At least one'): field.finalize(path,[],self.root/'missing')
        ap = self.root/'a.json'; self.write(ap,self.review(packet))
        result = field.finalize(path,[ap],self.root/'out')
        for key in ('modelInferencePerformed','reviewerIdentityAuthenticated','sourceOriginIndependentlyVerified','independentHumanEvaluation','operationalReady'):
            self.assertIs(result[key],False)


if __name__ == '__main__':
    unittest.main()
