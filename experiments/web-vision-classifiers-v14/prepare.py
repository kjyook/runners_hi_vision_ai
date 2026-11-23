"""Pin disjoint new families, scene order and protocol before generation."""
import hashlib,json,random
from datetime import datetime,timezone
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v14'
SCENES=[('read_one_left',
  'Lean very close over an OPEN book, eyes clearly DOWN reading. Face HOVERS with clear air gap above '
  'book and arms, not resting. Show ONLY the hand on image LEFT tracing text. The other hand is '
  'COMPLETELY HIDDEN under/behind the open book at image RIGHT, with only forearm visible. No second '
  'hand, fingers or wrist anywhere; unseen hand activity unknowable. No visible phone.'),
 ('read_one_right',
  'Bend head DOWN toward OPEN book, actively tracing words with ONLY the hand on image RIGHT. Hide the '
  'other hand COMPLETELY below table edge on image LEFT, sleeve ends outside frame. Both shoulders and '
  'head visible. Clear gap under face, not resting. Do not show a second hand, wrist, fingers or '
  'phone.'),
 ('read_both',
  'Wear plain baseball cap; subject at LEFT third of image, empty desk extending on right. Head bowed '
  'at OPEN book, finger following text. Show BOTH hands/forearms and clear gap between face and arms. '
  'Head stays elevated, not resting. No phone.'),
 ('book_high_away',
  'Student upright facing sideways away from an open large book propped vertically on stand across '
  'lower half of image. Book hides BOTH hands and forearms completely; head and upper torso visible '
  'above book. Cannot see lap or desk contact behind book. Not reading, no visible phone.'),
 ('book_low_away',
  'A wide opaque book on stand blocks all hands and forearms across lower frame. Upright HEAD AND NECK '
  'FULLY VISIBLE above the book. Head level, gaze clearly SIDEWAYS away from book, no head downward '
  'tilt. No hands or phone visible; desk contact hidden. Not reading.'),
 ('book_read_hidden',
  'Open large book propped upright across bottom half of frame hides BOTH hands and forearms fully. '
  'Entire head and neck visible above book, head mostly LEVEL, eyes CLEARLY directed down toward inside '
  'pages: reading the book. No writing, no visible hand or phone. Book occludes desk contact behind '
  'it.'),
 ('idle_hidden_hands',
  'Open book occupies foreground bottom, student UPRIGHT looking SIDEWAYS away from book. Entire head '
  'and upper torso visible but BOTH hands and forearms hidden BELOW table edge/frame; no hands or wrist '
  'visible anywhere. Arms descend to lap. Not reading; activity in lap is unknowable. Do not show '
  'phone.'),
 ('idle_visible',
  'Open book in front, head UPRIGHT looking clearly SIDEWAYS away from book. Both hands and forearms '
  'fully visible resting away from pages. Not reading or writing, no phone, no face contact with arms.'),
 ('front_write',
  'Head clearly bowed DOWN toward notebook; pen touching paper actively writing. Head elevated above '
  'arms, no face contact. Full head and both hands/forearms visible, no phone.'),
 ('phone_visible',
  'Whole head UPRIGHT at level, gaze forwards. BOTH hands/forearms fully visible holding a smartphone '
  'at mid chest, thumbs touching screen. Phone clearly recognizable, closed book flat and untouched on '
  'desk. No writing, no head resting on arms.'),
 ('desk_rest_front',
  'Forehead rests DIRECTLY ON folded forearms on desktop; head supported at desk height. Show '
  'unmistakable face-arm contact and both forearms. Closed book aside untouched, no phone.'),
 ('desk_rest_side',
  'Wear plain cap and lay CHEEK directly on forearm flat on desk, oblique front webcam view. Head '
  'touching forearm at desk height, not leaning above book. Closed book aside, no phone.'),
 ('upper_only',
  'Upward tilted front webcam shows full level upright head, shoulders and upper chest only. Hands, '
  'forearms and all desktop completely OUTSIDE lower frame. No readable action below frame.'),
 ('headless_phone',
  'Downward tilted front webcam. ENTIRE head and upper shoulders outside TOP frame. Both hands '
  'operating smartphone with thumb on screen, lower torso and closed book on desk visible. No writing, '
  'no visible head.'),
 ('empty_passer',
  'Foreground target chair EMPTY, desk and closed book visible. One small distant adult walking '
  'corridor behind the chair. No student in target seat.'),
 ('near_occlusion',
  'Nearby passerby opaque dark jacket covers nearly ENTIRE frame blocking target chair, desk, head and '
  'hands. No recognizable target person, book or phone; target presence unknowable.')]
