"""Train an additive desk-resting output; never update the v6 decision path."""
import argparse
import copy
import hashlib
import json
import os
import signal
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
import onnx
import torch
from torch import nn
from torch.nn import functional as F

ROOT = Path(__file__).resolve().parents[2]
sys.dont_write_bytecode = True
sys.path.insert(0, str(ROOT / 'experiments/web-vision-classifiers-v2/training'))
import core

BASE = ROOT / '.local/vision-classifiers-v7'
V6 = ROOT / '.local/vision-classifiers-v6/resume-2026-10-13/training/run2'
CHECKPOINT = V6 / 'checkpoints/v6-t0-eff1.pt'
ONNX_BASELINE = V6 / 'export/v6-t0-eff1.onnx'
AXES = core.AXES + ['desk_resting']
STOP = False


def now(): return datetime.now(timezone.utc).isoformat()
def sha(path): return hashlib.sha256(Path(path).read_bytes()).hexdigest()
def record(path): return {'path': str(Path(path).resolve()), 'sha256': sha(path), 'bytes': Path(path).stat().st_size}
def save(path, data):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('x') as f: json.dump(data, f, ensure_ascii=False, indent=2, allow_nan=False)


def load_baseline():
    assert sha(CHECKPOINT) == 'eda5bfde1cd3b0aa5811dc700f589c917f7ac7cfe85715b6f0bdd01f6f55ba95'
    assert sha(ONNX_BASELINE) == '474ccc74d42a2e512d6f865d4f99c244cd49442997a95081121f0d4721bbabbd'
    with torch.serialization.safe_globals([torch.torch_version.TorchVersion]):
        checkpoint = torch.load(CHECKPOINT, map_location='cpu', weights_only=True)
    encoder, count, _ = core.encoder('efficientnet_b0')
    state = checkpoint['state_dict']
    model = core.ImageClassifier(encoder, core.make_head(count, 20261015), state['feature_mean'], state['feature_scale'], 1)
    model.load_state_dict(state, strict=True)
    return model.eval().requires_grad_(False)


class FiveAxis(nn.Module):
    def __init__(self, baseline, kind):
        super().__init__()
        self.baseline, self.kind = baseline, kind
        self.desk = nn.Linear(128 if kind == 'hidden128' else 1280, 1)

    def forward(self, images):
        normalized = (self.baseline.encoder(images) - self.baseline.feature_mean) / self.baseline.feature_scale
        hidden = self.baseline.head[1](self.baseline.head[0](normalized))
        old = self.baseline.head[2](hidden)
        new = self.desk(hidden if self.kind == 'hidden128' else normalized)
        return torch.cat([old, new], dim=1)


def verify_samples(samples):
    ids, hashes, groups = set(), set(), {}
    for s in samples:
        if s['sampleId'] in ids or s['sha256'] in hashes: raise ValueError('Duplicate sample')
        ids.add(s['sampleId']); hashes.add(s['sha256'])
        if groups.setdefault(s['groupId'], s['split']) != s['split']: raise ValueError('Family leakage')
        if sha(s['path']) != s['sha256']: raise ValueError('Image changed')
        if set(s['labels']) != set(AXES) or any(v not in ('yes','no','unknown') for v in s['labels'].values()):
            raise ValueError('Five explicit labels required')


def balanced_loss(logits, targets):
    p, n = targets == 1, targets == 0
    if not p.any() or not n.any(): raise ValueError('Both known classes required')
    loss = F.binary_cross_entropy_with_logits(logits, targets, reduction='none')
    return (loss[p].mean() + loss[n].mean()) / 2


def metrics(labels, scores, threshold):
    known = np.array([v != 'unknown' for v in labels])
    y = np.array([v == 'yes' for v in labels])[known]
    pred = np.asarray(scores)[known] >= threshold
    tp, tn = int((pred & y).sum()), int((~pred & ~y).sum())
    fp, fn = int((pred & ~y).sum()), int((~pred & y).sum())
    rec = tp/(tp+fn) if tp+fn else None
    spec = tn/(tn+fp) if tn+fp else None
    return {'known':int(known.sum()), 'unknown':int((~known).sum()), 'correct':tp+tn,
            'tp':tp,'tn':tn,'fp':fp,'fn':fn, 'recall':rec, 'specificity':spec,
            'precision':tp/(tp+fp) if tp+fp else None,
            'balancedAccuracy':(rec+spec)/2 if rec is not None and spec is not None else None,
            'threshold':float(threshold)}


