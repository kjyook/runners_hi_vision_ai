"""Pin disjoint new families, scene order and protocol before generation."""
import hashlib,json,random
from datetime import datetime,timezone
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v13'
SCENES=[('idle_hidden_hands',
  'Open book occupies foreground bottom, student UPRIGHT looking SIDEWAYS away from book. Entire head and '
  'upper torso visible but BOTH hands and forearms hidden BELOW table edge/frame; no hands or wrist visible '
  'anywhere. Arms descend to lap. Not reading; activity in lap is unknowable. Do not show phone.'),
 ('idle_hidden_crop',
  'Front webcam framed slightly high: entire upright HEAD, shoulders and torso visible, forearms and hands '
  'entirely BELOW bottom edge. Small strip of open book at bottom. Gaze distinctly SIDEWAYS, not down, not '
  'reading. No hand, wrist or phone visible; lap action unknowable.'),
 ('book_blocks_hands',
  'Student upright facing sideways away from an open large book propped vertically on stand across lower '
  'half of image. Book hides BOTH hands and forearms completely; head and upper torso visible above book. '
  'Cannot see lap or desk contact behind book. Not reading, no visible phone.'),
 ('book_low_head_clear',
  'A wide opaque book on stand blocks all hands and forearms across lower frame. Upright HEAD AND NECK FULLY '
  'VISIBLE above the book. Head level, gaze clearly SIDEWAYS away from book, no head downward tilt. No hands '
  'or phone visible; desk contact hidden. Not reading.'),
 ('idle_visible',
  'Open book in front, head UPRIGHT looking clearly SIDEWAYS away from book. Both hands and forearms fully '
  'visible resting away from pages. Not reading or writing, no phone, no face contact with arms.'),
 ('phone_visible',
  'Whole head UPRIGHT at level, gaze forwards. BOTH hands/forearms fully visible holding a smartphone at mid '
  'chest, thumbs touching screen. Phone clearly recognizable, closed book flat and untouched on desk. No '
  'writing, no head resting on arms.'),
 ('cap_offset_read',
  'Wear plain baseball cap; subject at LEFT third of image, empty desk extending on right. Head bowed at '
  'OPEN book, finger following text. Show BOTH hands/forearms and clear gap between face and arms. Head '
  'stays elevated, not resting. No phone.'),
 ('hover_read',
  'Lean forward very close to open book with face hovering ABOVE arms and book, visibly not touching. Eyes '
  'DOWN at text, index finger tracing page. All hands/forearms visible, clear gap under face. No phone.'),
 ('front_write',
  'Head clearly bowed DOWN toward notebook; pen touching paper actively writing. Head elevated above arms, '
  'no face contact. Full head and both hands/forearms visible, no phone.'),
 ('desk_rest_front',
  'Forehead rests DIRECTLY ON folded forearms on desktop; head supported at desk height. Show unmistakable '
  'face-arm contact and both forearms. Closed book aside untouched, no phone.'),
 ('desk_rest_side',
  'Wear plain cap and lay CHEEK directly on forearm flat on desk, oblique front webcam view. Head touching '
  'forearm at desk height, not leaning above book. Closed book aside, no phone.'),
 ('upper_only',
  'Upward tilted front webcam shows full level upright head, shoulders and upper chest only. Hands, forearms '
  'and all desktop completely OUTSIDE lower frame. No readable action below frame.'),
 ('desk_only_write',
  'Downward tilted front webcam. ENTIRE head and upper shoulders are ABOVE/outside frame. Lower torso, BOTH '
  'hands/forearms and desk visible; pen tip touching notebook actively writing. No phone, no visible head.'),
 ('headless_phone',
  'Downward tilted front webcam. ENTIRE head and upper shoulders outside TOP frame. Both hands operating '
  'smartphone with thumb on screen, lower torso and closed book on desk visible. No writing, no visible '
  'head.'),
 ('empty_passer',
  'Foreground target chair EMPTY, desk and closed book visible. One small distant adult walking corridor '
  'behind the chair. No student in target seat.'),
 ('near_occlusion',
  'Nearby passerby opaque dark jacket covers nearly ENTIRE frame blocking target chair, desk, head and '
  'hands. No recognizable target person, book or phone; target presence unknowable.')]
