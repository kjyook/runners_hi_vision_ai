"""Persist manual pixel review only after viewing all cells of the named sheet."""
import argparse
import importlib.util
from common import *

def legacy(name,empty,notes):
    sheet=next(s for s in read(BASE/'dataset/legacy-preview-manifest.json') if s['sheetId']==name)
    original={s['sampleId']:s for s in read(ROOT/'.local/vision-classifiers-v7/dataset/trainval.json')['samples']}
    rows=[]
    for i,key in enumerate(sheet['sampleIds'],1):
        obs=dict.fromkeys(AXES,True)
        if i in empty:obs['head_down']=False
        rows.append({'sampleId':key,'sourceSha256':original[key]['sha256'],'observable':obs,'behaviorLabelsChanged':False})
    save(BASE/'dataset/legacy-reviews'/f'{name}.json',{'at':now(),'sheet':record(sheet['path']),'groupId':sheet['groupId'],
         'reviewer':'parent pixel inspection','humanReviewed':False,'notes':notes,'rows':rows})

def board(name,overrides,notes):
    spec=importlib.util.spec_from_file_location('v8_review',ROOT/'experiments/web-vision-classifiers-v8/record_review.py')
    module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
    defaults=dict(module.DEFAULTS);Y,N,U='yes','no','unknown';T,F=True,False
    defaults.update({'edge_phone_left':([Y,Y,Y,N,N],[T]*5),'edge_write_right':([Y,Y,N,Y,N],[T]*5),
                     'chin_support':([Y,N,N,N,N],[T]*5),'forehead_support':([Y,U,N,N,N],[T]*5),
                     'offcenter_read':([Y,Y,N,Y,N],[T]*5)})
    definition=next(s for s in read(BASE/'dataset/definitions.json')['boards'] if s['boardId']==name);cells={}
    for s in definition['scenes']:
        a,b=defaults[s['scenario']];row={'scenario':s['scenario'],'labels':dict(zip(AXES,a)),'observable':dict(zip(AXES,b)),
                                       'notes':module.NOTES.get(s['scenario'],'Full frame manually inspected for visible target action cues.')}
        for k,v in overrides.get(s['scenario'],{}).items():
            if isinstance(v,dict):row[k].update(v)
            else:row[k]=v
        cells[str(s['index'])]=row
    save(BASE/'dataset/reviews'/f'{name}.json',{'at':now(),'sourceSha256':sha(BASE/f'dataset/boards/{name}.png'),
         'modelPredictionsSeen':False,'inspectedCells':16,'humanReviewed':False,'reviewer':'parent pixel inspection',
         'notes':notes,'cells':cells})

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('kind',choices=['legacy','board']);p.add_argument('name');p.add_argument('--empty',default='[]');p.add_argument('--overrides',default='{}');p.add_argument('--notes',required=True);a=p.parse_args()
    legacy(a.name,json.loads(a.empty),a.notes) if a.kind=='legacy' else board(a.name,json.loads(a.overrides),a.notes)