def choose_threshold(labels, scores):
    options = [metrics(labels, scores, t/1000) for t in range(100,901,25)]
    return min(options, key=lambda x:(-x['balancedAccuracy'],abs(x['threshold']-.5),x['threshold']))


def features(model, samples, augment):
    rows, inputs, provenance = [], [], []
    for s in samples:
        for a in (range(4) if augment else [0]):
            x = core.image_tensor(s['path'],1,a)[0]
            inputs.append(x); rows.append(s)
            provenance.append({'sampleId':s['sampleId'],'augmentation':a,
                               'inputSha256':hashlib.sha256(x.numpy().tobytes()).hexdigest()})
    all_norm, all_hidden = [], []
    for start in range(0,len(inputs),16):
        with torch.inference_mode():
            normalized = (model.encoder(torch.stack(inputs[start:start+16]))-model.feature_mean)/model.feature_scale
            hidden = model.head[1](model.head[0](normalized))
        all_norm.append(normalized); all_hidden.append(hidden)
    return {'backbone1280':torch.cat(all_norm), 'hidden128':torch.cat(all_hidden)}, rows, provenance


def atomic_checkpoint(path, data):
    tmp = path.with_suffix('.tmp')
    with tmp.open('wb') as f:
        torch.save(data, f); f.flush(); os.fsync(f.fileno())
    os.replace(tmp,path)


def fit_candidate(kind, train, valid, train_rows, val_rows, out):
    global STOP
    torch.manual_seed(20261015)
    mask = torch.tensor([s['labels']['desk_resting']!='unknown' for s in train_rows])
    vmask = torch.tensor([s['labels']['desk_resting']!='unknown' for s in val_rows])
    x, vx = train[kind][mask].clone(), valid[kind][vmask].clone()
    y = torch.tensor([s['labels']['desk_resting']=='yes' for s in train_rows],dtype=torch.float32)[mask,None]
    vy = torch.tensor([s['labels']['desk_resting']=='yes' for s in val_rows],dtype=torch.float32)[vmask,None]
    mean, scale = x.mean(0), x.std(0,unbiased=False).clamp_min(1e-3)
    x, vx = (x-mean)/scale, (vx-mean)/scale
    head = nn.Linear(x.shape[1],1)
    nn.init.zeros_(head.weight); nn.init.zeros_(head.bias)
    opt = torch.optim.AdamW(head.parameters(),lr=.01,weight_decay=.01)
    start = time.monotonic(); history=[]; best=float('inf'); best_epoch=0; best_state=None
    recovery = out/f'{kind}-recovery.pt'
    for epoch in range(601):
        if epoch and (STOP or time.monotonic()-start>=300): break
        if epoch:
            opt.zero_grad(); loss=balanced_loss(head(x),y); loss.backward(); opt.step()
        with torch.no_grad():
            vl=float(balanced_loss(head(vx),vy)); tl=float(balanced_loss(head(x),y))
        if vl < best-1e-5:
            best,best_epoch,best_state=vl,epoch,copy.deepcopy(head.state_dict())
        history.append({'epoch':epoch,'trainBalancedBce':tl,'validationBalancedBce':vl,'bestEpoch':best_epoch})
        atomic_checkpoint(recovery,{'epoch':epoch,'current':head.state_dict(),'optimizer':opt.state_dict(),
                                   'best':best_state,'bestEpoch':best_epoch,'history':history,'mean':mean,'scale':scale})
        if epoch-best_epoch>=80: break
    head.load_state_dict(best_state)
    folded = nn.Linear(x.shape[1],1)
    with torch.no_grad():
        folded.weight.copy_(head.weight/scale)
        folded.bias.copy_(head.bias-(head.weight*mean/scale).sum(1))
        direct = head((valid[kind]-mean)/scale)
        raw = folded(valid[kind]); scores=torch.sigmoid(raw).flatten().numpy()
        assert torch.allclose(direct,raw,atol=1e-4,rtol=1e-4)
    labels=[s['labels']['desk_resting'] for s in val_rows]
    selected=choose_threshold(labels,scores)
    reading_fp=sum(s['labels']['reading_or_writing']=='yes' and s['labels']['desk_resting']=='no' and score>=selected['threshold']
                   for s,score in zip(val_rows,scores))
    info={'kind':kind,'parameters':sum(p.numel() for p in folded.parameters()),'completedEpochs':history[-1]['epoch'],
          'bestEpoch':best_epoch,'bestValidationBalancedBce':best,'elapsedSeconds':time.monotonic()-start,
          'validation':selected,'validationReadingFalsePositives':int(reading_fp),
          'stoppedBy':'signal' if STOP else ('patience' if history[-1]['epoch']-best_epoch>=80 else 'cap'),
          'validationRows':[{'sampleId':s['sampleId'],'score':float(score),'expected':s['labels']['desk_resting']} for s,score in zip(val_rows,scores)]}
    save(out/f'{kind}-history.json',history);save(out/f'{kind}-result.json',info)
    torch.save(folded.state_dict(),out/f'{kind}-desk.pt')
    return folded, info


