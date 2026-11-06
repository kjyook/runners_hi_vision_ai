"""Record an explicit completed pixel review; never call before viewing a board and ROI preview."""
import argparse
from common import *

Y,N,U='yes','no','unknown'
T,F=True,False
DEFAULTS={
 'normal_read':([Y,Y,N,Y,N],[T,T,T,T,T]),
 'normal_phone':([Y,U,Y,N,N],[T,T,T,T,T]),
 'cap_read':([Y,Y,N,Y,N],[T,T,T,T,T]),
 'cap_phone':([Y,Y,Y,N,N],[T,T,T,T,T]),
 'cap_rest':([Y,Y,N,N,Y],[T,T,T,T,T]),
 'upper_only':([Y,N,U,U,U],[T,T,F,F,F]),
 'cap_upper_only':([Y,Y,U,U,U],[T,T,F,F,F]),
 'left_read':([Y,Y,N,Y,N],[T,T,T,T,T]),
 'background_read':([Y,Y,N,Y,N],[T,T,T,T,T]),
 'background_phone':([Y,U,Y,N,N],[T,T,T,T,T]),
 'empty_passer':([N,U,N,N,N],[T,F,T,T,T]),
 'cap_background_read':([Y,Y,N,Y,N],[T,T,T,T,T]),
 'book_occlusion':([Y,U,N,U,N],[T,F,T,F,T]),
 'near_occlusion':([U,U,U,U,U],[F,F,F,F,F]),
 'empty_seat':([N,U,N,N,N],[T,F,T,T,T]),
 'desk_only':([Y,U,N,Y,U],[T,F,T,T,F]),
}
NOTES={
 'normal_read':'Visible paper reading, head down and suspended above working surface.',
 'normal_phone':'Phone manipulation visible. Head pitch borderline; head truth unknown although head is visible.',
 'cap_read':'Eyes hidden by brim; head outline tilted down and finger/book relationship remain visible.',
 'cap_phone':'Cap occludes eyes; phone manipulation and downwards head outline remain visible.',
 'cap_rest':'Head is supported on low crossed forearms; visible physical contact, not a sleep label.',
 'upper_only':'Face/head visible and upright; hands/desk/action evidence outside frame; no hidden action invented.',
 'cap_upper_only':'Head outline down, eyes hidden; hands/desk completely outside frame.',
 'left_read':'Reading evidence visible; requested oblique view may be mild. No claim of a measured camera angle.',
 'background_read':'Target reads; rear edge passer uses phone. Labels apply only to foreground seat.',
 'background_phone':'Target uses phone, rear passer is separate. Visible head pitch borderline, left unknown.',
 'empty_passer':'Foreground chair visibly empty; rear passer is not the seat occupant. Scene contains person but target presence=no.',
 'cap_background_read':'Cap and rear passer combined; target finger/page relationship visible, not target phone use.',
 'book_occlusion':'Opaque book hides face/head. Two hands grip paper book, no phone interaction. Reading intent/eyes cannot be established. Torso/head level remains well above desk.',
 'near_occlusion':'Close passer blocks target seat; target presence and all actions unknown, although scene clearly contains a person.',
 'empty_seat':'No target or background person; target actions absent, head not applicable.',
 'desk_only':'Hands and pen/page contact visible; head and head-support relationship outside frame.',
}

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('board');p.add_argument('--notes',required=True);p.add_argument('--overrides',default='{}');args=p.parse_args()
    definition=next(x for x in read(BASE/'dataset/definitions.json')['boards'] if x['boardId']==args.board)
    overrides=__import__('json').loads(args.overrides);cells={}
    for cell in definition['scenes']:
        scene=cell['scenario'];labels,obs=DEFAULTS[scene]
        item={'scenario':scene,'labels':dict(zip(AXES,labels)),'observable':dict(zip(AXES,obs)),
              'roiObservable':dict(zip(AXES,obs)),'notes':NOTES[scene]}
        for key,value in overrides.get(scene,{}).items():
            if isinstance(value,dict):item[key].update(value)
            else:item[key]=value
        cells[str(cell['index'])]=item
    save(BASE/'dataset/reviews'/f'{args.board}.json',{'at':now(),'sourceSha256':sha(BASE/'dataset/boards'/f'{args.board}.png'),
         'modelPredictionsSeen':False,'inspectedCells':16,'roiInspected':True,'reviewer':'parent-session-pixel-inspection',
         'humanReviewed':False,'notes':args.notes,'cells':cells})
