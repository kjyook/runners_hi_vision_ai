"""Extract visually inspected v3 boards; freeze fitting and heldout manifests."""
from pathlib import Path
from PIL import Image
import collections, datetime, hashlib, json

ROOT=Path(__file__).resolve().parents[2]
LOCAL=ROOT/'.local/vision-classifiers-v3/dataset'
AXES=['person_visible','head_down','phone_interaction','reading_or_writing']

def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def save(p,x):
    with p.open('x') as f:json.dump(x,f,ensure_ascii=False,indent=2);f.write('\n')
def main():
    definitions=json.loads((LOCAL/'boards/definitions.json').read_text())
    inspection={}
    for phase in ['trainval','evaluation']:
        inspection.update(json.loads((LOCAL/f'inspection-{phase}.json').read_text()))
    created=datetime.datetime.now(datetime.timezone.utc).isoformat()
    (LOCAL/'samples').mkdir(exist_ok=True)
    samples=[];groups=[]
    for board in definitions:
        bid=board['boardId'];bp=LOCAL/'boards'/f'{bid}.png';audit=inspection[bid]
        assert audit['inspectedCells']==list(range(1,9)) and not audit['modelOutputsUsed']
        assert sha(bp)==audit['boardSha256'] and sha(board['promptPath'])==board['promptSha256']
        im=Image.open(bp).convert('RGB');w,h=im.size
        groups.append({'groupId':board['groupId'],'split':board['split'],'arm':board['arm'],'viewCategory':board['viewCategory'],'path':str(bp),'sha256':sha(bp),'nativeSize':[w,h],'promptSha256':board['promptSha256']})
        for cell in board['cells']:
            i=cell['index'];row,col=divmod(i-1,2)
            box=[col*w//2+2,row*h//4+2,(col+1)*w//2-2,(row+1)*h//4-2]
            sid=f'v3-{bid}-{i:02d}';dest=LOCAL/'samples'/f'{sid}.png'
            assert not dest.exists();im.crop(box).save(dest)
            labels=dict(cell['expectedLabels']);labels.update(audit['labelOverrides'].get(str(i),{}))
            tags=[]
            if labels['reading_or_writing']=='no':tags.append('book_present_without_reading')
            if cell['scenario'] in ['writing','reading_desk','looking_away','empty']:tags.append('phone_present_without_use')
            if labels['head_down']=='yes' and labels['reading_or_writing']=='no':tags.append('head_down_without_reading')
            if labels['head_down']=='no' and labels['reading_or_writing']=='yes':tags.append('reading_with_head_up')
            samples.append({'sampleId':sid,'split':board['split'],'groupId':board['groupId'],'arm':board['arm'],'viewCategory':board['viewCategory'],'path':str(dest),'sha256':sha(dest),'bytes':dest.stat().st_size,'labels':labels,'labelSource':'synthetic-agent-pixel-inspection','humanReviewed':False,'sourceBoardSha256':sha(bp),'extractionBox':box,'nativeSize':[box[2]-box[0],box[3]-box[1]],'scenario':cell['scenario'],'tags':tags,'inspectionNotes':audit['notes'],'labelFrozenAt':created})
    old=json.loads((ROOT/'.local/vision-classifiers-v2/dataset/trainval-manifest.json').read_text())
    old60=json.loads((ROOT/'.local/vision-classifiers-v2/integration/evaluation-and-diagnostics.json').read_text())
    oldtrain=[s for s in old['samples'] if s['split']=='train']
    validation=[s for s in samples if s['split']=='validation']
    test=[dict(s,evaluationRole='test') for s in samples if s['split']=='evaluation']
    assert len(oldtrain)==112 and len(validation)==24 and len(test)==48
    diagnostics=[]
    for s in old60['samples']:
        original=s['split']
        kind='prior-user' if original=='external-human' else 'v2-test' if original=='evaluation' else 'prior-synthetic'
        diagnostics.append(dict(s,originalSplit=original,split='external-human' if original=='external-human' else 'external-synthetic',evaluationRole='diagnostic',diagnosticKind=kind))
    diagnostics.extend(dict(s,originalSplit=s['split'],split='external-synthetic',evaluationRole='diagnostic',diagnosticKind='prior-validation') for s in old['samples'] if s['split']=='validation')
    manifests={arm:[*oldtrain,*[s for s in samples if s['split']=='train' and s['arm']==arm],*validation] for arm in ['control','diverse']}
    manifests['evaluation-and-diagnostics']=[*test,*diagnostics]
    union={}
    for name,rows in manifests.items():
        assert len({s['sampleId'] for s in rows})==len(rows)
        assert len({s['sha256'] for s in rows})==len(rows)
        group_splits={}
        for s in rows:
            assert sha(s['path'])==s['sha256']
            assert s['groupId'] not in group_splits or group_splits[s['groupId']]==s['split']
            group_splits[s['groupId']]=s['split']
            if s['sampleId'] in union:assert union[s['sampleId']]==s
            union[s['sampleId']]=s
    fitting=[*manifests['control'],*manifests['diverse']]
    for key in ['sampleId','sha256','groupId']:
        assert not {s[key] for s in fitting}&{s[key] for s in manifests['evaluation-and-diagnostics']}
    for cat in ['front','offset','scale']:
        rows=[s for s in test if s['viewCategory']==cat];assert len(rows)==16
        for axis in ['head_down','phone_interaction','reading_or_writing']:
            for label in ['yes','no']:assert sum(s['labels'][axis]==label for s in rows)>=4
    receipts={}
    for name,rows in manifests.items():
        suffix='-manifest' if name in ['control','diverse'] else ''
        p=LOCAL/f'{name}{suffix}.json'
        manifest={'schemaVersion':1,'datasetId':f'study-room-behavior-v3-{name}','createdAt':created,'axes':AXES,'referenceLimitations':['Synthetic labels are agent pixel inspections, not human student field ground truth.','One generated board is a correlated family; framing categories are nominal, not calibrated physical camera measurements.','All ambiguous axes fixed before model outputs; no sample removed for poor scores.'],'groupSources':groups,'samples':rows}
        save(p,manifest)
        receipts[name]={'path':str(p),'sha256':sha(p),'count':len(rows),'splitCounts':dict(collections.Counter(s['split'] for s in rows)),'labelCounts':{axis:dict(collections.Counter(s['labels'][axis] for s in rows)) for axis in AXES}}
    save(LOCAL/'dataset-seal.json',{'createdAt':created,'sourceSha256':sha(__file__),'definitionsSha256':sha(LOCAL/'boards/definitions.json'),'inspections':{phase:sha(LOCAL/f'inspection-{phase}.json') for phase in ['trainval','evaluation']},'manifests':receipts,'newImages':len(samples),'uniqueUnionImages':len(union),'trainEvalDisjoint':True})
    print(json.dumps(receipts,ensure_ascii=False,indent=2))

if __name__=='__main__':main()
