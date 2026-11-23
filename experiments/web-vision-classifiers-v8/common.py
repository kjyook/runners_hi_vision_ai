"""Shared, offline experiment primitives; no test labels enter predictions."""
import hashlib
import importlib.util
import json
import math
import sys
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
import torch
from PIL import Image, ImageEnhance, ImageOps
from torch import nn

ROOT=Path(__file__).resolve().parents[2]
BASE=ROOT/'.local/vision-classifiers-v8'
sys.dont_write_bytecode=True
sys.path.insert(0,str(ROOT/'experiments/web-vision-classifiers-v2/training'))
import core
AXES=core.AXES+['desk_resting']
ROI=(.15,0,.85,1)
V7=ROOT/'.local/vision-classifiers-v7/training/run1'

def now():return datetime.now(timezone.utc).isoformat()
def read(p):return json.loads(Path(p).read_text())
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def record(p):return {'path':str(Path(p).resolve()),'sha256':sha(p),'bytes':Path(p).stat().st_size}
def save(p,obj):
    p=Path(p);p.parent.mkdir(parents=True,exist_ok=True)
    with p.open('x') as f:json.dump(obj,f,ensure_ascii=False,indent=2,allow_nan=False)

def load_v7():
    spec=importlib.util.spec_from_file_location('v7_train',ROOT/'experiments/web-vision-classifiers-v7/train.py')
    mod=importlib.util.module_from_spec(spec);spec.loader.exec_module(mod)
    selection=read(V7/'selection.json')
    assert sha(V7/'v7-selected.pt')==selection['checkpoint']['sha256']
    assert sha(V7/'v7-selected.onnx')==selection['onnx']['sha256']
    baseline=mod.load_baseline();model=mod.FiveAxis(baseline,selection['kind'])
    state=torch.load(V7/'v7-selected.pt',map_location='cpu',weights_only=True)
    model.load_state_dict(state['state_dict']);return model.eval().requires_grad_(False)

def tensor(sample,view='full',augmentation=0):
    assert sha(sample['path'])==sample['sha256']
    with Image.open(sample['path']) as im:im=ImageOps.exif_transpose(im).convert('RGB')
    if view=='roi':im=im.crop((math.floor(im.width*.15),0,math.floor(im.width*.85),im.height))
    elif view!='full':raise ValueError(view)
    if augmentation==1:im=ImageOps.mirror(im)
    elif augmentation!=0:raise ValueError(augmentation)
    return torch.from_numpy(core.normalized_chw(core.bilinear_letterbox_rgb(np.asarray(im))))

def v7_features(model,x):
    b=model.baseline
    z=(b.encoder(x)-b.feature_mean)/b.feature_scale
    h=b.head[1](b.head[0](z))
    logits=torch.cat((b.head[2](h),model.desk(h)),dim=1)
    return z,logits

def extract(model,items):
    features=[];logits=[];proof=[]
    for start in range(0,len(items),16):
        batch=items[start:start+16]
        x=torch.stack([tensor(s,v,a) for s,v,a in batch])
        with torch.inference_mode():z,y=v7_features(model,x)
        features.append(z.numpy().copy());logits.append(y.numpy().copy())
        for (s,v,a),input in zip(batch,x):
            proof.append({'sampleId':s['sampleId'],'view':v,'augmentation':a,'inputSha256':hashlib.sha256(input.numpy().tobytes()).hexdigest()})
    return torch.from_numpy(np.concatenate(features)),torch.from_numpy(np.concatenate(logits)),proof

def observability(s,view):
    return s.get('roiObservable' if view=='roi' else 'observable',dict.fromkeys(AXES,None))

def summarize(rows,variant):
    results={}
    for axis in AXES:
        r=dict.fromkeys(['known','unknownTruth','correct','incorrect','abstained','tp','tn','fp','fn','positives','negatives','positiveAbstained','negativeAbstained',
                        'observableTotal','observableAccepted','unobservableTotal','unobservableRejected','unobservableAccepted'],0)
        for row in rows:
            truth=row['labels'][axis];pred=row['predictions'][variant][axis]
            obs=row['observableForVariant'][variant][axis]
            if obs is True:
                r['observableTotal']+=1;r['observableAccepted']+=pred!='unknown'
            elif obs is False:
                r['unobservableTotal']+=1;r['unobservableRejected']+=pred=='unknown';r['unobservableAccepted']+=pred!='unknown'
            if truth=='unknown':r['unknownTruth']+=1;continue
            r['known']+=1;r['positives' if truth=='yes' else 'negatives']+=1
            if pred=='unknown':
                r['abstained']+=1;r['positiveAbstained' if truth=='yes' else 'negativeAbstained']+=1;continue
            r['correct' if truth==pred else 'incorrect']+=1
            r[{('yes','yes'):'tp',('yes','no'):'fn',('no','yes'):'fp',('no','no'):'tn'}[(truth,pred)]]+=1
        assert r['known']==r['correct']+r['incorrect']+r['abstained']
        r['coverage']=r['observableAccepted']/r['observableTotal'] if r['observableTotal'] else None
        r['unobservableRejectRate']=r['unobservableRejected']/r['unobservableTotal'] if r['unobservableTotal'] else None
        results[axis]=r
    return results

def predictions(logits,gate=None,thresholds=None):
    out={a:'yes' if float(v)>=0 else 'no' for a,v in zip(AXES,logits)}
    if gate is not None:
        q=torch.sigmoid(torch.as_tensor(gate)).tolist()
        visible=[q[i]>=thresholds[a] for i,a in enumerate(AXES)]
        if not visible[0]:visible=[False]*5
        out={a:out[a] if visible[i] else 'unknown' for i,a in enumerate(AXES)}
    return out
