"""Past test becomes explicit training replay; only the new64 remain independent."""
from PIL import Image
from common import *
def main():
 d=BASE/'dataset';defs=read(d/'definitions.json');(d/'samples').mkdir(exist_ok=False);new=[]
 for b in defs['boards']:
  name=b['boardId'];path=d/f'boards/{name}.png';review=read(d/f'reviews/{name}.json')
  assert review['modelPredictionsSeen'] is False and review['inspectedCells']==16 and sha(path)==review['sourceSha256']
  with Image.open(path) as im:
   im=im.convert('RGB');w,h=im.size
   for c in b['scenes']:
    i=c['index'];row,col=divmod(i-1,4);r=review['cells'][str(i)];assert r['scenario']==c['scenario']
    assert set(r['labels'])==set(r['observable'])==set(AXES) and all(x in ('yes','no','unknown') for x in r['labels'].values()) and all(type(x) is bool for x in r['observable'].values())
    box=(round(col*w/4)+4,round(row*h/4)+4,round((col+1)*w/4)-4,round((row+1)*h/4)-4);crop=im.crop(box);p=d/f'samples/v13-{name}-{i:02d}.png';crop.save(p)
    new.append({'sampleId':p.stem,'split':b['split'],'groupId':b['groupId'],'cohort':'new-test' if b['split']=='test' else 'v13-'+b['split'],'trainingRole':'new' if b['split']=='train' else None,'scenario':c['scenario'],'labels':r['labels'],'observable':r['observable'],'inspectionNotes':r['notes'],'humanReviewed':False,'labelSource':'parent pixel inspection','path':str(p),'sha256':sha(p),'decodedRgbSha256':hashlib.sha256(f'RGB:{crop.width}x{crop.height}:'.encode()+crop.tobytes()).hexdigest(),'boardSha256':sha(path),'extractionBox':box})
 tv=[{**s,'trainingRole':'prior' if s['split']=='train' else None} for s in read(V12/'dataset/trainval.json')['samples'] if s.get('trainingRole')!='replay']
 replay=[]
 for s in read(V12/'dataset/evaluation.json')['samples']:
  replay.append({**s,'originalV12Split':s['split'],'split':'train','trainingRole':'replay','cohort':'previous-v12-64' if s['cohort']=='new-test' else s['cohort']})
 tv+=replay+[s for s in new if s['split']!='test'];fresh=[s for s in new if s['split']=='test'];all_photos=tv+fresh
 assert len(tv)==1432 and len(replay)==584 and len(fresh)==64 and len(all_photos)==1496
 assert sum(s['split']=='train' for s in tv)==1184 and sum(s['split']=='validation' for s in tv)==248
 for key in ('sampleId','sha256','decodedRgbSha256'):assert len({s[key] for s in all_photos})==1496
 groups={}
 for s in all_photos:assert groups.setdefault(s['groupId'],s['split'])==s['split'] and sha(s['path'])==s['sha256']
 assert not {s['sampleId'] for s in all_photos}&{s['sampleId'] for s in read(V8/'dataset/diagnostic.json')['samples']}
 save(d/'trainval.json',{'at':now(),'samples':tv});save(d/'replay.json',{'at':now(),'purpose':'Past584 explicitly used for gradient training AND regression selection; NOT independent evaluation.','samples':replay})
 save(d/'fresh-test.json',{'at':now(),'samples':fresh});save(d/'evaluation.json',{'at':now(),'qualityReference':'Original full frame for every path.','samples':fresh+replay})
 save(d/'seal.json',{'at':now(),'trainPhotos':1184,'trainFeatureRows':1784,'validationPhotos':248,'replayTrainingAndRegressionPhotos':584,'freshTestPhotos':64,'manifests':{n:record(d/n) for n in ('definitions.json','trainval.json','replay.json','fresh-test.json','evaluation.json')},'reviews':{str(p.relative_to(ROOT)):sha(p) for p in (d/'reviews').glob('*.json')},'priorManifests':{str(p.relative_to(ROOT)):sha(p) for p in (V12/'dataset/trainval.json',V12/'dataset/evaluation.json')}})
 print('Sealed1184train(including584replay),248validation,64fresh;648evaluation')
if __name__=='__main__':main()
