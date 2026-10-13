"""Freeze fresh v4 holdout prompts before generation or model inference."""
from pathlib import Path
import hashlib, json, random, runpy
ROOT=Path(__file__).resolve().parents[2]
BASE=runpy.run_path(str(ROOT/'experiments/web-vision-classifiers-v3/prepare_definitions.py'))
DEST=ROOT/'.local/vision-classifiers-v4/dataset/boards'

def main():
    DEST.mkdir(parents=True,exist_ok=True)
    rng=random.Random(20261012)
    boards=[]
    for view in ['front','offset','scale']:
        for j in range(2):
            bid=f'test-{view}-{j+1}'
            scenarios=BASE['SCENARIOS'].copy();rng.shuffle(scenarios)
            cells=[{'index':i+1,'scenario':name,'expectedLabels':dict(zip(BASE['AXES'],labels)),'instruction':desc} for i,(name,labels,desc) in enumerate(scenarios)]
            theme=BASE['THEMES'][(['front','offset','scale'].index(view)+j)%3]
            prompt='\n'.join([
                'Use case: photorealistic-natural.',
                'Create ONE photographic contact sheet of exactly EIGHT separate realistic webcam photographs, TWO COLUMNS and FOUR ROWS, equal-size edge-to-edge rectangular cells, portrait canvas about 1536 by 2048. Absolutely no gutters, borders, text, numbering, captions, watermarks, logos or icons.',
                'This is a fresh research evaluation set of observable study-desk activities. Show different fictional ADULT learners age20-40, never actual people or minors. Everyday ordinary appearance, varied genders, skin tones, glasses and hair. Natural unposed tablet webcam snapshots, ordinary mild sensor noise and imperfect indoor lighting; hands, gaze direction and the action evidence must still be clear. No dramatic cinematic lighting, no beauty retouching.',
                'Shared environment: '+theme+'. Different worn textbooks, notebooks and ordinary stationery or a drinking cup; casual tabletop clutter without obscuring the active hands or active object.',
                'CRITICAL camera: '+BASE['VIEWS'][view],
                'View is from the tablet front camera itself on the student desk; do not show the capturing tablet. No overhead, surveillance corner or photographer side view. No one else in the background of any cell. In the empty-seat cell there must be no human or body parts anywhere.',
                'Each of these exact eight contents appears once, in row-major order left-to-right top-to-bottom:',
                *[f"Cell {c['index']}: {c['instruction']}" for c in cells],
                'Keep a clearly recognizable smartphone a smartphone and a paper book a book. Clothes and object colors vary independently of behavior. Each cell is a separate full scene with a different fictional person and never a continuation of its neighbor. Exactly two columns and four rows.'
            ])
            pp=DEST/f'{bid}-prompt.txt'
            with pp.open('x') as f:f.write(prompt+'\n')
            boards.append({'boardId':bid,'groupId':f'v4-family-{bid}','split':'evaluation','viewCategory':view,'columns':2,'rows':4,'promptPath':str(pp),'promptSha256':hashlib.sha256(pp.read_bytes()).hexdigest(),'cells':cells})
    dest=DEST/'definitions.json'
    with dest.open('x') as f:json.dump(boards,f,ensure_ascii=False,indent=2);f.write('\n')
    print(json.dumps({'boards':len(boards),'samples':len(boards)*8,'path':str(dest),'sha256':hashlib.sha256(dest.read_bytes()).hexdigest()}))
if __name__=='__main__':main()