FAMILIES=[('train-01',
  'train',
  'East Asian adult man aged47, short dark hair and thin mustache, plain sage pullover',
  'white desk, brown chair, pale peach wall'),
 ('train-02',
  'train',
  'white adult woman aged51, short curly blonde hair, plain navy blouse',
  'oak desk, cream chair, gray wall'),
 ('train-03',
  'train',
  'South Asian adult man aged36, thick wavy dark hair, plain maroon shirt',
  'pale gray desk, dark green chair, cream wall'),
 ('train-04',
  'train',
  'Black adult woman aged43, shoulder length natural curls, plain light blue cardigan',
  'walnut desk, tan chair, pale gray wall'),
 ('train-05',
  'train',
  'Latino adult man aged54, salt and pepper hair, plain ochre knit shirt',
  'birch desk, navy chair, light mint wall'),
 ('train-06',
  'train',
  'Middle Eastern adult woman aged39, dark tied hair, plain rose sweater',
  'ivory desk, burgundy chair, pale sage wall'),
 ('validation-01',
  'validation',
  'East Asian adult woman aged58, graying cropped bob, plain charcoal blouse',
  'beech desk, teal chair, beige wall'),
 ('validation-02',
  'validation',
  'Black adult man aged39, short beard and closely cropped hair, plain olive top',
  'gray desk, orange chair, pale blue wall'),
 ('test-01',
  'test',
  'South Asian adult woman aged45, long dark hair in bun, thin round eyeglasses, plain cream cardigan',
  'dark oak desk, blue chair, warm gray wall'),
 ('test-02',
  'test',
  'white adult man aged57, short white hair and trimmed beard, plain moss green polo',
  'white desk, burgundy chair, pale yellow wall'),
 ('test-03',
  'test',
  'East Asian adult woman aged34, dark shoulder length hair, plain rust blouse',
  'birch desk, charcoal chair, light blue wall'),
 ('test-04',
  'test',
  'Black adult man aged48, short natural hair and clean shaven face, plain muted purple shirt',
  'gray oak desk, beige chair, ivory wall')]
def main():
 d=BASE/'dataset';d.mkdir(parents=True,exist_ok=False);(d/'boards').mkdir();boards=[]
 for j,(bid,split,person,room) in enumerate(FAMILIES):
  scenes=list(SCENES);random.Random(20261447+j).shuffle(scenes)
  prompt=f'''Use case: photorealistic-natural. ONE contact sheet, exactly FOUR columns and FOUR rows of16 equal landscape photographs, preferably2048x1536 total, thin straight WHITE separators. No captions, numbers, logos, overlay text or watermark. Fictional ADULT: {person}. Quiet study center: {room}, distant rear corridor. SAME adult, clothing and room throughout this sheet. All photographs from a TABLET FRONT WEBCAM on the FRONT EDGE of the student's own desk looking toward the seated adult, NOT from a bystander. Normal framing includes head, torso, both hands/forearms and desk. Follow requested missing-head/hidden-hands crops exactly: when hands are hidden, DO NOT invent visible hands on book. Natural realistic anatomy, soft overhead light. Distinguish face lying ON arms from hovering above a book, and visible arms from arms hidden in lap. No extra people or props unless specified. All people clearly adult age30+, no real identity, no children. Row-major cells:\n'''
  for i,(name,description) in enumerate(scenes,1):prompt+=f'Cell {i}: {description}\n'
  p=d/f'{bid}-prompt.txt';p.write_text(prompt)
  boards.append({'boardId':bid,'split':split,'groupId':'v14-family-'+bid,'rows':4,'columns':4,'promptPath':str(p),'scenes':[{'index':i,'scenario':name,'instruction':desc} for i,(name,desc) in enumerate(scenes,1)]})
 result={'at':datetime.now(timezone.utc).isoformat(),'boards':boards,'plannedPhotos':192,'protocolSha256':hashlib.sha256((Path(__file__).parent/'README.md').read_bytes()).hexdigest()}
 with (d/'definitions.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 print('Pinned12families /192photos /96train32validation64test')
if __name__=='__main__':main()