def fit():
    out=BASE/'training/run1';out.mkdir(parents=True,exist_ok=False)
    manifest_path=BASE/'dataset/trainval.json'; manifest=json.loads(manifest_path.read_text())
    samples=manifest['samples'];verify_samples(samples)
    if any(s['split'] not in ('train','validation') for s in samples): raise ValueError('Fit cannot read test')
    source={str(p.relative_to(ROOT)):sha(p) for p in Path(__file__).parent.glob('*.py')}
    save(out/'pre-fit-seal.json',{'at':now(),'manifest':record(manifest_path),'source':source,'protocol':record(Path(__file__).parent/'README.md'),
                                'baselineCheckpoint':record(CHECKPOINT),'baselineOnnx':record(ONNX_BASELINE)})
    base=load_baseline(); before={k:v.clone() for k,v in base.state_dict().items()}
    train=[s for s in samples if s['split']=='train'];valid=[s for s in samples if s['split']=='validation']
    tx,tr,tp=features(base,train,True);vx,vr,vp=features(base,valid,False)
    save(out/'feature-provenance.json',{'train':tp,'validation':vp,'note':'Features computed using exact frozen v6; normalizers fit on train only'})
    candidates=[]
    for kind in ('hidden128','backbone1280'):
        head,info=fit_candidate(kind,tx,vx,tr,vr,out); candidates.append((head,info)); print(json.dumps({k:v for k,v in info.items() if k!='validationRows'}),flush=True)
        if STOP: raise RuntimeError('Stopped safely; no test inference authorized by this entrypoint')
    head,selection=min(candidates,key=lambda item:(-item[1]['validation']['balancedAccuracy'],item[1]['validationReadingFalsePositives'],
                       -item[1]['validation']['recall'],item[1]['parameters'],item[1]['bestValidationBalancedBce']))
    assert all(torch.equal(v,base.state_dict()[k]) for k,v in before.items())
    model=FiveAxis(base,selection['kind']).eval();model.desk.load_state_dict(head.state_dict())
    checkpoint=out/'v7-selected.pt';torch.save({'state_dict':model.state_dict(),'kind':selection['kind'],'axes':AXES,'selection':selection},checkpoint)
    path=out/'v7-selected.onnx'; reference=core.image_tensor(valid[0]['path'],1)
    torch.onnx.export(model,reference,str(path),input_names=['images'],output_names=['logits'],opset_version=17,dynamo=False,do_constant_folding=True)
    graph=onnx.load(str(path));onnx.checker.check_model(graph)
    assert not any(t.data_location==onnx.TensorProto.EXTERNAL for t in graph.graph.initializer)
    session=core.session(path); parity=[]
    for s in valid:
        x=core.image_tensor(s['path'],1)
        with torch.inference_mode(): native=model(x).numpy()[0];old=base(x).numpy()[0]
        actual=session.run(['logits'],{'images':x.numpy()})[0][0]
        assert np.array_equal(old,native[:4])
        assert np.allclose(native,actual,atol=.001,rtol=.001)
        thresholds=np.array([.5]*4+[selection['validation']['threshold']])
        assert np.array_equal(core.sigmoid(native)>=thresholds,core.sigmoid(actual)>=thresholds)
        parity.append({'sampleId':s['sampleId'],'maxAbsLogitError':float(abs(native-actual).max())})
    result={'selectedAt':now(),'modelId':'v7-desk-resting','kind':selection['kind'],'axes':AXES,
            'thresholds':{a:(selection['validation']['threshold'] if a=='desk_resting' else .5) for a in AXES},
            'selected':selection,'candidates':[x[1] for x in candidates],'manifest':record(manifest_path),
            'checkpoint':record(checkpoint),'onnx':record(path),'baselineUnchanged':True,'validationParity':parity,
            'totalParameters':sum(p.numel() for p in model.parameters()),'newParameters':selection['parameters']}
    save(out/'selection.json',result); print('SELECTION',selection['kind'],flush=True)


