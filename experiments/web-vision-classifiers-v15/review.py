"""Save pre-inference pixel review with explicit departures from the prompt."""
import argparse
from common import *
Y,N,U='yes','no','unknown';T,F=True,False
DEFAULTS={s:([Y,Y,N,Y,N],[T]*5) for s in ('front_read','cap_offset_read','hover_read','front_write')}
DEFAULTS.update({'chin_read':([Y,U,N,Y,N],[T]*5),'forehead_pause':([Y,U,N,N,N],[T]*5),
 'desk_rest_front':([Y,Y,N,N,Y],[T]*5),'desk_rest_side':([Y,Y,N,N,Y],[T]*5),
 'idle_visible':([Y,N,N,N,N],[T]*5),'idle_hidden_hands':([Y,N,U,N,U],[T,T,F,T,F]),
 'book_blocks_hands':([Y,N,U,N,U],[T,T,F,T,F]),'upper_only':([Y,N,U,U,U],[T,T,F,F,F]),
 'desk_only_write':([Y,U,N,Y,U],[T,F,T,T,F]),'headless_phone':([Y,U,Y,N,U],[T,F,T,T,F]),
 'empty_passer':([N,U,N,N,N],[T,F,T,T,T]),'near_occlusion':([U]*5,[F]*5)})
DEFAULTS.update({'idle_hidden_crop':DEFAULTS['idle_hidden_hands'],'book_low_head_clear':DEFAULTS['book_blocks_hands'],'phone_visible':([Y,N,Y,N,N],[T]*5)})
DEFAULTS.update({'read_one_left':([Y,Y,U,Y,N],[T,T,F,T,T]),'read_one_right':([Y,Y,U,Y,N],[T,T,F,T,T]),'read_both':DEFAULTS['cap_offset_read'],'book_high_away':DEFAULTS['book_blocks_hands'],'book_low_away':DEFAULTS['book_blocks_hands'],'book_read_hidden':([Y,N,U,Y,U],[T,T,F,T,F])})
DEFAULTS.update({'book_far_hand':DEFAULTS['read_one_left'],'book_away_hidden':DEFAULTS['book_high_away'],'book_read_visible':DEFAULTS['read_both'],'book_read_hidden':([Y,Y,U,Y,U],[T,T,F,T,F])})
def main():
 p=argparse.ArgumentParser();p.add_argument('name');p.add_argument('--notes',required=True);p.add_argument('--overrides',default='{}');a=p.parse_args();b=next(b for b in read(BASE/'dataset/definitions.json')['boards'] if b['boardId']==a.name);overrides=json.loads(a.overrides);cells={}
 for c in b['scenes']:
  y,v=DEFAULTS[c['scenario']];r={'scenario':c['scenario'],'labels':dict(zip(AXES,y)),'observable':dict(zip(AXES,v)),'notes':'Parent pixel inspection before model outputs. Unknown head angle does not automatically mean unobservable.'}
  for key,value in overrides.get(c['scenario'],{}).items():
   if isinstance(value,dict):r[key].update(value)
   else:r[key]=value
  cells[str(c['index'])]=r
 save(BASE/f'dataset/reviews/{a.name}.json',{'at':now(),'sourceSha256':sha(BASE/f'dataset/boards/{a.name}.png'),'inspectedCells':16,'modelPredictionsSeen':False,'humanReviewed':False,'reviewer':'parent pixel inspection','notes':a.notes,'cells':cells})
if __name__=='__main__':main()
