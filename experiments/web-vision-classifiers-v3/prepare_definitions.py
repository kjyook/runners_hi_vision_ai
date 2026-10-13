"""Freeze prompts and intended scenarios before generating v3 research images."""
from pathlib import Path
import hashlib, json, random

ROOT = Path(__file__).resolve().parents[2]
DEST = ROOT / '.local/vision-classifiers-v3/dataset/boards'
AXES = ['person_visible','head_down','phone_interaction','reading_or_writing']
SCENARIOS = [
 ('writing', ['yes','yes','no','yes'], 'actively writing with a pen touching a notebook, eyes and chin clearly down at the page. An unused phone lies flat far from both hands.'),
 ('reading_up', ['yes','no','no','yes'], 'actively reading a book held upright at eye height, eyes clearly directed at the page, neck erect and head not bent down. No phone in hands.'),
 ('reading_desk', ['yes','yes','no','yes'], 'actively reading an open book on the desk, one finger following printed lines, eyes and chin clearly down at that book. A phone lies untouched on the opposite side of the desk.'),
 ('phone_low', ['yes','yes','yes','no'], 'using a smartphone held in both hands just above the desk, thumbs interacting, eyes and chin clearly down toward its screen. An open book lies untouched away from the hands.'),
 ('phone_high', ['yes','no','yes','no'], 'using a smartphone held upright near eye height, gaze clearly at the phone screen and head erect. An open book lies untouched on the desk.'),
 ('looking_away', ['yes','no','no','no'], 'taking a break with hands resting away from books, head erect and eyes clearly looking sideways away from all reading material. An open book and an unused phone are visible on the desk.'),
 ('resting_head', ['yes','yes','no','no'], 'resting with forehead lying down on folded forearms on the desk, face angled fully downward, not reading or writing. An open book is off to the side untouched.'),
 ('empty', ['no','unknown','no','no'], 'an empty study seat, absolutely no person or body parts. An open book, notebook, pen, and unused phone remain on the desk.'),
]
THEMES = [
 'a quiet public-library study desk, pale wood, distant bookshelves, natural overcast window light, ordinary adults of varied genders and appearances aged 20 to 35 in muted casual clothes',
 'a modest study-room desk with grey dividers, mixed warm desk-lamp and ambient light, ordinary adults aged 22 to 40 with varied hair and skin tones in plain casual clothing',
 'a small reading-room desk with dark shelves and cream walls, neutral afternoon light, ordinary adults of varied genders and appearances aged 20 to 35, realistic glasses on some people',
]
VIEWS = {
 'front': 'Camera is the student tablet front camera centered on the far edge of the desk, facing straight toward the seated student at a medium distance, lower-chest height; head, torso, both hands and relevant desk objects visible.',
 'offset': 'Camera is the student tablet front camera placed at the left or right corner of the desk, 20 to 35 degrees off the student centerline. Alternate left/right across cells. Student is visibly off-center; book may sit to either side, at a diagonal, with other books stacked nearby. This must remain a plausible tablet-at-the-seat view, not a side photographer or overhead camera. Head, hands and action objects visible.',
 'scale': 'Camera is a student tablet front camera with realistic variation in distance and stand height: alternate a closer low tabletop camera with a farther raised tablet stand. Vary how much desk, stacked books and torso are visible. The active book or phone may be at left or right rather than directly centered. Keep the entire head, both hands and action evidence in frame. No overhead or rear view.',
}

def main():
    DEST.mkdir(parents=True,exist_ok=True)
    layout=[]
    for i in range(3): layout.append((f'train-control-{i+1}','train','control','front',i))
    for i,cat in enumerate(VIEWS): layout.append((f'train-diverse-{i+1}','train','diverse',cat,i))
    for i,cat in enumerate(VIEWS): layout.append((f'validation-{i+1}','validation',None,cat,i))
    for i,cat in enumerate(VIEWS):
        for j in range(2): layout.append((f'evaluation-{cat}-{j+1}','evaluation',None,cat,(i+j)%3))
    definitions=[]
    for n,(bid,split,arm,cat,theme) in enumerate(layout):
        scenarios=SCENARIOS.copy();random.Random(2026101200+n).shuffle(scenarios)
        cells=[{'index':i+1,'scenario':s,'expectedLabels':dict(zip(AXES,l)),'instruction':d} for i,(s,l,d) in enumerate(scenarios)]
        prompt='\n'.join([
            'Use case: photorealistic-natural.',
            'Create ONE photographic contact sheet containing exactly 8 distinct photos, arranged in exactly TWO COLUMNS and FOUR ROWS, edge-to-edge equal rectangular cells. Portrait overall canvas about 1536 by 2048. No gutters, borders, text, numbers, captions, icons or watermarks.',
            'Each cell is a different fictional adult student or an empty seat, never a real identifiable person. Realistic casual tablet-webcam snapshot quality, slight ordinary lens and indoor-light imperfections. Do not make an illustration, studio fashion photo, or staged product photograph. This is a research set of observable desk activities.',
            'Shared scene and appearance distribution: '+THEMES[theme]+'.',
            'Shared camera requirement for every cell: '+VIEWS[cat],
            'View from the camera itself; never show the capturing tablet in the foreground. Do not photograph the student from behind. Keep hands and their interaction with book, pen or smartphone readable. A visible phone must not be mistaken for a book.',
            'Exact cell contents in row-major order (left to right, then top to bottom):',
            *[f"Cell {c['index']}: {c['instruction']}" for c in cells],
            'People, clothing and desk accessories vary naturally across cells; do not correlate a clothing color or a particular identity with an action. Every cell must be a separate full scene, not a continuation of adjacent scenes. Exactly 2 columns, 4 rows.'
        ])
        pp=DEST/f'{bid}-prompt.txt'
        with pp.open('x') as f:f.write(prompt+'\n')
        definitions.append({'boardId':bid,'groupId':f'v3-family-{bid}','split':split,'arm':arm,'viewCategory':cat,'columns':2,'rows':4,'promptPath':str(pp),'promptSha256':hashlib.sha256(pp.read_bytes()).hexdigest(),'cells':cells})
    with (DEST/'definitions.json').open('x') as f:json.dump(definitions,f,ensure_ascii=False,indent=2);f.write('\n')
    print(json.dumps({'boards':len(definitions),'samples':len(definitions)*8,'path':str(DEST/'definitions.json'),'sha256':hashlib.sha256((DEST/'definitions.json').read_bytes()).hexdigest()}))

if __name__=='__main__': main()
