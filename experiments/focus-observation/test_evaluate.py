import unittest

import numpy as np

from evaluate import assert_feature_compatibility, assert_unseen, legacy_baseline


class EvaluationTests(unittest.TestCase):
    def test_feature_encoder_and_preprocessing_must_match_not_only_width(self):
        pipeline = {"kind": "frozen-image-encoder", "modelSha256": "original",
                    "preprocessing": {"size": 224, "view": "full"}}
        index = {"featureDimension": 512, "featurePipeline": pipeline}
        assert_feature_compatibility(index, index, 512)
        for altered in [{**index, "featureDimension": 7680},
                        {**index, "featurePipeline": {**pipeline, "modelSha256": "other"}},
                        {**index, "featurePipeline": {**pipeline, "preprocessing": {"size": 224, "view": "roi"}}},
                        {"featureDimension": 512}]:
            with self.assertRaises(ValueError):
                assert_feature_compatibility(index, altered, 512)

    def test_historical_cache_identity_is_only_supported_for_original_width(self):
        assert_feature_compatibility({"featureDimension": 7680}, {"featureDimension": 7680}, 7680)
        with self.assertRaisesRegex(ValueError, "identity"):
            assert_feature_compatibility({"featureDimension": 512}, {"featureDimension": 512}, 512)

    def test_new_crop_of_same_board_is_not_a_new_test(self):
        prior = [{"sampleId": "train", "sha256": "a", "boardSha256": "board"}]
        test = [{"sampleId": "new-crop", "sha256": "b", "boardSha256": "board",
                 "exposure": {"eligibleForIndependentFinalTest": True}}]
        with self.assertRaisesRegex(ValueError, "boardSha256"):
            assert_unseen(prior, test)

    def test_exposed_input_is_rejected_even_without_identity_overlap(self):
        with self.assertRaisesRegex(ValueError, "previously unexposed"):
            assert_unseen([], [{"sampleId": "new", "exposure": {"eligibleForIndependentFinalTest": False}}])

    def test_new_group_is_accepted(self):
        assert_unseen([{"sampleId": "old", "groupId": "a"}],
                      [{"sampleId": "new", "groupId": "b", "exposure": {"eligibleForIndependentFinalTest": True}}])

    def test_diagnostic_allows_exposed_manifest_but_does_not_hide_development_overlap(self):
        row = {"sampleId": "test", "groupId": "b", "exposure": {"eligibleForIndependentFinalTest": False}}
        assert_unseen([], [row], diagnostic=True)
        with self.assertRaisesRegex(ValueError, 'groupId'):
            assert_unseen([{"groupId": "b"}], [row], diagnostic=True)

    def test_baseline_does_not_turn_absence_or_unknown_phone_purpose_into_study(self):
        def row(person, phone, reading, rest):
            return {"aPredictions": {"person_visible": person, "phone_interaction": phone,
                    "reading_or_writing": reading, "desk_resting": rest}}
        p = legacy_baseline([row("no", "no", "yes", "no"), row("yes", "yes", "yes", "no"),
                             row("yes", "no", "yes", "no"), row("yes", "no", "yes", "yes")])
        np.testing.assert_array_equal(p.argmax(1), [2, 2, 1, 0])


if __name__ == "__main__":
    unittest.main()
