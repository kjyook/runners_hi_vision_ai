"""Build only manually reviewed samples and preserve original evaluation labels."""
from PIL import Image
from common import *

def main():
    d=BASE/'dataset';definitions=read(d/'definitions.json');(d/'samples').mkdir(exist_ok=False);new=[]
    for board in definitions['boards']:
        name=board['boardId'];source=d/'boards'/f'{name}.png';review=read(d/'reviews'/f'{name}.json')
        assert review['modelPredictionsSeen'] is False and review['inspectedCells']==16
        assert sha(source)==review['sourceSha256']
        im=Image.open(source).convert('RGB');w,h=im.size
        for cell in board['scenes']:
            index=cell['index'];r,c=divmod(index-1,4);inspected=review['cells'][str(index)]
            assert cell['scenario']==inspected['scenario']
            assert set(inspected['labels'])==set(inspected['observable'])==set(AXES)
            assert all(x in ('yes','no','unknown') for x in inspected['labels'].values())
            assert all(type(x) is bool for x in inspected['observable'].values())
            box=(round(c*w/4)+4,round(r*h/4)+4,round((c+1)*w/4)-4,round((r+1)*h/4)-4)
            crop=im.crop(box);path=d/'samples'/f'v9-{name}-{index:02d}.png';crop.save(path)
            new.append({'sampleId':f'v9-{name}-{index:02d}','split':board['split'],'groupId':board['groupId'],
                        'cohort':'new-'+board['split'],'scenario':cell['scenario'],'labels':inspected['labels'],
                        'observable':inspected['observable'],'inspectionNotes':inspected['notes'],'humanReviewed':False,
                        'path':str(path),'sha256':sha(path),'decodedRgbSha256':hashlib.sha256(f'RGB:{crop.width}x{crop.height}:'.encode()+crop.tobytes()).hexdigest(),
                        'boardSha256':sha(source),'extractionBox':box,'labelSource':'parent pixel inspection'})
    visibility={}
    for path in (d/'legacy-reviews').glob('*.json'):
        review=read(path)
        for row in review['rows']:
            assert row['sampleId'] not in visibility;visibility[row['sampleId']]=row
    assert len(visibility)==144
    trainval=[]
    for s in read(V8/'dataset/trainval.json')['samples']:
        s=dict(s)
        if s['cohort'].startswith('legacy'):
            reviewed=visibility[s['sampleId']];assert reviewed['sourceSha256']==s['sha256']
            s['observable']=reviewed['observable'];s['observabilitySource']='v9 explicit legacy pixel review'
        else:s['cohort']='v8-'+s['split']
        s.pop('roiObservable',None);trainval.append(s)
    trainval.extend(s for s in new if s['split']!='test')
    evaluation=[s for s in new if s['split']=='test']
    for s in read(V8/'dataset/evaluation.json')['samples']:
        s=dict(s);s['split']='diagnostic'
        if s['cohort']=='new-test':s['cohort']='previous-v8-64'
        s.pop('roiObservable',None);evaluation.append(s)
    assert len(trainval)==304 and len(evaluation)==392
    all_samples=trainval+evaluation
    groups={}
    for key in ('sampleId','sha256','decodedRgbSha256'):
        assert len({s[key] for s in all_samples})==len(all_samples),key
    for s in all_samples:
        assert groups.setdefault(s['groupId'],s['split'])==s['split']
        assert sha(s['path'])==s['sha256']
    excluded=read(V8/'dataset/diagnostic.json')['samples']
    assert not {s['sampleId'] for s in all_samples}&{s['sampleId'] for s in excluded}
    save(d/'trainval.json',{'at':now(),'axes':AXES,'samples':trainval})
    save(d/'evaluation.json',{'at':now(),'axes':AXES,'qualityReference':'original full frame, including for crop-based comparison pipelines','samples':evaluation})
    save(d/'seal.json',{'at':now(),'trainval':record(d/'trainval.json'),'evaluation':record(d/'evaluation.json'),
                       'definitions':record(d/'definitions.json'),'reviews':{str(p.relative_to(ROOT)):sha(p) for p in list((d/'reviews').glob('*.json'))+list((d/'legacy-reviews').glob('*.json'))},
                       'trainPhotos':216,'validationPhotos':88,'freshTestPhotos':64,'exposedV8TestPhotos':64,'legacyTestPhotos':264})
    print('Sealed216train,88validation,392evaluation; no cross-split identities.')

if __name__=='__main__':main()
