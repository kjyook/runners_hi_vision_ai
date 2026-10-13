"""Run the immutable v1 EfficientNet on the sealed v2 test and diagnostics."""
from pathlib import Path
import datetime, hashlib, json, sys, time
import numpy as np
ROOT=Path(__file__).resolve().parents[3]
sys.dont_write_bytecode=True
sys.path.insert(0,str(ROOT/'experiments/web-vision-classifiers-v2/training'))
from core import AXES, image_tensor, session, metrics, group_metrics, prediction_rows, file_record, save_json, verify_record

def main():
    local=ROOT/'.local/vision-classifiers-v2';out=local/'integration/baseline'
    assert not out.exists();out.mkdir()
    selection_path=local/'training/run1/final-selection.json'
    seal=json.loads((local/'training/run1/selection-seal.json').read_text());verify_record(seal['selection'])
    assert json.loads(selection_path.read_text())['heldoutInferencePerformed'] is False
    mpath=local/'integration/model-manifest.json';dpath=local/'integration/evaluation-and-diagnostics.json'
    m=next(m for m in json.loads(mpath.read_text())['models'] if m['modelId']=='efficientnet_b0-mlp')
    samples=json.loads(dpath.read_text())['samples'];verify_record(m['onnx'])
    started=datetime.datetime.now(datetime.timezone.utc).isoformat()
    save_json(out/'start.json',{'startedAt':started,'selectionSeal':file_record(local/'training/run1/selection-seal.json'),'model':m['onnx'],'dataset':file_record(dpath),'source':file_record(__file__)},exclusive=True)
    runtime=session(m['onnx']['path']);outputs=[];inputs=[];timings=[]
    for sample in samples:
        assert hashlib.sha256(Path(sample['path']).read_bytes()).hexdigest()==sample['sha256']
        x=image_tensor(sample['path'],1).numpy();t=time.perf_counter();y=runtime.run(['logits'],{'images':x})[0][0]
        assert np.isfinite(y).all();outputs.append(y);inputs.append(x);timings.append({'sampleId':sample['sampleId'],'inputSha256':hashlib.sha256(x.tobytes()).hexdigest(),'nativeOrtMs':(time.perf_counter()-t)*1000})
    logits=np.stack(outputs);assert len(np.unique(logits,axis=0))>1
    rows=prediction_rows(logits,samples,m['modelId'],m['thresholds'])
    for row,timing in zip(rows,timings):row['inputSha256']=timing['inputSha256']
    np.savez_compressed(out/'reference.npz',inputs=np.stack(inputs),logits=logits,sample_ids=np.array([s['sampleId'] for s in samples]))
    split_metrics={}
    for split in sorted({s['split'] for s in samples}):
        indices=[i for i,s in enumerate(samples) if s['split']==split];split_metrics[split]=metrics(logits[indices],[samples[i] for i in indices],m['thresholds'])
    result={'status':'PASS_IMMUTABLE_BASELINE_POST_SELECTION','modelId':m['modelId'],'rows':rows,'metrics':split_metrics,'groupMetrics':group_metrics(logits,samples,m['thresholds']),'timingRows':timings,'model':m['onnx'],'dataset':file_record(dpath),'selectionSeal':file_record(local/'training/run1/selection-seal.json'),'startedAt':started,'finishedAt':datetime.datetime.now(datetime.timezone.utc).isoformat(),'note':'Native ORT reference; timing is not browser/tablet performance. v1 thresholds and weights unchanged.'}
    save_json(out/'result.json',result,exclusive=True)
    print(json.dumps({'status':result['status'],'newTest':split_metrics['evaluation'],'humanDiagnostic':split_metrics['external-human']},ensure_ascii=False))

if __name__=='__main__':main()
