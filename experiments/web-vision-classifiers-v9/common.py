"""Reuse immutable v8 image normalization while keeping all v9 state separate."""
import hashlib
import importlib.util
import json
import math
from datetime import datetime,timezone
from pathlib import Path
import numpy as np
import torch
from torch import nn

ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('v8_common',ROOT/'experiments/web-vision-classifiers-v8/common.py')
old=importlib.util.module_from_spec(spec);spec.loader.exec_module(old)
AXES=old.AXES;core=old.core;load_v7=old.load_v7;v7_features=old.v7_features;tensor=old.tensor
read=old.read;save=old.save;sha=old.sha;record=old.record;now=old.now;summarize=old.summarize
V7=old.V7;V8=ROOT/'.local/vision-classifiers-v8';BASE=ROOT/'.local/vision-classifiers-v9'

def predict(logits,gate=None,thresholds=None):
    values=np.asarray(logits,dtype=float)
    assert values.shape==(5,) and np.isfinite(values).all()
    result={a:'yes' if v>=0 else 'no' for a,v in zip(AXES,values)}
    if gate is not None:
        assert len(gate)==5 and all(math.isfinite(float(v)) for v in gate)
        for a,v in zip(AXES,gate):
            if float(v)<math.log(thresholds[a]/(1-thresholds[a])):result[a]='unknown'
    return result

def old_predict(logits,gate=None,thresholds=None):
    result=predict(logits,gate,thresholds)
    if gate is not None and result['person_visible']=='unknown':result=dict.fromkeys(AXES,'unknown')
    return result
