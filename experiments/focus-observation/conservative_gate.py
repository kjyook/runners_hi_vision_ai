"""Development gate using lower Wilson limits as a conservative selection rule.

Clustered synthetic data do not satisfy an independent-sample guarantee. These
limits are a gate-selection heuristic, never certification of population risk.
Only calibration rows select thresholds; source probabilities stay unchanged.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
from pathlib import Path

import numpy as np

from conditions import summarize
from features import read, sha, verify_unchanged, write
from train import CLASSES, metrics, predictions, development_eligibility

TARGETS={'selectiveAccuracy95CI':.90,'positivePrecision95CI':.95,'unknownRecall95CI':.95}


def select_gate(p,y,groups):
    p=np.asarray(p,dtype=np.float64);y=np.asarray(y,dtype=np.int64)
    if (p.shape!=(len(y),3) or len(groups)!=len(y) or not np.isfinite(p).all()
            or (p<0).any() or not np.allclose(p.sum(1),1.,atol=1e-5,rtol=0)
            or not set(y.tolist()).issubset({0,1,2})):
        raise ValueError('Invalid calibration probabilities, targets or groups')
    support={'classCounts':np.bincount(y,minlength=3).tolist(),'groups':len(set(groups))}
    if min(support['classCounts'])<10 or support['groups']<4:
        return 1.01,{'reason':'insufficient_calibration_support','support':support}
    confidence=np.unique(p.max(1))
    cutoffs=np.unique(np.concatenate(([0.,1.01],confidence,np.nextafter(confidence,np.inf))))
    feasible=[]
    for threshold in cutoffs:
        m=metrics(p,y,threshold)
        if all(m[k] is not None and m[k][0]>=target for k,target in TARGETS.items()):
            feasible.append((m['coverageOnKnown'],-threshold,m))
    if not feasible:
        return 1.01,{'reason':'lower_limits_not_met','support':support}
    _,negative,m=max(feasible,key=lambda r:(r[0],r[1]))
    return float(-negative),{'reason':'calibration_lower_limit_gate','support':support,'fitMetrics':m,
          'targets':TARGETS,'scope':'Development conservative heuristic, not an independent-sample or deployment guarantee'}


def run(training,labels_path,out):
    out.mkdir(parents=True,exist_ok=False)
    files=[training/'predictions.json',training/'result.json',labels_path,Path(__file__),
           Path(__file__).with_name('train.py'),Path(__file__).with_name('conditions.py')]
    frozen={str(p.resolve()):sha(p) for p in files}
    sources=read(training/'predictions.json')['rows'];labels=read(labels_path)['samples']
    lookup={r['sampleId']:r for r in labels}
    if len(lookup)!=len(labels):raise ValueError('Duplicate label')
    # Reuse strict full-set/split/group/truth identity checks before scoring.
    from conditions import validate_predictions
    validate_predictions(sources,labels)
    write(out/'before.json',{'sources':frozen,'targets':TARGETS,'thresholdFitSplit':'calibration',
          'newProbabilityCalibration':False,'independentFinalTest':False,
          'warning':'Repeated images share generation groups. Wilson limits here are a numerical conservatism rule, not a sampling guarantee.'})
    reports={};output=[]
    for variant in sorted({r['variant'] for r in sources}):
        rows=[r for r in sources if r['variant']==variant]
        p=np.asarray([r['calibratedProbabilities'] for r in rows])
        raw=np.asarray([r['rawProbabilities'] for r in rows])
        y=np.asarray([CLASSES.index(r['truth']) for r in rows])
        ids={s:np.asarray([i for i,r in enumerate(rows) if r['split']==s],dtype=int)
             for s in ('train','model-selection','calibration')}
        cal=ids['calibration']
        threshold,gate=select_gate(p[cal],y[cal],[rows[i]['componentId'] for i in cal])
        predicted=predictions(p,threshold);detail=[]
        for i,r in enumerate(rows):
            new={**r,'prediction':CLASSES[predicted[i]],
                 'q':None if predicted[i]==2 else float(p[i,1]/p[i,:2].sum()),'sourcePrediction':r['prediction']}
            detail.append(new);output.append(new)
        split_metrics={s:metrics(p[ix],y[ix],threshold) for s,ix in ids.items()}
        valid=ids['model-selection']
        assessment=development_eligibility(split_metrics['model-selection'],metrics(raw[valid],y[valid],0.))
        reports[variant]={'threshold':threshold,'gate':gate,'splitMetrics':split_metrics,
             'developmentEligibility':assessment,
             'conditions':{s:summarize([{**detail[i],'probabilities':p[i].tolist(),'review':lookup[rows[i]['sampleId']]} for i in ix]) for s,ix in ids.items()}}
        print(variant,threshold,assessment['failedCriteria'],{k:split_metrics['model-selection'][k]
              for k in ('coverageOnKnown','selectiveAccuracy','positivePrecision','unknownRecall')})
    verify_unchanged(frozen)
    write(out/'predictions.json',{'rows':output,'classes':CLASSES})
    write(out/'result.json',{'completedAtUtc':datetime.now(timezone.utc).isoformat(),'variants':reports,
          'probabilitiesUnchanged':True,'sourceFilesUnchanged':True,'operationalReady':False,'independentFinalTest':False})


if __name__=='__main__':
    p=argparse.ArgumentParser()
    for key in ('training','labels','out'):p.add_argument('--'+key,type=Path,required=True)
    a=p.parse_args();run(a.training,a.labels,a.out)
