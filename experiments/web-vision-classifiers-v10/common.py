"""Reuse pinned normalization, with all v10 artifacts isolated."""
import importlib.util
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('v9_common',ROOT/'experiments/web-vision-classifiers-v9/common.py')
previous=importlib.util.module_from_spec(spec);spec.loader.exec_module(previous)
from_base=('hashlib','json','math','np','torch','nn','AXES','core','old','load_v7','v7_features','tensor','read','save','sha','record','now','summarize','predict','old_predict')
globals().update({k:getattr(previous,k) for k in from_base})
V7=previous.V7;V8=previous.V8;V9=ROOT/'.local/vision-classifiers-v9';BASE=ROOT/'.local/vision-classifiers-v10'
