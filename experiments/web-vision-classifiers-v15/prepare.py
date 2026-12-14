"""Pin disjoint new families, scene order and protocol before generation."""
import hashlib,json,random
from datetime import datetime,timezone
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v15'
SCENES=[('read_one_left',
  'Study an open book with HEAD BOWED clearly down and face hovering well above arms. ONLY hand at '
  'image LEFT is visible, index finger tracing text. Opposite arm descends straight BELOW desk '
  'into lap; the other hand is COMPLETELY OUT OF VIEW, no wrist or fingers peeking from book edge. '
  'No phone visible. Subject sits slightly to image right.'),
 ('read_one_right',
  'HEAD BOWED reading open book, face clearly elevated. ONLY hand at image RIGHT is visible '
  'touching page. The other arm descends below table on image LEFT and wrist/hand/fingers are '
  'FULLY outside lower frame. No phone visible. Subject sits slightly to image left.'),
 ('book_far_hand',
  'Head DOWN reading wide OPEN book on desk at slight oblique angle. Near hand points to text; '
  'book tilted just enough to COMPLETELY OCCLUDE far hand and wrist. One hand clearly visible, no '
  'part of opposite hand visible. Head elevated from arms with air gap. No phone.'),
 ('read_both',
  'Wear plain cap. HEAD clearly DOWN reading OPEN book flat on desk, face elevated. BOTH bare '
  'hands, wrists and forearms fully visible at OUTER LOWER corners of book, separated from book '
  'edges and unobscured. One index finger follows text. Camera wide enough to see both hands '
  'completely. No phone.'),
 ('book_read_hidden',
  'A large OPEN book stands on support at chest height, hides both hands/forearms and desktop '
  'contact. Entire head and neck remain visible above book. HEAD is clearly bowed toward pages, '
  'eyes aimed at inside pages reading. Do not show any hand or phone. Face clearly above top book '
  'edge, not resting on it.'),
 ('book_away_hidden',
  'Student upright facing sideways away from an open large book propped vertically on stand across '
  'lower half of image. Book hides BOTH hands and forearms completely; head and upper torso '
  'visible above book. Cannot see lap or desk contact behind book. Not reading, no visible phone.'),
 ('book_read_visible',
  'OPEN book on angled stand below chest. Adult clearly reading with HEAD bowed toward pages. BOTH '
  'hands/wrists visible at OUTER SIDES of stand, one finger pointing at text; both forearms and '
  'gap below head clearly visible. No phone. Camera framing wide enough for all hands.'),
 ('idle_visible',
  'Open book in front, head UPRIGHT looking clearly SIDEWAYS away from book. Both hands and '
  'forearms fully visible resting away from pages. Not reading or writing, no phone, no face '
  'contact with arms.'),
 ('idle_hidden_hands',
  'Open book occupies foreground bottom, student UPRIGHT looking SIDEWAYS away from book. Entire '
  'head and upper torso visible but BOTH hands and forearms hidden BELOW table edge/frame; no '
  'hands or wrist visible anywhere. Arms descend to lap. Not reading; activity in lap is '
  'unknowable. Do not show phone.'),
 ('front_write',
  'Head clearly bowed DOWN toward notebook; pen touching paper actively writing. Head elevated '
  'above arms, no face contact. Full head and both hands/forearms visible, no phone.'),
 ('phone_visible',
  'Whole head UPRIGHT at level, gaze forwards. BOTH hands/forearms fully visible holding a '
  'smartphone at mid chest, thumbs touching screen. Phone clearly recognizable, closed book flat '
  'and untouched on desk. No writing, no head resting on arms.'),
 ('desk_rest_front',
  'Forehead rests DIRECTLY ON folded forearms on desktop; head supported at desk height. Show '
  'unmistakable face-arm contact and both forearms. Closed book aside untouched, no phone.'),
 ('desk_rest_side',
  'Wear plain cap and lay CHEEK directly on forearm flat on desk, oblique front webcam view. Head '
  'touching forearm at desk height, not leaning above book. Closed book aside, no phone.'),
 ('upper_only',
  'Upward tilted front webcam shows full level upright head, shoulders and upper chest only. '
  'Hands, forearms and all desktop completely OUTSIDE lower frame. No readable action below '
  'frame.'),
 ('empty_passer',
  'Foreground target chair EMPTY, desk and closed book visible. One small distant adult walking '
  'corridor behind the chair. No student in target seat.'),
 ('near_occlusion',
  'Nearby passerby opaque dark jacket covers nearly ENTIRE frame blocking target chair, desk, head '
  'and hands. No recognizable target person, book or phone; target presence unknowable.')]
