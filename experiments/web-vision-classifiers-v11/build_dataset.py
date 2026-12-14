"""Explicitly separate gradient training, validation, exposed compatibility and fresh test."""
from PIL import Image
from common import *

def main():
 d=BASE/'dataset';definitions=read(d/'definitions.json');(d/'samples').mkdir(exist_ok=False);fresh=[]
 for board in definitions['boards']:
  name=board['boardId'];source=d/'boards'/f'{name}.png';review=read(d/'reviews'/f'{name}.json')
  assert review['modelPredictionsSeen'] is False and review['inspectedCells']==16 and sha(source)==review['sourceSha256']
  with Image.open(source) as im:
   image=im.convert('RGB');w,h=image.size
   for cell in board['scenes']:
    index=cell['index'];r,c=divmod(index-1,4);inspected=review['cells'][str(index)]
    assert inspected['scenario']==cell['scenario'] and set(inspected['labels'])==set(inspected['observable'])==set(AXES)
    assert all(x in ('yes','no','unknown') for x in inspected['labels'].values())
    assert all(type(x) is bool for x in inspected['observable'].values())
    box=(round(c*w/4)+4,round(r*h/4)+4,round((c+1)*w/4)-4,round((r+1)*h/4)-4)
    crop=image.crop(box);path=d/'samples'/f'v11-{name}-{index:02d}.png';crop.save(path)
    fresh.append({'sampleId':path.stem,'split':board['split'],'groupId':board['groupId'],
      'cohort':'new-test' if board['split']=='test' else 'v11-'+board['split'],'scenario':cell['scenario'],
      'labels':inspected['labels'],'observable':inspected['observable'],'inspectionNotes':inspected['notes'],
      'humanReviewed':False,'labelSource':'parent pixel inspection','path':str(path),'sha256':sha(path),
      'decodedRgbSha256':hashlib.sha256(f'RGB:{crop.width}x{crop.height}:'.encode()+crop.tobytes()).hexdigest(),
      'boardSha256':sha(source),'extractionBox':box})
 trainval=[]
 for original in read(V10/'dataset/trainval.json')['samples']:
  s=dict(original)
  if s['cohort'].startswith('new-'):s['cohort']='v10-'+s['split']
  trainval.append(s)
 trainval.extend(s for s in fresh if s['split']!='test')
 compatibility=[]
 for original in read(V10/'dataset/evaluation.json')['samples']:
  s=dict(original);s['sourceSplit']=s['split'];s['split']='compatibility'
  if s['cohort']=='new-test':s['cohort']='previous-v10-64'
  compatibility.append(s)
 fresh_test=[s for s in fresh if s['split']=='test'];all_samples=trainval+compatibility+fresh_test
 assert len(trainval)==592 and len(compatibility)==456 and len(fresh_test)==64 and len(all_samples)==1112
 groups={}
 for key in ('sampleId','sha256','decodedRgbSha256'):assert len({s[key] for s in all_samples})==len(all_samples),key
 for s in all_samples:assert groups.setdefault(s['groupId'],s['split'])==s['split'] and sha(s['path'])==s['sha256']
 assert not {s['sampleId'] for s in all_samples}&{s['sampleId'] for s in read(V8/'dataset/diagnostic.json')['samples']}
 save(d/'trainval.json',{'at':now(),'samples':trainval})
 save(d/'compatibility.json',{'at':now(),'purpose':'Exposed selection data, NOT independent test; excluded from gradient/epoch fitting.','samples':compatibility})
 save(d/'fresh-test.json',{'at':now(),'samples':fresh_test})
 save(d/'evaluation.json',{'at':now(),'qualityReference':'Original full frame for every pipeline.','samples':fresh_test+compatibility})
 save(d/'seal.json',{'at':now(),'trainPhotos':408,'validationPhotos':184,'compatibilityPhotos':456,'freshTestPhotos':64,
  'manifests':{p.name:record(p) for p in [d/n for n in ('definitions.json','trainval.json','compatibility.json','fresh-test.json','evaluation.json')]},
  'reviews':{str(p.relative_to(ROOT)):sha(p) for p in (d/'reviews').glob('*.json')},
  'priorManifests':{str(p.relative_to(ROOT)):sha(p) for p in (V10/'dataset/trainval.json',V10/'dataset/evaluation.json')}})
 print('Sealed408train,184validation,456exposed-selection,64fresh-test.')

if __name__=='__main__':main()