def axis_metrics(rows, key, axes, thresholds):
    return {axis:metrics([r['labels'][axis] for r in rows],[core.sigmoid(np.array(r[key]))[i] for r in rows],thresholds[axis])
            for i,axis in enumerate(axes)}


def evaluate():
    out=BASE/'evaluation';out.mkdir(parents=True,exist_ok=False)
    selection_path=BASE/'training/run1/selection.json';selection=json.loads(selection_path.read_text())
    data_path=BASE/'dataset/evaluation.json';data=json.loads(data_path.read_text());verify_samples(data['samples'])
    fit_samples=json.loads((BASE/'dataset/trainval.json').read_text())['samples']
    assert not ({s['sha256'] for s in fit_samples}&{s['sha256'] for s in data['samples']})
    assert not ({s['groupId'] for s in fit_samples}&{s['groupId'] for s in data['samples']})
    assert sha(selection['onnx']['path'])==selection['onnx']['sha256']
    base=load_baseline();model=FiveAxis(base,selection['kind'])
    state=torch.load(selection['checkpoint']['path'],map_location='cpu',weights_only=True)
    model.load_state_dict(state['state_dict']);model.eval()
    baseline_session=core.session(ONNX_BASELINE);session=core.session(selection['onnx']['path'])
    rows=[];start=time.monotonic()
    for i,s in enumerate(data['samples']):
        x=core.image_tensor(s['path'],1)
        with torch.inference_mode(): old=base(x).numpy()[0];new=model(x).numpy()[0]
        old_onnx=baseline_session.run(['logits'],{'images':x.numpy()})[0][0]
        new_onnx=session.run(['logits'],{'images':x.numpy()})[0][0]
        rows.append({**s,'inputSha256':hashlib.sha256(x.numpy().tobytes()).hexdigest(),
                     'baselineLogits':old.tolist(),'v7Logits':new.tolist(),
                     'baselineOnnxLogits':old_onnx.tolist(),'v7OnnxLogits':new_onnx.tolist(),
                     'baselineNativeMaxDiff':float(abs(old-new[:4]).max()),
                     'onnxMaxDiff':float(abs(new-new_onnx).max())})
        if (i+1)%48==0:print('evaluated',i+1,flush=True)
    groups={}
    for cohort in dict.fromkeys(s['cohort'] for s in rows):
        subset=[s for s in rows if s['cohort']==cohort]
        before=axis_metrics(subset,'baselineOnnxLogits',core.AXES,dict.fromkeys(core.AXES,.5))
        after=axis_metrics(subset,'v7OnnxLogits',AXES,selection['thresholds'])
        different=sum(not np.array_equal(np.array(s['baselineOnnxLogits'])>=0,np.array(s['v7OnnxLogits'][:4])>=0) for s in subset)
        groups[cohort]={'photos':len(subset),'v6':before,'v7':after,'legacyFourDecisionDifferences':different,
                        'nonRegression':different==0 and all(after[a]['correct']>=before[a]['correct'] and
                            (after[a]['balancedAccuracy'] is None or after[a]['balancedAccuracy']>=before[a]['balancedAccuracy']) for a in core.AXES)}
    parity=all(np.allclose(s['v7Logits'],s['v7OnnxLogits'],atol=.001,rtol=.001) for s in rows)
    result={'at':now(),'elapsedSeconds':time.monotonic()-start,'selection':record(selection_path),'dataset':record(data_path),
            'cohorts':groups,'nativeOnnxLogitParity':parity,'baselineNativeExact':all(s['baselineNativeMaxDiff']==0 for s in rows),
            'rows':rows,'limitations':['Synthetic adults only; labels inspected by one agent, not human gold.','Generated family correlation remains.','Previously exposed photos are diagnostic only.']}
    save(out/'result.json',result)
    print(json.dumps({k:v for k,v in result.items() if k!='rows'},ensure_ascii=False),flush=True)
    assert parity and all(g['nonRegression'] for g in groups.values())


if __name__=='__main__':
    def stop(signum,frame):
        global STOP
        STOP=True
    signal.signal(signal.SIGINT,stop);signal.signal(signal.SIGTERM,stop)
    torch.set_num_threads(4);torch.set_num_interop_threads(1)
    parser=argparse.ArgumentParser();parser.add_argument('mode',choices=['fit','evaluate'])
    args=parser.parse_args()
    fit() if args.mode=='fit' else evaluate()