FAMILIES=[('train-01',
  'train',
  'East Asian adult woman aged44, short black bob, plain olive cardigan',
  'cream table, navy chair, light gray walls'),
 ('train-02',
  'train',
  'Black adult man aged50, close cropped graying hair, plain rust sweatshirt',
  'oak table, charcoal chair, cream walls'),
 ('train-03',
  'train',
  'white adult man aged38, curly auburn hair, plain denim blue shirt',
  'gray table, mustard chair, pale sage walls'),
 ('train-04',
  'train',
  'South Asian adult woman aged52, black hair tied in bun, plain plum blouse',
  'walnut table, tan chair, pale yellow walls'),
 ('train-05',
  'train',
  'Middle Eastern adult man aged41, short dark beard, plain cream sweater',
  'white table, teal chair, beige walls'),
 ('train-06',
  'train',
  'Latino adult woman aged46, short wavy dark hair, plain slate top',
  'pine table, dark red chair, pale blue walls'),
 ('validation-01',
  'validation',
  'Black adult woman aged35, hair in low braids, plain dark green sweater',
  'light gray table, burnt orange chair, ivory walls'),
 ('validation-02',
  'validation',
  'East Asian adult man aged56, short salt and pepper hair, plain burgundy polo',
  'dark oak table, beige chair, sage walls'),
 ('test-01',
  'test',
  'white adult woman aged42, medium brown ponytail, plain dusty rose shirt',
  'light birch table, charcoal green chair, cream walls'),
 ('test-02',
  'test',
  'South Asian adult man aged48, black hair gray at sides and rectangular glasses, plain turquoise sweater',
  'ivory table, brown chair, gray walls'),
 ('test-03',
  'test',
  'Black adult woman aged53, cropped salt and pepper natural hair, plain ochre blouse',
  'walnut table, navy chair, pale mint walls'),
 ('test-04',
  'test',
  'East Asian adult man aged40, short black hair, plain charcoal zip cardigan',
  'pale oak table, burgundy chair, light beige walls')]
def main():
 d=BASE/'dataset';d.mkdir(parents=True,exist_ok=False);(d/'boards').mkdir();boards=[]
 for j,(bid,split,person,room) in enumerate(FAMILIES):
  scenes=list(SCENES);random.Random(20261347+j).shuffle(scenes)
  prompt=f'''Use case: photorealistic-natural. ONE contact sheet, exactly FOUR columns and FOUR rows of16 equal landscape photographs, preferably2048x1536 total, thin straight WHITE separators. No captions, numbers, logos, overlay text or watermark. Fictional ADULT: {person}. Quiet study center: {room}, distant rear corridor. SAME adult, clothing and room throughout this sheet. All photographs from a TABLET FRONT WEBCAM on the FRONT EDGE of the student's own desk looking toward the seated adult, NOT from a bystander. Normal framing includes head, torso, both hands/forearms and desk. Follow requested missing-head/hidden-hands crops exactly: when hands are hidden, DO NOT invent visible hands on book. Natural realistic anatomy, soft overhead light. Distinguish face lying ON arms from hovering above a book, and visible arms from arms hidden in lap. No extra people or props unless specified. All people clearly adult age30+, no real identity, no children. Row-major cells:\n'''
  for i,(name,description) in enumerate(scenes,1):prompt+=f'Cell {i}: {description}\n'
  p=d/f'{bid}-prompt.txt';p.write_text(prompt)
  boards.append({'boardId':bid,'split':split,'groupId':'v13-family-'+bid,'rows':4,'columns':4,'promptPath':str(p),'scenes':[{'index':i,'scenario':name,'instruction':desc} for i,(name,desc) in enumerate(scenes,1)]})
 result={'at':datetime.now(timezone.utc).isoformat(),'boards':boards,'plannedPhotos':192,'protocolSha256':hashlib.sha256((Path(__file__).parent/'README.md').read_bytes()).hexdigest()}
 with (d/'definitions.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 print('Pinned12families /192photos /96train32validation64test')
if __name__=='__main__':main()
