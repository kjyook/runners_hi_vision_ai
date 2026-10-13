"""Extract inspected generated boards and freeze separate trainval/evaluation data."""
from pathlib import Path
import argparse, collections, datetime, hashlib, json
from PIL import Image

ROOT = Path(__file__).resolve().parents[3]
LOCAL = ROOT / '.local/vision-classifiers-v2/dataset'
AXES = ['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing']

def sha(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()

def write_new(path, obj):
    with Path(path).open('x') as f:
        json.dump(obj, f, ensure_ascii=False, indent=2)
        f.write('\n')

def build(phase):
    defs=json.loads((LOCAL/'boards/definitions.json').read_text())
    inspections=json.loads((LOCAL/f'inspection-{phase}.json').read_text())
    wanted={'train','validation'} if phase=='trainval' else {'evaluation'}
    now=datetime.datetime.now(datetime.timezone.utc).isoformat()
    samples=[]; groups=[]
    (LOCAL/'samples').mkdir(exist_ok=True)
    for board in defs:
        if board['split'] not in wanted: continue
        bid=board['boardId']; checked=inspections[bid]
        assert checked['inspectedCells']==list(range(1,17))
        bp=LOCAL/'boards'/f'{bid}.png'
        assert sha(bp)==checked['boardSha256']
        im=Image.open(bp).convert('RGB'); w,h=im.size
        groups.append({'groupId':board['groupId'],'split':board['split'],'path':str(bp),'sha256':sha(bp),'size':[w,h],'promptSha256':sha(board['promptPath'])})
        for cell in board['cells']:
            idx=cell['index']; row,col=divmod(idx-1,4)
            # Remove two border pixels from each independently inspected equal cell.
            box=[col*w//4+2,row*h//4+2,(col+1)*w//4-2,(row+1)*h//4-2]
            sid=f'v2-{bid}-{idx:02d}'; dest=LOCAL/'samples'/f'{sid}.png'
            assert not dest.exists();im.crop(box).save(dest)
            labels=dict(cell['expectedLabels']);labels.update(checked.get('labelOverrides',{}).get(str(idx),{}))
            sc=cell['scenario'];tags=[]
            if labels['reading_or_writing']=='no': tags.append('book_present_without_reading')
            if sc in ['phone_low_open_book','phone_high_open_book','look_away_open_book','rest_head_open_book','look_lap_open_book','drink_open_book','empty_open_book_phone']: tags.append('open_book_without_reading')
            if sc in ['reading_desk_idle_phone','writing_idle_phone','drink_open_book','empty_open_book_phone','reading_up_idle_phone']:tags.append('phone_present_without_use')
            if labels['head_down']=='yes' and labels['reading_or_writing']=='no':tags.append('head_down_without_reading')
            if labels['head_down']=='no' and labels['reading_or_writing']=='yes':tags.append('reading_with_head_up')
            if sc in ['phone_low_open_book','phone_high_open_book']:tags.append('phone_use_with_open_book')
            tags.extend(checked.get('extraTags',{}).get(str(idx),[]))
            samples.append({'sampleId':sid,'split':board['split'],'groupId':board['groupId'],'path':str(dest),'sha256':sha(dest),'bytes':dest.stat().st_size,'labelSource':'synthetic-agent-pixel-inspection','labels':labels,'humanReviewed':False,'sourceBoardSha256':sha(bp),'extractionBox':box,'nativeSize':[box[2]-box[0],box[3]-box[1]],'scenario':sc,'tags':sorted(set(tags)),'inspectionNotes':checked['notes'],'labelFrozenAt':now})
    old=json.loads((ROOT/'.local/vision-classifiers-v1/dataset/manifest.json').read_text())
    if phase=='trainval':
        samples.extend(dict(s,provenance='unchanged-v1-same-split') for s in old['samples'] if s['split'] in wanted)
        groups.extend(g for g in old['groupSources'] if g['split'] in wanted)
    ids=set(); hashes={}; group_splits={}
    for s in samples:
        assert s['sampleId'] not in ids;ids.add(s['sampleId'])
        assert sha(s['path'])==s['sha256']
        assert s['sha256'] not in hashes or hashes[s['sha256']]==s['split']
        hashes[s['sha256']]=s['split']
        assert s['groupId'] not in group_splits or group_splits[s['groupId']]==s['split']
        group_splits[s['groupId']]=s['split']
    manifest={'schemaVersion':1,'datasetId':f'study-room-behavior-v2-{phase}','createdAt':now,'axes':AXES,'referenceLimitations':['Synthetic pixel-inspection labels are not human ground truth or real student field validation.','Each generated board is one correlated family.','No v2 fitted model output was used to label or exclude samples.'],'groupSources':groups,'samples':samples}
    target=LOCAL/f'{phase}-manifest.json';write_new(target,manifest)
    write_new(LOCAL/f'{phase}-seal.json',{'manifestPath':str(target),'sha256':sha(target),'createdAt':now,'splitCounts':dict(collections.Counter(s['split'] for s in samples)),'inspectionSha256':sha(LOCAL/f'inspection-{phase}.json'),'sourceSha256':sha(__file__),'newNativeSizes':sorted({tuple(s['nativeSize']) for s in samples if 'nativeSize' in s}),'labelCounts':{split:{axis:dict(collections.Counter(s['labels'][axis] for s in samples if s['split']==split)) for axis in AXES} for split in wanted}})
    print(json.dumps({'manifest':str(target),'sha256':sha(target),'counts':dict(collections.Counter(s['split'] for s in samples))},ensure_ascii=False))

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--phase',choices=['trainval','evaluation'],required=True);build(p.parse_args().phase)
