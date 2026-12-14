"""Frozen face geometry as image context, never target identity or gaze truth.

All detections are area-sorted into four slots. No detection is assigned to the
student. A background-only face is therefore not a usable gaze observation by
itself. Target labels still come from separate pixel review of the whole image.
"""
from __future__ import annotations

import numpy as np

from features import read

GEOMETRY_VERSION = "face-context-478-v1"
MAX_FACES = 4
FACE_DIM = 1+6+478*3+1+16
DIM = 2+MAX_FACES*FACE_DIM
COMPACT_FACE_DIM = 1+6+1+9
COMPACT_DIM = 2+MAX_FACES*COMPACT_FACE_DIM
MODEL_SHA256 = "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff"


def vector(row, representation="dense"):
    if representation not in ("dense", "compact"):
        raise ValueError("Unknown geometry representation")
    result = np.zeros(DIM, dtype=np.float32)
    if row.get("status") not in ("ok", "failed"):
        raise ValueError("Invalid geometry status")
    faces = row.get("faces")
    if not isinstance(faces, list) or len(faces) > MAX_FACES:
        raise ValueError("Invalid geometry faces")
    if row["status"] == "failed":
        if faces:
            raise ValueError("Failed inference cannot contain faces")
        return result if representation == "dense" else np.zeros(COMPACT_DIM, dtype=np.float32)
    if row.get("width", 0) <= 0 or row.get("height", 0) <= 0:
        raise ValueError("Invalid image dimensions")
    result[0], result[1] = 1, len(faces)/MAX_FACES
    parsed = []
    for face in faces:
        points = np.asarray(face["landmarks"], dtype=np.float32)
        if points.shape != (478, 3) or not np.isfinite(points).all():
            raise ValueError("Invalid landmarks")
        lo, hi = points.min(0), points.max(0)
        extent = hi-lo
        # Use the normalized-image box width for all three axes. z uses x scale.
        # Clipping bounds numeric instability; it is not a confidence estimate.
        scale = max(float(extent[0]), float(extent[1]), 1e-5)
        local = np.clip((points-(lo+hi)/2)/scale, -4, 4)
        transform = face.get("transform")
        matrix = np.zeros(16, dtype=np.float32)
        if transform is not None:
            matrix = np.asarray(transform.get("data"), dtype=np.float32)
            if transform.get("rows") != 4 or transform.get("columns") != 4 or matrix.shape != (16,) or not np.isfinite(matrix).all():
                raise ValueError("Invalid transform")
        values = np.concatenate(([1.], (lo+hi)/2, extent, local.reshape(-1),
                                 [float(transform is not None)], matrix))
        parsed.append((float(extent[0]*extent[1]), float(lo[0]), values))
    for slot, (_, _, values) in enumerate(sorted(parsed, key=lambda p: (-p[0], p[1]))):
        result[2+slot*FACE_DIM:2+(slot+1)*FACE_DIM] = values
    if not np.isfinite(result).all():
        raise ValueError("Non-finite geometry features")
    if representation == "compact":
        compact = np.zeros(COMPACT_DIM, dtype=np.float32)
        compact[:2] = result[:2]
        for slot in range(MAX_FACES):
            start = 2+slot*FACE_DIM
            face_values = result[start:start+FACE_DIM]
            matrix = face_values[-16:].reshape(4, 4)[:3, :3]
            # The 3x3 block is a feature, not an Euler-angle/gaze label. Its
            # Frobenius normalization removes uniform scale regardless of layout.
            rotation = matrix/max(float(np.linalg.norm(matrix)/np.sqrt(3)), 1e-5)
            values = np.concatenate((face_values[:7], face_values[-17:-16], rotation.reshape(-1)))
            offset = 2+slot*COMPACT_FACE_DIM
            compact[offset:offset+COMPACT_FACE_DIM] = values
        return compact
    return result


def load_geometry(path, rows, representation="dense"):
    data = read(path)
    sources = data.get("source", {})
    models = [value for name, value in sources.items() if name.endswith("/face_landmarker.task")]
    if models != [MODEL_SHA256]:
        raise ValueError("Geometry model identity mismatch")
    if data.get("delegate") != "CPU" or data.get("inferenceOrder") != "serial":
        raise ValueError("Unexpected extraction configuration")
    entries = data.get("rows", [])
    by_id = {row["sampleId"]: row for row in entries}
    if len(by_id) != len(entries):
        raise ValueError("Duplicate geometry sample")
    result = []
    for row in rows:
        entry = by_id.get(row["sampleId"])
        if entry is None or entry["sha256"] != row["sha256"]:
            raise ValueError("Image/geometry identity mismatch")
        result.append(vector(entry, representation))
    return np.stack(result), {"version": GEOMETRY_VERSION, "representation": representation,
          "dimensions": DIM if representation == "dense" else COMPACT_DIM,
          "modelSha256": MODEL_SHA256, "targetAssignment": "none; all detected faces are context",
          "noGazeTruth": True}
