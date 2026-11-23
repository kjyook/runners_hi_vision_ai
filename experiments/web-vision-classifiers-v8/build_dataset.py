"""Extract reviewed cells. Unknown truth is not an automatic visibility label."""
import argparse
import hashlib
from pathlib import Path
from PIL import Image
from common import BASE,ROOT,AXES,read,save,sha,now

def build(part):
    d=BASE/'dataset';definitions=read(d/'definitions.json');samples=[]
    wanted={'diagnostic'} if part=='diagnostic' else {'train','validation','test'}
    (d/'samples').mkdir(exist_ok=True)
    for board in definitions['boards']:
        if board['split'] not in wanted:continue
        bid=board['boardId'];source=d/'boards'/f'{bid}.png';review=read(d/'reviews'/f'{bid}.json')
        assert sha(source)==review['sourceSha256'] and review['modelPredictionsSeen'] is False
        assert review['inspectedCells']==16 and review['roiInspected'] is True
        im=Image.open(source).convert('RGB');w,h=im.size
        for cell in board['scenes']:
            i=cell['index'];r,c=divmod(i-1,4);inspection=review['cells'][str(i)]
            assert inspection['scenario']==cell['scenario']
            labels=inspection['labels'];obs=inspection['observable'];roi=inspection['roiObservable']
            assert set(labels)==set(obs)==set(roi)==set(AXES)
            assert all(v in ('yes','no','unknown') for v in labels.values())
            assert all(type(v) is bool for v in list(obs.values())+list(roi.values()))
            box=(round(c*w/4)+4,round(r*h/4)+4,round((c+1)*w/4)-4,round((r+1)*h/4)-4)
            path=d/'samples'/f'v8-{bid}-{i:02d}.png'
            if path.exists():raise FileExistsError(path)
            crop=im.crop(box);crop.save(path)
            pix=hashlib.sha256(f'RGB:{crop.width}x{crop.height}:'.encode()+crop.tobytes()).hexdigest()
            samples.append({'sampleId':f'v8-{bid}-{i:02d}','split':board['split'],'groupId':board['groupId'],
                            'scenario':cell['scenario'],'cohort':'new-'+board['split'],'labels':labels,
                            'observable':obs,'roiObservable':roi,'inspectionNotes':inspection['notes'],
                            'path':str(path),'sha256':sha(path),'decodedRgbSha256':pix,'boardSha256':sha(source),'extractionBox':box,
                            'labelSource':'single-agent-pixel-inspection','humanReviewed':False})
    if part=='diagnostic':save(d/'diagnostic.json',{'at':now(),'axes':AXES,'samples':samples});return
    old=read(ROOT/'.local/vision-classifiers-v7/dataset/trainval.json')['samples']
    # Legacy known labels are behavior supervision only; no visibility labels invented.
    for s in old:samples.append({**s,'cohort':'legacy-'+s['split'],'observable':dict.fromkeys(AXES,None),'roiObservable':dict.fromkeys(AXES,None)})
    trainval=[s for s in samples if s['split'] in ('train','validation')]
    evaluation=[s for s in samples if s['split']=='test']
    past=read(ROOT/'.local/vision-classifiers-v7/dataset/evaluation.json')['samples']
    evaluation.extend({**s,'split':'diagnostic','observable':dict.fromkeys(AXES,None),'roiObservable':dict.fromkeys(AXES,None)} for s in past)
    diagnostic=read(d/'diagnostic.json')['samples']
    groups=[trainval,evaluation,diagnostic]
    for k in ('sampleId','sha256','decodedRgbSha256','groupId'):
        for i,a in enumerate(groups):
            for b in groups[i+1:]:assert not {s[k] for s in a}&{s[k] for s in b},k
    # Family IDs and image identities must not cross train/validation either.
    for k in ('sampleId','sha256','decodedRgbSha256','groupId'):
        assert not {s[k] for s in trainval if s['split']=='train'}&{s[k] for s in trainval if s['split']=='validation'},k
    save(d/'trainval.json',{'at':now(),'axes':AXES,'samples':trainval})
    save(d/'evaluation.json',{'at':now(),'axes':AXES,'samples':evaluation})
    save(d/'seal.json',{'at':now(),'trainvalSha256':sha(d/'trainval.json'),'evaluationSha256':sha(d/'evaluation.json'),
                       'diagnosticSha256':sha(d/'diagnostic.json'),'newTrain':64,'legacyTrain':120,'newValidation':32,
                       'legacyValidation':24,'newTest':64,'legacyDiagnostics':264,'newDiagnostics':32,'crossSplitIdentityDisjoint':True})

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('part',choices=['diagnostic','remaining']);build(p.parse_args().part)
