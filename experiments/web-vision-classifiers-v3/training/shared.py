"""Explicit read-only lineage to tested v2 numerical and training functions."""

import importlib
import sys
from pathlib import Path

sys.dont_write_bytecode = True
ROOT = Path(__file__).resolve().parents[3]
V2 = ROOT / "experiments/web-vision-classifiers-v2/training"
sys.path.insert(0, str(V2))
core = importlib.import_module("core")
training = importlib.import_module("train")
if Path(core.__file__).resolve() != V2 / "core.py" or Path(training.__file__).resolve() != V2 / "train.py":
    raise RuntimeError("Unexpected v2 import resolution")
