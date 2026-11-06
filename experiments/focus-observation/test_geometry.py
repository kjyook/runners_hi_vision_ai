import json
from pathlib import Path
import tempfile
import unittest

import numpy as np

from geometry import DIM, COMPACT_DIM, MODEL_SHA256, load_geometry, vector


def face(size=.2, x=.5):
    points = np.zeros((478, 3), dtype=np.float32)
    points[:, 0] = np.linspace(x-size/2, x+size/2, 478)
    points[:, 1] = np.linspace(.3, .3+size, 478)
    return {"landmarks": points.tolist(), "transform": None}


def row(faces=None):
    return {"sampleId": "one", "sha256": "pixels", "status": "ok", "width": 200,
            "height": 100, "faces": [] if faces is None else faces}


class GeometryTests(unittest.TestCase):
    def test_no_detection_and_failed_detection_are_distinct(self):
        good, failed = vector(row()), vector({**row(), "status": "failed"})
        self.assertEqual(good.shape, (DIM,))
        self.assertEqual(good[0], 1)
        self.assertEqual(failed.sum(), 0)
        self.assertEqual(good[1:].sum(), 0)
        self.assertEqual(vector({**row(), "status": "failed"}, "compact").shape, (COMPACT_DIM,))

    def test_all_faces_are_context_not_first_detection_target(self):
        a, b = face(.2), face(.4, .7)
        np.testing.assert_array_equal(vector(row([a, b])), vector(row([b, a])))
        self.assertEqual(vector(row([a, b]))[1], .5)

    def test_compact_matrix_features_do_not_depend_on_uniform_scale(self):
        a = face(); b = face()
        a["transform"] = {"rows": 4, "columns": 4, "data": np.eye(4).reshape(-1).tolist()}
        b["transform"] = {"rows": 4, "columns": 4, "data": (np.eye(4)*2).reshape(-1).tolist()}
        aa, bb = vector(row([a]), "compact"), vector(row([b]), "compact")
        self.assertEqual(aa.shape, (COMPACT_DIM,))
        np.testing.assert_allclose(aa, bb)
        self.assertTrue(np.isfinite(vector(row([face()]), "compact")).all())

    def test_invalid_or_stale_result_rejected(self):
        for bad in [{**row([face()]), "status": "failed"}, row([face()]*5),
                    row([{"landmarks": [[0, 0, 0]]}]), {**row(), "width": 0}]:
            with self.assertRaises(ValueError):
                vector(bad)
        a = face(); a["landmarks"][0][0] = float("nan")
        with self.assertRaises(ValueError):
            vector(row([a]))

    def test_loader_checks_model_and_image_hashes_and_duplicate_rows(self):
        data = {"source": {"/x/face_landmarker.task": MODEL_SHA256}, "delegate": "CPU",
                "inferenceOrder": "serial", "rows": [row()]}
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"result.json"
            path.write_text(json.dumps(data))
            values, info = load_geometry(path, [row()])
            self.assertEqual(values.shape, (1, DIM))
            self.assertTrue(info["noGazeTruth"])
            with self.assertRaises(ValueError):
                load_geometry(path, [{**row(), "sha256": "new"}])
            data["rows"].append(row()); path.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "Duplicate"):
                load_geometry(path, [row()])
            data["rows"] = [row()]; data["source"] = {}; path.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "model identity"):
                load_geometry(path, [row()])


if __name__ == "__main__":
    unittest.main()
