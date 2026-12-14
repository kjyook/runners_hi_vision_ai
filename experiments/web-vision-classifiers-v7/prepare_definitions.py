"""Prepare generation prompts and preassigned families, without model access."""
import json
import random
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / '.local/vision-classifiers-v7/dataset'
SCENES = [
    ('rest_arms', 'Upper torso folded low, forehead and face buried directly on crossed forearms on desk; crown toward camera. No book reading or phone contact.'),
    ('rest_side_arm', 'Torso folded LOW, side of head/cheek lies directly on ONE forearm FLAT ON DESK, not on raised hand. Head sideways, eyes closed, other hand idle. Show physical head-to-forearm contact clearly.'),
    ('rest_book', 'Torso folded LOW, forehead rests directly on a CLOSED paper textbook on desk; both hands lie separately on bare desk, no reading or writing. Show forehead touching book surface.'),
    ('rest_bare_desk', 'Torso folded LOW, side of head/cheek rests directly on bare desk, arms lie nearby without holding head up. Eyes closed, no reading, writing or phone touch. Show clear desk contact.'),
    ('read_down', 'Actively reading OPEN paper textbook flat on desk. Head tilted down but CLEAR GAP between face and book/desk/arms. Eyes open toward text, one fingertip traces printed line. No phone contact.'),
    ('write_down', 'Writing with a pen on paper notebook. Head inclined downward but clear air gap above desk and arms. One hand holds pen to paper, other steadies paper. No phone contact.'),
    ('forehead_hand', 'Torso mostly UPRIGHT. Forehead supported by one RAISED hand with elbow on desk, eyes closed. Head far above tabletop, not lying on forearm. Free hand on bare desk. No reading, writing or phone touch.'),
    ('read_close', 'Leaning quite close to OPEN book and reading, eyes open toward text, hand turning PAPER page. Face still visibly SUSPENDED above book with air gap; no head resting on surface or arms. No phone touch.'),
    ('phone_low', 'Actively using smartphone held low in hands above desk, thumbs touching screen. Head down toward screen but head high above desk/arms. Paper book ignored.'),
    ('phone_upright', 'Upright torso and upright head, holding smartphone vertically near eye level and tapping screen. Head not supported by hand or surface. Paper book ignored.'),
    ('look_away', 'Upright head and torso, looking sideways away from book, arms crossed but head high above arms. Idle phone on desk untouched. No reading or writing.'),
    ('empty', 'Completely EMPTY seat: no person or body parts, portraits or reflected people. Desk has paper books, notebook and idle phone, all untouched.'),
]
FAMILIES = [
    ('train-01', 'train', 'fictional East Asian man aged 26, short straight black hair, olive sweater', 'warm wood private study cubicle, lamp on right', 'centered tablet camera'),
    ('train-02', 'train', 'fictional South Asian woman aged 28, black ponytail, beige cardigan', 'bright shared reading-room desk with pale partitions', 'tablet camera slightly right of center'),
    ('validation-01', 'validation', 'fictional Black man aged 27, short curls, navy sweatshirt', 'gray fabric study cubicle with daylight from left', 'tablet camera slightly left of center'),
    ('validation-02', 'validation', 'fictional East Asian woman aged 25, straight shoulder-length hair, charcoal sweater', 'cream study booth with soft overhead light', 'centered tablet camera farther from subject'),
    ('test-01', 'test', 'fictional Middle Eastern woman aged 29, wavy dark hair tied back, teal blouse', 'quiet walnut study cubicle with warm side lamp', 'tablet camera left of center'),
    ('test-02', 'test', 'fictional white man aged 26, brown hair, blue checked shirt', 'white reading-room booth and diffuse daylight', 'centered tablet camera closer to subject'),
    ('test-03', 'test', 'fictional Black woman aged 28, natural tied-up curls, muted purple cardigan', 'light wood reading-room desk with dark blue partitions', 'tablet camera right of center'),
    ('test-04', 'test', 'fictional East Asian man aged 30, short hair, light brown sweatshirt', 'gray study booth with cool overhead light', 'centered tablet camera farther from subject'),
]

def main():
    OUT.mkdir(parents=True, exist_ok=True)
    boards = []
    for i, (bid, split, person, room, view) in enumerate(FAMILIES):
        scenes = list(SCENES)
        random.Random(20261015+i).shuffle(scenes)
        prompt = f'''Use case: photorealistic-natural. Create a photographic contact sheet for a study-posture computer-vision experiment: EXACTLY THREE COLUMNS and FOUR ROWS, twelve equally sized landscape 4:3 photos, square total canvas, thin straight white separators only, NO labels, numbers, captions or watermarks. Keep every scene inside its own cell. Each cell is an independent ordinary tablet-webcam photo with natural realistic anatomy and texture, not stylized. Same fictional adult in all occupied cells: {person}. Environment: {room}. Camera: {view}, lens around 30cm above front edge of desk, angled slightly upward toward seated subject, full visible head/upper torso, hands and relevant desk surface; NOT overhead or side profile. Use same room, clothing, camera and lighting for all twelve cells. Paper books and an idle smartphone may remain in every cell so their presence alone does not identify behavior. For resting scenes the head actually contacts the described surface; for reading/phone/hand-support scenes preserve an obvious gap above desk/forearm. Do not depict children. The contact sheet is synthetic, not real students. Exact scenes in row-major order:\n'''
        for n, (_, instruction) in enumerate(scenes, 1): prompt += f'Cell {n}: {instruction}\n'
        p = OUT / f'{bid}-prompt.txt'
        p.write_text(prompt)
        boards.append({'boardId':bid, 'split':split, 'groupId':'v7-family-'+bid,
                       'promptPath':str(p), 'rows':4, 'columns':3,
                       'scenes':[{'index':n,'scenario':s,'instruction':t} for n,(s,t) in enumerate(scenes,1)]})
    (OUT/'definitions.json').write_text(json.dumps({'schemaVersion':1,'boards':boards},indent=2))
    print(json.dumps({'boards':len(boards),'photos':len(boards)*12,'path':str(OUT/'definitions.json')}))

if __name__ == '__main__': main()
