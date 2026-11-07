import unittest

from conditions import classify, summarize, validate_predictions


class ConditionTests(unittest.TestCase):
    def test_prediction_joins_require_complete_same_group_and_split(self):
        labels = [{'sampleId': x, 'componentId': 'g', 'split': 'train',
                   'study_visual_support': 'yes'} for x in ('a', 'b')]
        rows = [{'sampleId': r['sampleId'], 'componentId': 'g', 'split': 'train',
                 'truth': 'yes', 'variant': 'b'} for r in labels]
        self.assertEqual(set(validate_predictions(rows, labels)), {'a', 'b'})
        for bad in (rows[:1], rows + [{**rows[0], 'sampleId': 'extra'}]):
            with self.assertRaisesRegex(ValueError, 'sample sets'):
                validate_predictions(bad, labels)
        for override in ({'componentId': 'different'}, {'split': 'calibration'},
                         {'truth': 'no'}, {'split': 'sealed-test'}):
            with self.assertRaisesRegex(ValueError, 'identity mismatch'):
                validate_predictions([{**rows[0], **override}, rows[1]], labels)
        with self.assertRaisesRegex(ValueError, 'Duplicate saved'):
            validate_predictions(rows + [rows[0]], labels)
        with self.assertRaisesRegex(ValueError, 'Empty'):
            validate_predictions([], labels)

    def test_missing_tags_are_not_silently_normal_or_passed(self):
        r = summarize([{'sampleId':'s','componentId':'g','truth':'unknown', 'prediction':'unknown',
                        'probabilities':[.1,.1,.8],'review':{}}])
        self.assertEqual(len(r['missingConditions']),10)
        self.assertEqual(r['unclassifiedSampleIds'],['s'])
        ordinary=r['conditionReports']['ordinary_upper_body']
        self.assertEqual(ordinary['evidenceStatus'],'missing_condition_labels')
        self.assertIsNone(ordinary['metrics']['selectiveAccuracy'])

    def test_face_occlusion_does_not_imply_eye_occlusion(self):
        tags,_=classify({'partialBodyConditions':['face_occluded_by_book'], 'visibility':{'eyes':'visible'}})
        self.assertNotIn('eye_occlusion',tags)
        tags,_=classify({'partialBodyConditions':[], 'visibility':{'eyes':'occluded'}})
        self.assertIn('eye_occlusion',tags)

    def test_empty_seat_and_background_are_not_a_partial_target(self):
        tags,_=classify({'applicable':False,'partialBodyConditions':['empty_seat','background_person',
                       'foreground_partial_with_background_person'],'visibility':{'eyes':'out_of_frame'}})
        self.assertEqual(tags,{'empty_seat'})
        tags,_=classify({'applicable':True,'partialBodyConditions':['torso_only','background_person']})
        self.assertIn('foreground_partial_with_background_person',tags)

    def test_partial_union_deduplicates_and_keeps_deferred_probability_error(self):
        rows=[{'sampleId':'a','componentId':'g','truth':'no','prediction':'unknown',
               'probabilities':[.01,.98,.01],'review':{'partialBodyConditions':['head_out_of_frame','hands_and_desk_only']}},
              {'sampleId':'b','componentId':'g','truth':'yes','prediction':'yes',
               'probabilities':[.01,.98,.01],'review':{'partialBodyConditions':['hands_and_desk_only']}}]
        r=summarize(rows)['conditionReports']['partial_body_union']
        self.assertEqual(r['samples'],2)
        self.assertEqual(r['groups'],1)
        self.assertEqual(r['metrics']['selectedKnown'],1)
        self.assertEqual(r['metrics']['knownBinaryRows'],2)
        self.assertGreater(r['metrics']['knownBinaryBrier'],.4)
        self.assertEqual(r['evidenceStatus'],'denominators_below_50')

    def test_unknown_tag_and_inconsistent_decision_are_not_hidden(self):
        tags,other=classify({'partialBodyConditions':['unreviewed-new-condition']})
        self.assertEqual(tags,set());self.assertEqual(other,{'unreviewed-new-condition'})
        with self.assertRaisesRegex(ValueError,'class order'):
            summarize([{'sampleId':'a','componentId':'g','truth':'no','prediction':'no',
                        'probabilities':[.01,.98,.01],'review':{}}])


if __name__ == '__main__':
    unittest.main()
