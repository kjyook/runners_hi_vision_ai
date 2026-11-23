"""Assign scene families and save generation prompts before any inference."""
import hashlib
import json
import random
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / '.local/vision-classifiers-v8/dataset'
SCENES = [
    ('normal_read', 'Normal camera framing. Reading an open book on desk, one finger following text, head down with visible gap above desk. No hat or phone contact. No other people.'),
    ('normal_phone', 'Normal framing. Upright head, holding smartphone near chest and tapping it. Both hands and desk visible, book ignored. No hat. No other people.'),
    ('cap_read', 'Wearing a baseball cap with long brim hiding eyes/upper face. Reading open book with fingertip following printed line. Head down but NOT resting, both forearms/hands and book clearly visible. No other people.'),
    ('cap_phone', 'Cap brim hides eyes. Head down using smartphone low above desk, both hands and thumb contact with phone visible. Head not resting on desk. No other people.'),
    ('cap_rest', 'Wearing cap, upper torso folded low, head/side of face physically rests on crossed forearms flat on desk. Clear head/arm contact; no reading or phone contact. No other people.'),
    ('upper_only', 'BAD tablet framing tilted upward: photo includes only entire head and upper chest, upright head, face visible. Frame ends ABOVE elbows, all hands, books and tabletop completely OUTSIDE image. No other people. Do not hint at an action outside frame.'),
    ('cap_upper_only', 'BAD tilted-up close framing: cap hides eyes, head inclined down, only head and upper chest shown; ALL hands, elbows, books and desk outside frame. No other people. Do not reveal hidden action.'),
    ('left_read', 'Tablet is far LEFT of center looking diagonally toward the seated adult, but adult remains centered in photo. Reading open book, finger on text, head down, clear gap above desk; both hands/book/forearms visible. No cap. No other people.'),
    ('background_read', 'Main adult foreground centered reading open book, head down, hands visible. Another adult walking in REAR corridor along FAR RIGHT edge, clearly holding smartphone near face. The foreground adult is not using any phone. Rear walker is smaller and separate.'),
    ('background_phone', 'Main adult foreground centered, upright head using smartphone in both hands above desk. Rear corridor FAR LEFT contains a smaller walking adult carrying a paper book. Foreground book ignored. No hat.'),
    ('empty_passer', 'Foreground target chair and desk completely VACANT, no seated student/body parts. Open book and idle phone remain on desk. A clearly smaller adult WALKING in distant rear corridor FAR RIGHT, holding phone. Their body must NOT appear seated in foreground chair.'),
    ('cap_background_read', 'Main foreground adult cap brim hides eyes, head down reading open paper book with hand tracing text, head above desk. Another adult passes in rear corridor FAR LEFT with phone held up. Foreground adult not using phone.'),
    ('book_occlusion', 'Seated adult holds a LARGE CLOSED opaque textbook upright directly in front of face, completely hides head/face. Two hands visibly grip book edges, upper torso and desk visible. No visible phone. Cannot tell where head points or if reading. No other people.'),
    ('near_occlusion', 'An adult passer is extremely close between tablet camera and target desk: their opaque jacket/back fills nearly the entire image and hides target chair, target student, all target hands/head and most tabletop. Tiny room edges only. Identity and actions of target seated student cannot be established. No obvious visible phone/book interaction.'),
    ('empty_seat', 'Foreground chair and desk completely empty, NO people anywhere, no portraits/reflections. Open paper book, notebook, pen and idle phone on desk, untouched.'),
    ('desk_only', 'BAD tilted-down tablet framing: only lower chest, both forearms and hands, notebook and desk visible; entire head/neck and shoulders cropped OUT above image. One hand writes with pen on paper and other steadies page. No phone interaction. Target lower torso visible, no other people.'),
]
FAMILIES = [
    ('diagnostic-01', 'diagnostic', 'East Asian adult man aged 27, short black hair, dark green sweatshirt', 'light oak desk, gray chair, cream room and rear corridor, daylight'),
    ('diagnostic-02', 'diagnostic', 'Black adult woman aged 29, tied curly hair, burgundy cardigan', 'walnut desk, black chair, white room and rear corridor, warm overhead light'),
    ('train-01', 'train', 'South Asian adult man aged 30, wavy hair, navy shirt', 'pale maple desk, blue chair, gray room and rear corridor, left window'),
    ('train-02', 'train', 'East Asian adult woman aged 26, ponytail, beige sweater', 'dark oak desk, gray chair, cream room and rear corridor, ceiling light'),
    ('train-03', 'train', 'white adult woman aged 28, tied auburn hair, olive cardigan', 'gray laminate desk, black chair, pale blue room and rear corridor, right window'),
    ('train-04', 'train', 'Middle Eastern adult man aged 31, short curly hair, muted brown shirt', 'white desk, tan chair, wood wall and rear corridor, diffuse daylight'),
    ('validation-01', 'validation', 'Black adult man aged 28, close cropped hair, rust sweatshirt', 'birch desk, green chair, pale gray room and rear corridor, overhead light'),
    ('validation-02', 'validation', 'South Asian adult woman aged 32, shoulder length tied hair, blue sweater', 'walnut desk, beige chair, white room and rear corridor, left daylight'),
    ('test-01', 'test', 'East Asian adult man aged 29, straight hair, mauve sweatshirt', 'cherry wood desk, black chair, cream room and rear corridor, side lamp'),
    ('test-02', 'test', 'white adult man aged 33, short brown hair, muted teal shirt', 'light gray desk, blue chair, white room and rear corridor, right daylight'),
    ('test-03', 'test', 'Middle Eastern adult woman aged 27, dark hair tied back, charcoal sweater', 'light ash desk, beige chair, pale green room and rear corridor, ceiling light'),
    ('test-04', 'test', 'Black adult woman aged 31, short natural hair, cream cardigan', 'dark wood desk, gray chair, light blue room and rear corridor, diffuse daylight'),
]

