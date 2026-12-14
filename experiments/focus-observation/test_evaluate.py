from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest

import numpy as np
from PIL import Image

from dataset import rgb_sha
from evaluate import assert_feature_compatibility, assert_unseen, legacy_baseline, run
from features import sha, write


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

    def test_different_file_and_group_cannot_reuse_original_source(self):
        prior = [{"sampleId": "train", "sha256": "original", "groupId": "train-group"}]
        held_out = {"sampleId": "test", "sha256": "crop", "groupId": "test-group",
                    "exposure": {"eligibleForIndependentFinalTest": True}}
        for alias in ("originalSha256", "sourceImageSha256"):
            with self.subTest(alias=alias), self.assertRaisesRegex(ValueError, "Evaluation lineage overlap"):
                assert_unseen(prior, [{**held_out, alias: "original"}])

    def test_run_rejects_lossless_reencoding_from_pinned_inventory(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            training, cache = root/"training", root/"cache"
            training.mkdir()
            cache.mkdir()
            original, reencoded = root/"original.png", root/"reencoded.png"
            image = Image.new("RGB", (8, 8), (25, 85, 200))
            image.save(original, compress_level=0)
            image.save(reencoded, compress_level=9)
            self.assertNotEqual(sha(original), sha(reencoded))
            prior = {"sampleId": "train", "sha256": sha(original), "groupId": "train-group"}
            held_out = {"sampleId": "test", "sha256": sha(reencoded), "path": str(reencoded), "groupId": "test-group",
                        "decodedRgbSha256": rgb_sha(image),
                        "exposure": {"eligibleForIndependentFinalTest": True}}
            inventory, index, manifest = root/"inventory.json", root/"index.json", root/"evaluation.json"
            write(inventory, {"samples": [{**prior, "decodedRgbSha256": rgb_sha(image)}]})
            write(index, {"rows": [prior]})
            write(manifest, {"samples": [held_out]})
            write(cache/"index.json", {})
            write(training/"result.json", {})
            write(training/"pre-fit.json", {"inventory": {"path": str(inventory), "sha256": sha(inventory)},
                                            "featureIndex": {"path": str(index), "sha256": sha(index)}})
            args = SimpleNamespace(training=training, manifest=manifest, cache=cache,
                                   out=root/"output", diagnostic=False)
            with self.assertRaisesRegex(ValueError, "decodedRgbSha256"):
                run(args)
            self.assertFalse((args.out/"before-inference.json").exists())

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
