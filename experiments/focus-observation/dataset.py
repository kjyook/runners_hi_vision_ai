"""Audit previously exposed images and partition them for focus-model development.

This module never infers focus labels from legacy labels, model predictions, or
generation prompts.  Its output deliberately contains no sealed final test set.
Only Python's standard library and Pillow are required.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from functools import lru_cache
import hashlib
import json
from pathlib import Path
from typing import Any

from PIL import Image


SPLITS = ("train", "model-selection", "calibration")
DEFAULT_SEED = "focus-development-v1-20261102"
LINEAGE_KEYS = {
    "sampleId": "sample",
    "parentSampleId": "sample",
    "sourceSampleId": "sample",
    "originalSampleId": "sample",
    "sha256": "file",
    "parentSha256": "file",
    "sourceSha256": "file",
    "sourceImageSha256": "file",
    "originalSha256": "file",
    "decodedRgbSha256": "rgb",
    "boardSha256": "board",
    "sourceBoardSha256": "board",
    "groupId": "group",
    "familyId": "family",
}


class AuditError(ValueError):
    """Input provenance or content does not match its recorded identity."""


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def file_sha(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def rgb_sha(image: Image.Image) -> str:
    rgb = image.convert("RGB")
    prefix = f"RGB:{rgb.width}x{rgb.height}:".encode()
    return sha256(prefix + rgb.tobytes())


def load_sources(paths: list[Path]) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    rows: list[dict[str, Any]] = []
    sources = []
    ids: set[str] = set()
    for path in paths:
        raw = path.read_bytes()
        document = json.loads(raw)
        samples = document["samples"] if isinstance(document, dict) else document
        if not isinstance(samples, list):
            raise AuditError(f"Expected samples list: {path}")
        sources.append({"path": str(path.resolve()), "sha256": sha256(raw), "rows": len(samples)})
        for original in samples:
            row = dict(original)
            sample_id = row.get("sampleId")
            if not isinstance(sample_id, str) or not sample_id or sample_id in ids:
                raise AuditError(f"Missing or duplicate sample ID: {sample_id}")
            ids.add(sample_id)
            row["_sourceManifest"] = str(path.resolve())
            rows.append(row)
    if not rows:
        raise AuditError("No source samples")
    return rows, sources


def lineage_tokens(row: dict[str, Any]) -> set[tuple[str, str]]:
    tokens = set()
    for key, namespace in LINEAGE_KEYS.items():
        value = row.get(key)
        if isinstance(value, str) and value:
            tokens.add((namespace, value))
    if row.get("path"):
        tokens.add(("path", str(Path(row["path"]).resolve())))
    return tokens


def connected_components(rows: list[dict[str, Any]]) -> list[list[dict[str, Any]]]:
    """Keep transitive family/board/original/exact-content links together."""
    parent = list(range(len(rows)))

    def root(index: int) -> int:
        while index != parent[index]:
            parent[index] = parent[parent[index]]
            index = parent[index]
        return index

    def union(left: int, right: int) -> None:
        a, b = root(left), root(right)
        if a != b:
            parent[max(a, b)] = min(a, b)

    seen: dict[tuple[str, str], int] = {}
    for index, row in enumerate(rows):
        for token in lineage_tokens(row):
            if token in seen:
                union(index, seen[token])
            else:
                seen[token] = index
    components: dict[int, list[dict[str, Any]]] = defaultdict(list)
    for index, row in enumerate(rows):
        components[root(index)].append(row)
    return sorted(
        (sorted(group, key=lambda row: row["sampleId"]) for group in components.values()),
        key=lambda group: group[0]["sampleId"],
    )


def component_id(group: list[dict[str, Any]]) -> str:
    payload = "\n".join(sorted(row["sampleId"] for row in group)).encode()
    return "component-" + sha256(payload)[:20]


def development_partitions(rows: list[dict[str, Any]], seed: str = DEFAULT_SEED) -> dict[str, tuple[str, str]]:
    """Assign whole components by a seeded order; target 70/15/15 by rows.

    Component midpoints determine boundaries, so a component is never split to
    force an exact sample ratio. Adding data requires a new sealed manifest.
    """
    groups = connected_components(rows)
    groups.sort(key=lambda group: sha256((seed + ":" + component_id(group)).encode()))
    assignments = {}
    consumed = 0
    for group in groups:
        midpoint = (consumed + len(group) / 2) / len(rows)
        split = SPLITS[0] if midpoint < 0.70 else SPLITS[1] if midpoint < 0.85 else SPLITS[2]
        identity = component_id(group)
        for row in group:
            assignments[row["sampleId"]] = (split, identity)
        consumed += len(group)
    return assignments


def audit_partitions(rows: list[dict[str, Any]], assignments: dict[str, tuple[str, str]]) -> None:
    if set(assignments) != {row["sampleId"] for row in rows}:
        raise AuditError("Partition must cover every input exactly once")
    token_splits: dict[tuple[str, str], str] = {}
    for row in rows:
        split, _ = assignments[row["sampleId"]]
        if split not in SPLITS:
            raise AuditError("Previously exposed inputs cannot become a sealed final test")
        for token in lineage_tokens(row):
            if token in token_splits and token_splits[token] != split:
                raise AuditError(f"Split leakage through {token[0]}: {token[1]}")
            token_splits[token] = split


def audit_image(row: dict[str, Any]) -> dict[str, Any]:
    path = Path(row["path"])
    actual_file_sha = file_sha(path)
    if not row.get("sha256") or row["sha256"] != actual_file_sha:
        raise AuditError(f"File SHA mismatch: {row['sampleId']}")
    with Image.open(path) as image:
        actual_rgb_sha = rgb_sha(image)
        size = list(image.size)
    if not row.get("decodedRgbSha256") or row["decodedRgbSha256"] != actual_rgb_sha:
        raise AuditError(f"Decoded RGB SHA mismatch: {row['sampleId']}")
    return {"sha256": actual_file_sha, "decodedRgbSha256": actual_rgb_sha, "size": size}


def board_index(repository: Path) -> dict[str, list[str]]:
    index: dict[str, list[str]] = defaultdict(list)
    for path in sorted(repository.glob(".local/vision-classifiers-v*/dataset/boards/*")):
        if path.is_file() and path.suffix.lower() in {".png", ".jpg", ".jpeg", ".webp"}:
            index[file_sha(path)].append(str(path.resolve()))
    return dict(index)


@lru_cache(maxsize=8)
def read_board(path: str) -> Image.Image:
    with Image.open(path) as image:
        return image.convert("RGB")


def board_identity(row: dict[str, Any]) -> str | None:
    return row.get("boardSha256") or row.get("sourceBoardSha256")


def audit_board_crop(row: dict[str, Any], paths_by_hash: dict[str, list[str]]) -> str | None:
    digest = board_identity(row)
    candidates = paths_by_hash.get(digest, [])
    if not candidates:
        return None
    path = candidates[0]
    box = row.get("extractionBox")
    if not isinstance(box, list) or len(box) != 4 or not all(isinstance(x, int) for x in box):
        raise AuditError(f"Missing extraction box: {row['sampleId']}")
    board = read_board(path)
    left, top, right, bottom = box
    if not (0 <= left < right <= board.width and 0 <= top < bottom <= board.height):
        raise AuditError(f"Out-of-bounds extraction box: {row['sampleId']}")
    # This is an in-memory provenance comparison; no image is changed or saved.
    if rgb_sha(board.crop(box)) != row["decodedRgbSha256"]:
        raise AuditError(f"Board crop differs from sample: {row['sampleId']}")
    return path


def manifest_sample(row: dict[str, Any], assignment: tuple[str, str], board_path: str | None) -> dict[str, Any]:
    split, component = assignment
    sample = {
        "sampleId": row["sampleId"],
        "path": str(Path(row["path"]).resolve()),
        "sha256": row["sha256"],
        "decodedRgbSha256": row["decodedRgbSha256"],
        "split": split,
        "componentId": component,
        "groupId": row.get("groupId"),
        "boardSha256": board_identity(row),
        "boardPath": board_path,
        "extractionBox": row.get("extractionBox"),
        "scenario": row.get("scenario"),
        "existingLabels": row.get("labels", {}),
        "existingObservable": row.get("observable", {}),
        "existingInspectionNotes": row.get("inspectionNotes"),
        "focusLabels": {"status": "pending", "study_visual_support": None},
        "eligibleForFocusTraining": False,
        "humanReviewed": False,
        "exposure": {
            "previouslyExposedToExistingModelDevelopment": True,
            "eligibleForIndependentFinalTest": False,
            "sourceManifest": row.get("_sourceManifest"),
            "v15Split": row.get("split"),
            "trainingRole": row.get("trainingRole"),
            "olderSplitHistory": {k: v for k, v in row.items() if k.startswith("original") and "Split" in k or k == "sourceSplit"},
            "legacyLabelSource": row.get("labelSource"),
            "legacyHumanReviewed": row.get("humanReviewed", False),
        },
    }
    sample.update({key: row[key] for key in LINEAGE_KEYS if key in row and key not in sample})
    return sample


def pilot_review_plan(samples: list[dict[str, Any]], boards_per_split: int = 4) -> dict[str, Any]:
    """Choose existing boards for manual review, without assigning any labels."""
    by_board: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for sample in samples:
        if sample["boardPath"]:
            by_board[sample["boardSha256"]].append(sample)
    plan = []
    for split in SPLITS:
        candidates = {digest: rows for digest, rows in by_board.items() if rows[0]["split"] == split}
        covered: Counter[str] = Counter()
        for _ in range(min(boards_per_split, len(candidates))):
            digest, rows = min(candidates.items(), key=lambda item: (
                -sum(1.0 / (1 + covered[scenario]) for scenario in {r["scenario"] for r in item[1]}),
                item[0],
            ))
            rows.sort(key=lambda r: (r["extractionBox"][1], r["extractionBox"][0], r["sampleId"]))
            plan.append({
                "reviewOrder": len(plan) + 1,
                "split": split,
                "boardPath": rows[0]["boardPath"],
                "boardSha256": digest,
                "componentId": rows[0]["componentId"],
                "scenarios": dict(sorted(Counter(r["scenario"] for r in rows).items())),
                "cellsInReadingOrder": [{k: r[k] for k in ("sampleId", "path", "extractionBox", "scenario", "existingLabels", "existingObservable", "existingInspectionNotes")} for r in rows],
            })
            covered.update({r["scenario"] for r in rows})
            del candidates[digest]
    return {
        "purpose": "Pilot direct-pixel annotation queue; not a labelled or final-test dataset",
        "labelPolicy": "Existing labels and scenario names are context only. Inspect pixels before assigning new labels.",
        "boards": plan,
    }


def write_immutable_json_bundle(output: Path, documents: dict[str, Any]) -> None:
    """Refuse to silently change a manifest already consumed by training."""
    rendered = {name: json.dumps(data, ensure_ascii=False, indent=2) + "\n" for name, data in documents.items()}
    for name, text in rendered.items():
        path = output / name
        if path.exists() and path.read_text() != text:
            raise AuditError(f"Existing inventory differs; choose a new output/version: {path}")
    output.mkdir(parents=True, exist_ok=True)
    for name, text in rendered.items():
        path = output / name
        if not path.exists():
            path.write_text(text)


def build_inventory(repository: Path, source_paths: list[Path], output: Path, seed: str = DEFAULT_SEED) -> dict[str, Any]:
    rows, sources = load_sources(source_paths)
    paths_by_hash = board_index(repository)
    assignments = development_partitions(rows, seed)
    audit_partitions(rows, assignments)
    samples = []
    missing_boards = []
    for row in sorted(rows, key=lambda r: r["sampleId"]):
        audit_image(row)
        board_path = audit_board_crop(row, paths_by_hash)
        if board_path is None:
            missing_boards.append(row["sampleId"])
        samples.append(manifest_sample(row, assignments[row["sampleId"]], board_path))
    for source in sources:
        if file_sha(Path(source["path"])) != source["sha256"]:
            raise AuditError(f"Source changed during audit: {source['path']}")
    manifest = {
        "schemaVersion": 1,
        "labelSchemaVersion": "focus-pending-v1",
        "partitionVersion": "connected-components-development-v1",
        "seed": seed,
        "sources": sources,
        "exposureNotice": "All inputs were exposed to prior v15 training, validation, or published evaluation. None is an independent final test.",
        "splitPurpose": "Development for a separately trained model; model A exposure remains a confound in fusion evaluation.",
        "samples": samples,
    }
    summary = {
        "inputRows": len(rows),
        "uniqueFileSha256": len({r["sha256"] for r in rows}),
        "uniqueDecodedRgbSha256": len({r["decodedRgbSha256"] for r in rows}),
        "components": len({component for _, component in assignments.values()}),
        "largestComponentRows": max((len(c) for c in connected_components(rows)), default=0),
        "splitRows": dict(sorted(Counter(r["split"] for r in samples).items())),
        "splitComponents": {s: len({r["componentId"] for r in samples if r["split"] == s}) for s in SPLITS},
        "sourceV15Splits": dict(sorted(Counter(r["split"] for r in rows).items())),
        "scenarioRows": dict(sorted(Counter(r["scenario"] for r in samples).items())),
        "fileAndDecodedHashMismatches": 0,
        "knownLineageSplitLeaks": 0,
        "verifiedBoardCropRows": len(rows) - len(missing_boards),
        "missingBoardSampleIds": missing_boards,
        "focusLabelledRows": 0,
        "eligibleForFocusTrainingRows": 0,
        "independentFinalTestRows": 0,
        "limitations": [
            "New focus, gaze, head-direction and part-visibility labels still require pixel review.",
            "No independent final test or real-student performance evidence is supplied.",
            "Known lineage and exact RGB duplicates are grouped. Unrecorded near-duplicates or recurrent synthetic identities still need review.",
            "Calibration is developmental: every source image was exposed to existing model A development.",
        ],
    }
    documents = {"manifest.json": manifest, "summary.json": summary, "pilot-review.json": pilot_review_plan(samples)}
    documents["artifact-hashes.json"] = {
        name: sha256((json.dumps(data, ensure_ascii=False, indent=2) + "\n").encode())
        for name, data in documents.items()
    }
    write_immutable_json_bundle(output, documents)
    return summary


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--source", type=Path, action="append")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--seed", default=DEFAULT_SEED)
    args = parser.parse_args()
    repository = args.repository.resolve()
    sources = args.source or [repository / ".local/vision-classifiers-v15/dataset" / name for name in ("trainval.json", "fresh-test.json")]
    output = args.output or repository / ".local/focus-observation-v1/inventory"
    print(json.dumps(build_inventory(repository, sources, output, args.seed), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
