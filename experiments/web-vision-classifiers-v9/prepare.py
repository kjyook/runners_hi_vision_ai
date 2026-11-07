"""Seal new identities, scenes and splits before image generation."""
import hashlib
import importlib.util
import json
import random
from datetime import datetime, timezone
from pathlib import Path

ROOT=Path(__file__).resolve().parents[2]
BASE=ROOT/'.local/vision-classifiers-v9'
spec=importlib.util.spec_from_file_location('v8_prepare',ROOT/'experiments/web-vision-classifiers-v8/prepare.py')
old=importlib.util.module_from_spec(spec);spec.loader.exec_module(old)
lookup=dict(old.SCENES)
SCENES=[(k,lookup[k]) for k in ('cap_read','cap_phone','cap_rest','cap_background_read','background_read','empty_passer','upper_only','cap_upper_only','desk_only','near_occlusion','book_occlusion')]+[
 ('edge_phone_left','Full head/torso/hands/desk visible, adult sits center-right and holds smartphone using BOTH hands near FAR LEFT border of photo, phone fully visible in leftmost 12 percent, touching phone with thumb, head tilted down toward it. Do not cut off the phone or fingers. No hat or other people. Open book ignored.'),
 ('edge_write_right','Full head/torso/hands/desk visible, adult sits slightly LEFT of center. Writing with pen in notebook near FAR RIGHT edge, pen-to-paper contact and notebook fully visible in rightmost 12 percent of photo. Head down but far above desk, no phone. Do not cut off the writing hand. No other people.'),
 ('chin_support','Normal full framing, seated adult sits UPRIGHT resting chin in raised hand, elbow on desk, face well above desk. Clearly looking sideways away from open book and idle phone; other hand relaxed on desk. Not folded onto desk. No hat or other people.'),
 ('forehead_support','Normal full framing, seated adult sits UPRIGHT touching forehead with raised palm, elbow on desk, face/head clearly well above desk. Head slightly inclined but NOT folded onto desk or low forearm. Open book and idle phone untouched, other hand relaxed. No hat or other people.'),
 ('offcenter_read','Camera is positioned diagonally near right corner of desk, adult sits markedly LEFT of image center but entire head, both hands, open book and desk remain visible. Reading printed book on desk with finger on line, head down and suspended well above desk, no phone or hat or other people.')]
FAMILIES=[
 ('train-01','train','fictional East Asian adult woman aged 35, short straight hair, muted plum knit top','pale beech desk, green chair, light gray study room'),
 ('train-02','train','fictional Black adult man aged 36, short hair, tan sweatshirt','dark brown desk, blue chair, white study room'),
 ('validation-01','validation','fictional South Asian adult woman aged 34, long braided hair, gray blue blouse','gray oak desk, cream chair, warm beige study room'),
 ('validation-02','validation','fictional white adult man aged 38, brown hair, muted brick cardigan','white desk, black chair, pale green study room'),
 ('test-01','test','fictional East Asian adult man aged 37, short hair, olive button shirt','birch desk, maroon chair, pale blue study room'),
 ('test-02','test','fictional Black adult woman aged 35, braids tied back, gray hoodie','walnut desk, white chair, cream study room'),
 ('test-03','test','fictional Middle Eastern adult man aged 39, wavy hair, slate blue sweater','light maple desk, dark green chair, gray study room'),
 ('test-04','test','fictional white adult woman aged 36, short chestnut hair, tan cardigan','dark gray desk, blue chair, white study room')]

def main():
 d=BASE/'dataset';d.mkdir(parents=True,exist_ok=False);(d/'boards').mkdir();boards=[]
 for j,(bid,split,person,room) in enumerate(FAMILIES):
  scenes=list(SCENES);random.Random(20261026+j).shuffle(scenes)
  prompt=f'''Use case: photorealistic-natural. Synthetic robustness evaluation photographs of fictional ADULTS age 30+. Generate ONE photographic contact sheet with EXACTLY FOUR columns and FOUR rows,16 equal independent landscape photos, preferably2048x1536 total. Thin straight WHITE separators. NO text, numbers, labels, captions or watermark. Natural realistic anatomy, correct hands. Subject: {person}. Setting: quiet study center, {room}, rear corridor, diffuse overhead light. Same person/clothes/room within this sheet. Each photo is from the STUDENT'S TABLET FRONT WEBCAM on the FRONT EDGE of their desk facing the student, not an outside observer. Normal framing shows entire head, upper torso, both forearms/hands and working desk. Obey missing-head/upper-only/near-occlusion exceptions strictly. Cap brim hides eyes but visible body/hand evidence remains unless stated. In EDGE scenes preserve full phone/pen/hand near the stated frame border; do not recenter the object. Room stays unremarkable. All people obviously adult, no real person, no children. Scenes in row-major order:\n'''
  for i,(name,text) in enumerate(scenes,1):prompt+=f'Cell {i}: {text}\n'
  path=d/f'{bid}-prompt.txt';path.write_text(prompt)
  boards.append({'boardId':bid,'split':split,'groupId':'v9-family-'+bid,'rows':4,'columns':4,'promptPath':str(path),'scenes':[{'index':i,'scenario':name,'instruction':text} for i,(name,text) in enumerate(scenes,1)]})
  assert len(scenes)==16
 record={'at':datetime.now(timezone.utc).isoformat(),'boards':boards,'plannedPhotos':128,'protocolSha256':hashlib.sha256((Path(__file__).parent/'README.md').read_bytes()).hexdigest()}
 (d/'definitions.json').write_text(json.dumps(record,ensure_ascii=False,indent=2))
 print(json.dumps({'boards':len(boards),'photos':128}))

if __name__=='__main__':main()
