"""Materialize reviewed labels and nonoverlapping train/validation/test manifests."""
import hashlib
import json
from datetime import datetime, timezone
from pathlib import Path

from PIL import Image

ROOT=Path(__file__).resolve().parents[2]
OUT=ROOT/'.local/vision-classifiers-v7/dataset'
AXES=['person_visible','head_down','phone_interaction','reading_or_writing','desk_resting']


def sha(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()
def write(path,obj):
    with path.open('x') as f:json.dump(obj,f,ensure_ascii=False,indent=2)


def labels_for_scene(scene):
    if scene=='empty':return dict(zip(AXES,['no','unknown','no','no','no']))
    return dict(zip(AXES,['yes','no' if scene in ('phone_upright','look_away') else 'yes',
                         'yes' if scene.startswith('phone_') else 'no',
                         'yes' if scene in ('read_down','read_close','write_down') else 'no',
                         'yes' if scene.startswith('rest_') else 'no']))


def main():
    definitions=json.loads((OUT/'definitions.json').read_text())
    review=json.loads((OUT/'pixel-review.json').read_text())
    assert review['modelPredictionsSeen']==False
    samples=[];(OUT/'samples').mkdir(exist_ok=True)
    for board in definitions['boards']:
        bid=board['boardId'];inspection=review['newBoards'][bid]
        source=OUT/'boards'/f'{bid}.png'
        assert sha(source)==inspection['sha256'] and inspection['inspectedCells']==12
        im=Image.open(source).convert('RGB');w,h=im.size
        for cell in board['scenes']:
            index=cell['index'];r,c=divmod(index-1,3)
            box=(round(c*w/3)+4,round(r*h/4)+4,round((c+1)*w/3)-4,round((r+1)*h/4)-4)
            path=OUT/'samples'/f'v7-{bid}-{index:02d}.png'
            if path.exists():raise FileExistsError(path)
            im.crop(box).save(path)
            labels=labels_for_scene(cell['scenario']);labels.update(inspection.get('overrides',{}).get(str(index),{}))
            samples.append({'sampleId':f'v7-{bid}-{index:02d}','groupId':board['groupId'],'split':board['split'],
                            'scenario':cell['scenario'],'labels':labels,'path':str(path),'sha256':sha(path),
                            'boardSha256':sha(source),'extractionBox':box,'labelSource':'single-agent-pixel-inspection',
                            'humanReviewed':False,'inspectionNotes':inspection['notes'],
                            'cohort':'new-test48' if board['split']=='test' else board['split']})
    old=json.loads((ROOT/'.local/vision-classifiers-v6/dataset/trainval-manifest.json').read_text())
    old_samples=[s for s in old['samples'] if s['sampleId'].startswith('v6-train')]
    assert len(old_samples)==96
    for s in old_samples:
        bid=s['groupId'].removeprefix('v6-family-');inspection=review['legacyTrainBoards'][bid]
        index=int(s['sampleId'].rsplit('-',1)[1]);label='yes' if index in inspection['deskRestingYesCells'] else 'no'
        samples.append({**s,'labels':{**s['labels'],'desk_resting':label},'cohort':'train',
                        'deskRestingLabelSource':'single-agent-pixel-inspection','deskRestingReview':inspection['notes']})
    trainval=[s for s in samples if s['split'] in ('train','validation')]
    evaluation=[s for s in samples if s['split']=='test']
    previous=json.loads((ROOT/'.local/vision-classifiers-v6/dataset/evaluation-and-diagnostics.json').read_text())
    for s in previous['samples']:
        cohort='previous-v6-96' if s['evaluationRole']=='test' else s['diagnosticKind']
        evaluation.append({**s,'split':'diagnostic','cohort':cohort,'labels':{**s['labels'],'desk_resting':'unknown'},
                           'deskRestingLabelSource':'unlabelled; never interpret unsupported as no'})
    assert len(trainval)==144 and len(evaluation)==264
    for key in ('sampleId','sha256','groupId'):
        assert not ({s[key] for s in trainval}&{s[key] for s in evaluation})
    # Pixel identity makes re-encoding unable to hide cross-split exact duplicates.
    pixel_splits={}
    for s in trainval+evaluation:
        im=Image.open(s['path']).convert('RGB')
        digest=hashlib.sha256(f'RGB:{im.width}x{im.height}:'.encode()+im.tobytes()).hexdigest()
        if pixel_splits.setdefault(digest,s['split'])!=s['split']:raise ValueError('RGB identity crosses splits')
        s['decodedRgbSha256']=digest
    meta={'schemaVersion':1,'axes':AXES,'createdAt':datetime.now(timezone.utc).isoformat(),
          'referenceLimitations':['Fictional adults, synthetic photos, family correlation.','One agent pixel review; not human-verified ground truth.'],
          'pixelReviewSha256':sha(OUT/'pixel-review.json')}
    write(OUT/'trainval.json',{**meta,'samples':trainval})
    write(OUT/'evaluation.json',{**meta,'samples':evaluation})
    write(OUT/'seal.json',{'createdAt':meta['createdAt'],'trainvalSha256':sha(OUT/'trainval.json'),
                          'evaluationSha256':sha(OUT/'evaluation.json'),'pixelReviewSha256':meta['pixelReviewSha256'],
                          'trainPhotos':120,'validationPhotos':24,'newTestPhotos':48,'exposedDiagnostics':216,
                          'familyIdAndFileAndDecodedRgbDisjoint':True})
    print(json.dumps(json.loads((OUT/'seal.json').read_text())))


if __name__=='__main__':main()