FAMILIES=[('train-01',
  'train',
  'East Asian adult woman aged46, straight black bob, plain muted teal sweater',
  'light birch desk, maroon chair, cream wall; camera slightly right of center'),
 ('train-02',
  'train',
  'Black adult man aged52, salt and pepper beard, plain beige henley',
  'dark walnut desk, gray chair, pale sage wall; tablet angled slightly left'),
 ('train-03',
  'train',
  'white adult man aged39, curly red hair and glasses, plain slate blue sweater',
  'ivory desk, olive chair, light tan wall; moderately low tablet camera'),
 ('train-04',
  'train',
  'South Asian adult woman aged55, black hair streaked gray tied back, plain terracotta blouse',
  'oak desk, navy chair, pale blue wall; camera slightly left of center'),
 ('train-05',
  'train',
  'Latina adult woman aged37, shoulder-length dark waves, plain forest green cardigan',
  'gray desk, cream chair, pale peach wall; moderately high tablet camera'),
 ('train-06',
  'train',
  'Middle Eastern adult man aged44, short dark hair and beard, plain dusty mauve shirt',
  'pale beech desk, charcoal chair, off-white wall; near centered camera'),
 ('validation-01',
  'validation',
  'white adult woman aged43, dark blonde ponytail, plain burgundy top',
  'walnut desk, muted green chair, warm white wall; slightly oblique camera'),
 ('validation-02',
  'validation',
  'East Asian adult man aged61, short gray hair, rimless glasses, plain blue-gray shirt',
  'white desk, brown chair, pale lavender wall; low centered tablet camera'),
 ('test-01',
  'test',
  'Black adult woman aged49, short natural coils, plain warm gray blouse',
  'honey oak desk, rust chair, pale mint wall; camera left of center'),
 ('test-02',
  'test',
  'South Asian adult man aged41, black hair with slight side part and mustache, plain mustard '
  'pullover',
  'ivory desk, navy chair, pale gray wall; moderately low front camera'),
 ('test-03',
  'test',
  'white adult woman aged59, short silver hair and rectangular glasses, plain muted plum sweater',
  'light gray desk, pale blue chair, beige wall; camera right of center'),
 ('test-04',
  'test',
  'East Asian adult man aged35, short wavy black hair, plain olive brown shirt',
  'dark oak desk, tan chair, pale blue wall; slightly elevated front tablet camera')]
def main():
 d=BASE/'dataset';d.mkdir(parents=True,exist_ok=False);(d/'boards').mkdir();boards=[]
 for j,(bid,split,person,room) in enumerate(FAMILIES):
  scenes=list(SCENES);random.Random(20261547+j).shuffle(scenes)
  prompt=f'''Use case: photorealistic-natural. ONE contact sheet, exactly FOUR columns and FOUR rows of16 equal landscape photographs, preferably2048x1536 total, thin straight WHITE separators. No captions, numbers, logos, overlay text or watermark. Fictional ADULT: {person}. Quiet study center: {room}, distant rear corridor. SAME adult, clothing and room throughout this sheet. All photographs from a TABLET FRONT WEBCAM on the FRONT EDGE of the student's own desk looking toward the seated adult, NOT from a bystander. Normal framing includes head, torso, both hands/forearms and desk. Follow requested missing-head/hidden-hands crops exactly: when hands are hidden, DO NOT invent visible hands on book. Natural realistic anatomy, soft overhead light. Distinguish face lying ON arms from hovering above a book, and visible arms from arms hidden in lap. No extra people or props unless specified. All people clearly adult age30+, no real identity, no children. Row-major cells:\n'''
  for i,(name,description) in enumerate(scenes,1):prompt+=f'Cell {i}: {description}\n'
  p=d/f'{bid}-prompt.txt';p.write_text(prompt)
  boards.append({'boardId':bid,'split':split,'groupId':'v15-family-'+bid,'rows':4,'columns':4,'promptPath':str(p),'scenes':[{'index':i,'scenario':name,'instruction':desc} for i,(name,desc) in enumerate(scenes,1)]})
 result={'at':datetime.now(timezone.utc).isoformat(),'boards':boards,'plannedPhotos':192,'protocolSha256':hashlib.sha256((Path(__file__).parent/'README.md').read_bytes()).hexdigest()}
 with (d/'definitions.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 print('Pinned12families /192photos /96train32validation64test')
if __name__=='__main__':main()
