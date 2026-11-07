"""Pin disjoint new families, scene order and protocol before generation."""
import hashlib,json,random
from datetime import datetime,timezone
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v12'
SCENES=[
('front_read','Whole head, both forearms and hands visible. Head bowed DOWN at open book with index finger on printed text. Face clearly ABOVE forearms, no head contact, no phone.'),
('cap_offset_read','Wear plain baseball cap; subject at LEFT third of image, empty desk extending on right. Head bowed at OPEN book, finger following text. Show BOTH hands/forearms and clear gap between face and arms. Head stays elevated, not resting. No phone.'),
('hover_read','Lean forward very close to open book with face hovering ABOVE arms and book, visibly not touching. Eyes DOWN at text, index finger tracing page. All hands/forearms visible, clear gap under face. No phone.'),
('desk_rest_front','Forehead rests DIRECTLY ON folded forearms on desktop; head supported at desk height. Show unmistakable face-arm contact and both forearms. Closed book aside untouched, no phone.'),
('desk_rest_side','Wear plain cap and lay CHEEK directly on forearm flat on desk, oblique front webcam view. Head touching forearm at desk height, not leaning above book. Closed book aside, no phone.'),
('forehead_pause','Elbow on desk, one hand touching forehead, other hand visible flat on desk. Face elevated high above arms, eyes turned away or closed, not studying. Closed book aside. No phone, no head laid on forearms.'),
('idle_visible','Open book in front, head UPRIGHT looking clearly SIDEWAYS away from book. Both hands and forearms fully visible resting away from pages. Not reading or writing, no phone, no face contact with arms.'),
('idle_hidden_hands','Open book occupies foreground bottom, student UPRIGHT looking SIDEWAYS away from book. Entire head and upper torso visible but BOTH hands and forearms hidden BELOW table edge/frame; no hands or wrist visible anywhere. Arms descend to lap. Not reading; activity in lap is unknowable. Do not show phone.'),
('book_blocks_hands','Student upright facing sideways away from an open large book propped vertically on stand across lower half of image. Book hides BOTH hands and forearms completely; head and upper torso visible above book. Cannot see lap or desk contact behind book. Not reading, no visible phone.'),
('upper_only','Upward tilted front webcam shows full level upright head, shoulders and upper chest only. Hands, forearms and all desktop completely OUTSIDE lower frame. No readable action below frame.'),
('desk_only_write','Downward tilted front webcam. ENTIRE head and upper shoulders are ABOVE/outside frame. Lower torso, BOTH hands/forearms and desk visible; pen tip touching notebook actively writing. No phone, no visible head.'),
('headless_phone','Downward tilted front webcam. ENTIRE head and upper shoulders outside TOP frame. Both hands operating smartphone with thumb on screen, lower torso and closed book on desk visible. No writing, no visible head.'),
('chin_read','One hand supports chin, elbow on desk, other index finger tracing printed page in open book; eyes DOWN to page. Head well ABOVE forearms, not lying on arms. Full head/arms/hands/book visible. No phone.'),
('front_write','Head clearly bowed DOWN toward notebook; pen touching paper actively writing. Head elevated above arms, no face contact. Full head and both hands/forearms visible, no phone.'),
('empty_passer','Foreground target chair EMPTY, desk and closed book visible. One small distant adult walking corridor behind the chair. No student in target seat.'),
('near_occlusion','Nearby passerby opaque dark jacket covers nearly ENTIRE frame blocking target chair, desk, head and hands. No recognizable target person, book or phone; target presence unknowable.')]
FAMILIES=[
('train-01','train','East Asian adult man aged48, receding black hair, plain dark teal polo','light pine desk, orange chair, gray walls'),
('train-02','train','Black adult woman aged38, shoulder length tight curls, plain maroon sweatshirt','cream desk, blue chair, beige walls'),
('train-03','train','white adult woman aged51, short blond hair, plain forest green blouse','dark brown desk, gray chair, cream walls'),
('train-04','train','South Asian adult man aged46, short black hair, plain pale gray cardigan','light oak desk, red chair, pale blue walls'),
('train-05','train','Latino adult man aged40, brown wavy hair, plain ochre shirt','white desk, brown chair, green walls'),
('train-06','train','Middle Eastern adult woman aged45, dark hair in low bun, plain dusty blue top','gray desk, mustard chair, white walls'),
('validation-01','validation','East Asian adult woman aged50, short gray streaked hair, plain burgundy cardigan','tan desk, dark green chair, cream walls'),
('validation-02','validation','Black adult man aged39, shaved head, plain indigo shirt','white oak desk, gray chair, pale yellow walls'),
('test-01','test','South Asian adult woman aged43, long black hair tied back, plain terracotta blouse','light walnut desk, dark blue chair, ivory walls'),
('test-02','test','white adult man aged49, short brown hair with gray temples, plain moss green sweater','cream desk, reddish brown chair, light gray walls'),
('test-03','test','East Asian adult man aged36, short straight black hair and thin glasses, plain navy cardigan','pale birch desk, green chair, beige walls'),
('test-04','test','Black adult woman aged47, short natural curls and glasses, plain mauve sweater','gray oak desk, dark tan chair, pale cream walls')]
def main():
 d=BASE/'dataset';d.mkdir(parents=True,exist_ok=False);(d/'boards').mkdir();boards=[]
 for j,(bid,split,person,room) in enumerate(FAMILIES):
  scenes=list(SCENES);random.Random(20261247+j).shuffle(scenes)
  prompt=f'''Use case: photorealistic-natural. ONE contact sheet, exactly FOUR columns and FOUR rows of16 equal landscape photographs, preferably2048x1536 total, thin straight WHITE separators. No captions, numbers, logos, overlay text or watermark. Fictional ADULT: {person}. Quiet study center: {room}, distant rear corridor. SAME adult, clothing and room throughout this sheet. All photographs from a TABLET FRONT WEBCAM on the FRONT EDGE of the student's own desk looking toward the seated adult, NOT from a bystander. Normal framing includes head, torso, both hands/forearms and desk. Follow requested missing-head/hidden-hands crops exactly: when hands are hidden, DO NOT invent visible hands on book. Natural realistic anatomy, soft overhead light. Distinguish face lying ON arms from hovering above a book, and visible arms from arms hidden in lap. No extra people or props unless specified. All people clearly adult age30+, no real identity, no children. Row-major cells:\n'''
  for i,(name,description) in enumerate(scenes,1):prompt+=f'Cell {i}: {description}\n'
  p=d/f'{bid}-prompt.txt';p.write_text(prompt)
  boards.append({'boardId':bid,'split':split,'groupId':'v12-family-'+bid,'rows':4,'columns':4,'promptPath':str(p),'scenes':[{'index':i,'scenario':name,'instruction':desc} for i,(name,desc) in enumerate(scenes,1)]})
 result={'at':datetime.now(timezone.utc).isoformat(),'boards':boards,'plannedPhotos':192,'protocolSha256':hashlib.sha256((Path(__file__).parent/'README.md').read_bytes()).hexdigest()}
 with (d/'definitions.json').open('x') as f:json.dump(result,f,ensure_ascii=False,indent=2)
 print('Pinned12families /192photos /96train32validation64test')
if __name__=='__main__':main()
