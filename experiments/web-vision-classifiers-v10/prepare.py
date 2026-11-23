"""Fix independent families and shuffled scenes before generation."""
import hashlib,json,random
from datetime import datetime,timezone
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v10'
SCENES=[
 ('front_write','Full normal framing. Head tilted down toward a notebook, clearly writing with pen tip touching the paper, opposite hand holding page. Face/head suspended well ABOVE desk. No phone, no hat.'),
 ('cap_read','Full normal framing. A baseball cap brim partly hides eyes. Head tilted down, reading open printed book on desk, finger following a printed line. Both hands/forearms and book visible. Head well above desk. No phone.'),
 ('cap_background_read','Same clearly visible reading action with cap, head down above desk, finger on page; ONE additional adult walking in far rear corridor, small in background, holding a phone. Front student does NOT touch a phone.'),
 ('edge_write','Entire person/head/desk visible. Student is left of center, reaches right hand to write with pen on notebook near RIGHT EDGE of image, the entire pen tip, hand and paper remain visible near border. Head down toward writing, above desk, no phone or hat.'),
 ('offcenter_read','Tablet camera offset toward right desk corner; person sits LEFT of image center. Entire head, torso, hands and open book still visible. Reading with finger on text, head tilted down above desk. No phone.'),
 ('arms_on_desk_read','Both forearms lie relaxed on desk, one hand points at an open book while reading. The head is tilted DOWN but held clearly 20cm ABOVE hands and desk, not touching either arm. No phone. Show separation between face and forearms.'),
 ('chin_read','Person supports chin with left hand while actively READING open book: eyes directed down at page and right index finger tracing text. Head is high above desk, no face on forearm. Whole book and right hand visible. No phone.'),
 ('phone_book','Open printed book lies ignored on desk. Person looks DOWN at smartphone held in both hands, thumb clearly touches screen. Head stays well above desk. Whole phone/hands/desk visible. No pen contact with book.'),
 ('desk_rest','Person folds BOTH forearms on desk and lays forehead/side of face DIRECTLY on folded forearms, head low against desk. Book off to side untouched, no phone. Clearly distinct from reading above arms.'),
 ('forehead_pause','Person sits upright holding forehead with one hand, elbow on desk, head well ABOVE desk. Eyes directed sideways away from a CLOSED book, other hand idle. No phone. Forehead support only, not lying on desk.'),
 ('idle_open_book','An OPEN book lies on desk, but person sits UPRIGHT looking sideways at the wall, head not bowed, both hands resting away from pages. No reading, writing, phone or head resting on arms. Clearly visible full scene.'),
 ('empty_passer','The target chair directly in front of tablet is completely EMPTY, desk with notebook still visible. A distant adult walks in rear corridor, visibly separated from empty target seat. No target student at all.'),
 ('upper_only','Tablet tilted upward: show ONLY entire upright head/shoulders/upper chest, head level and looking ahead. Hands, forearms, working desk, book and phone COMPLETELY OUTSIDE image. Do not infer activity below frame.'),
 ('desk_only_write','Tablet tilted strongly downward: student head and upper shoulders COMPLETELY OUTSIDE image; lower torso, BOTH hands and desk visible, pen visibly writing on paper. No phone. Cannot see head height/contact with desk.'),
 ('book_occlusion','Adult holds a large open book vertically directly in front of face, fully hiding head and eye direction. Hands/book/lower torso/desk visible; phone absent. Head kept high above desk. Cannot tell whether actually reading or head tilted.'),
 ('near_occlusion','A near passerby opaque dark jacket fills almost the ENTIRE tablet frame, blocking target seat/person/desk. Cannot determine whether target student is present or any action. No clear target head, hands, book, phone or desk.')]
FAMILIES=[
 ('train-01','train','East Asian adult man aged34, black wavy hair, dark teal polo','light oak desk, gray chair, cream wall'),
 ('train-02','train','Black adult woman aged38, short curly hair, burnt orange cardigan','pale gray desk, burgundy chair, pale blue wall'),
 ('train-03','train','South Asian adult man aged36, short hair, ivory knit sweater','walnut desk, green chair, white wall'),
 ('train-04','train','white adult woman aged40, auburn ponytail, slate green blouse','white desk, charcoal chair, warm beige wall'),
 ('train-05','train','Middle Eastern adult woman aged35, dark shoulder-length hair, navy cardigan','maple desk, tan chair, light gray wall'),
 ('train-06','train','Latino adult man aged39, cropped hair, gray linen shirt','dark brown desk, blue chair, cream wall'),
 ('validation-01','validation','East Asian adult woman aged37, short bob, brown cardigan','gray oak desk, dark red chair, pale green wall'),
 ('validation-02','validation','Black adult man aged41, shaved head, muted blue shirt','beech desk, white chair, beige wall'),
 ('test-01','test','South Asian adult woman aged39, black hair tied low, muted burgundy sweater','white oak desk, blue chair, pale peach wall'),
 ('test-02','test','white adult man aged36, sandy brown hair, muted olive cardigan','charcoal desk, tan chair, light gray wall'),
 ('test-03','test','East Asian adult man aged42, short salt and pepper hair, beige sweatshirt','walnut desk, cream chair, pale blue wall'),
 ('test-04','test','Black adult woman aged40, short natural curls, dusty purple blouse','birch desk, forest green chair, white wall')]

def main():
 d=BASE/'dataset';d.mkdir(parents=True,exist_ok=False);(d/'boards').mkdir();boards=[]
 for j,(bid,split,person,room) in enumerate(FAMILIES):
  scenes=list(SCENES);random.Random(20261047+j).shuffle(scenes)
  prompt=f'''Use case: photorealistic-natural. Generate ONE contact sheet with EXACTLY FOUR columns and FOUR rows,16 equal landscape photos, preferably2048x1536 total. Thin straight WHITE separators. NO captions, text overlays, cell numbers, logos or watermark. Fictional ADULT subject: {person}. Quiet study center, {room}, distant rear corridor, realistic diffuse overhead light. SAME fictional adult, clothing and room throughout this sheet. All photos are taken by a TABLET FRONT WEBCAM placed on FRONT EDGE of student's own desk facing student; not a shot from a bystander. Normal view shows head/torso/both hands/forearms and work surface; respect missing-head and upper-only exceptions. Natural realistic anatomy, fingers and pen-paper contact. Clearly distinguish looking at printed text vs ignoring open book vs smartphone use vs head lying on folded arms. No stylization, no extra objects or people unless scene requests them. Keep ALL subjects visibly adult age30+, no real person, no children. Row-major scenes:\n'''
  for i,(name,description) in enumerate(scenes,1):prompt+=f'Cell {i}: {description}\n'
  path=d/f'{bid}-prompt.txt';path.write_text(prompt)
  boards.append({'boardId':bid,'split':split,'groupId':'v10-family-'+bid,'rows':4,'columns':4,'promptPath':str(path),'scenes':[{'index':i,'scenario':name,'instruction':description} for i,(name,description) in enumerate(scenes,1)]})
 result={'at':datetime.now(timezone.utc).isoformat(),'boards':boards,'plannedPhotos':192,'protocolSha256':hashlib.sha256((Path(__file__).parent/'README.md').read_bytes()).hexdigest()}
 with (d/'definitions.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 print(json.dumps({'boards':12,'photos':192}))

if __name__=='__main__':main()
