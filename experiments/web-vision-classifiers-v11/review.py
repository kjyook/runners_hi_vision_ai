"""Record actual pixel inspection before model predictions; overrides are explicit."""
import argparse
from common import *
Y,N,U='yes','no','unknown';T,F=True,False
DEFAULTS={name:([Y,Y,N,Y,N],[T]*5) for name in ('front_write','cap_offcenter_read','low_hover_read','side_read','cap_background_read','edge_write')}
DEFAULTS.update({
 'chin_read':([Y,U,N,Y,N],[T]*5),'idle_open_book':([Y,N,N,N,N],[T]*5),'forehead_pause':([Y,U,N,N,N],[T]*5),
 'desk_rest_front':([Y,Y,N,N,Y],[T]*5),'desk_rest_side':([Y,Y,N,N,Y],[T]*5),
 'desk_only_write':([Y,U,N,Y,U],[T,F,T,T,F]),'head_cropped_phone':([Y,U,Y,N,U],[T,F,T,T,F]),
 'upper_only':([Y,N,U,U,U],[T,T,F,F,F]),'empty_passer':([N,U,N,N,N],[T,F,T,T,T]),'near_occlusion':([U]*5,[F]*5)})

def main():
 p=argparse.ArgumentParser();p.add_argument('name');p.add_argument('--overrides',default='{}');p.add_argument('--notes',required=True);a=p.parse_args()
 definition=next(b for b in read(BASE/'dataset/definitions.json')['boards'] if b['boardId']==a.name)
 overrides=json.loads(a.overrides);cells={}
 for cell in definition['scenes']:
  label,visible=DEFAULTS[cell['scenario']]
  row={'scenario':cell['scenario'],'labels':dict(zip(AXES,label)),'observable':dict(zip(AXES,visible)),
       'notes':'Parent inspected original full-frame pixels. Ambiguous head angle retained as unknown, not automatically unobservable.'}
  for k,v in overrides.get(cell['scenario'],{}).items():
   if isinstance(v,dict):row[k].update(v)
   else:row[k]=v
  cells[str(cell['index'])]=row
 save(BASE/'dataset/reviews'/f'{a.name}.json',{'at':now(),'sourceSha256':sha(BASE/f'dataset/boards/{a.name}.png'),
      'inspectedCells':16,'modelPredictionsSeen':False,'humanReviewed':False,'reviewer':'parent pixel inspection','notes':a.notes,'cells':cells})

if __name__=='__main__':main()