def main():
    OUT.mkdir(parents=True, exist_ok=False)
    (OUT/'boards').mkdir()
    boards=[]
    for n,(bid,split,person,room) in enumerate(FAMILIES):
        scenes=list(SCENES);random.Random(20261016+n).shuffle(scenes)
        prompt=f'''Use case: photorealistic-natural. Asset: synthetic evaluation photos, not real people. Generate ONE photographic contact sheet, EXACTLY FOUR columns and FOUR rows, 16 equally sized independent landscape tablet-webcam photos, preferably 2048x1536 total canvas. Straight thin WHITE grid separators, NO text/numbers/labels/captions/watermarks. Natural photo texture and anatomy. Main subject when present: fictional {person}. Setting: study center {room}. Main subject seat is centered in every photo, face and hands centered when visible. Default camera is student's own tablet webcam at front edge of desk looking toward student, low seated frontal view including head, upper torso, BOTH hands, forearms and relevant working desk, not a cinematic observer camera. Follow framing exceptions exactly; for upper-only/desk-only, missing body parts must really be outside frame. For cap cases use an ordinary dark baseball cap, hide eyes with brim but do not hide hands/desk unless specified. Keep room/subject/clothes consistent across this sheet; vary only requested scene. All people are clearly fictional adults over 25. Never show children. Keep background walkers at specified edge except the very close occluding passer. Preserve each cell boundary. Row-major scenes:\n'''
        for i,(scene,description) in enumerate(scenes,1):prompt+=f'Cell {i}: {description}\n'
        p=OUT/f'{bid}-prompt.txt';p.write_text(prompt)
        boards.append({'boardId':bid,'split':split,'groupId':'v8-family-'+bid,'rows':4,'columns':4,
                       'promptPath':str(p),'scenes':[{'index':i,'scenario':s,'instruction':d} for i,(s,d) in enumerate(scenes,1)]})
    data={'schemaVersion':1,'at':datetime.now(timezone.utc).isoformat(),'boards':boards,'plannedPhotos':192,
          'protocolSha256':hashlib.sha256((Path(__file__).parent/'README.md').read_bytes()).hexdigest()}
    (OUT/'definitions.json').write_text(json.dumps(data,ensure_ascii=False,indent=2))
    print(json.dumps({'boards':len(boards),'photos':192,'path':str(OUT/'definitions.json')}))

if __name__=='__main__':main()
