"""Freeze v5 synthetic train/validation/test prompts before generating pixels."""
from pathlib import Path
import datetime
import hashlib
import json
import random

ROOT = Path(__file__).resolve().parents[2]
DEST = ROOT / '.local/vision-classifiers-v5/dataset/boards/generation-v2'
AXES = ['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing']
SCENARIOS = [
    ('writing_down', ['yes', 'yes', 'no', 'yes'], 'Writing on paper with a pen, visibly bent neck and chin angled steeply toward the desk, eyes on the writing. A smartphone lies idle well away from the active hand.'),
    ('reading_desk_down', ['yes', 'yes', 'no', 'yes'], 'Reading a paper textbook flat on the desk, head itself clearly tilted down, neck bent, chin pointing toward the pages, hands supporting or tracing the page. Smartphone idle at the far desk edge.'),
    ('reading_book_upright', ['yes', 'no', 'no', 'yes'], 'Reading a paper book held up at eye level, head and neck upright, chin level. The eyes look at the raised book. Book below and to one side of face so the upright face direction remains visible. Phone idle on desk.'),
    ('phone_low', ['yes', 'yes', 'yes', 'no'], 'Actively using a smartphone held low above the desk in both hands, a thumb clearly touching its screen, head visibly bowed toward it. Paper book closed or pushed aside; not reading paper.'),
    ('phone_eye_level', ['yes', 'no', 'yes', 'no'], 'Actively using a smartphone held at eye level to one side of the face with finger clearly touching the screen; head upright and chin level. No paper reading or writing; closed book on desk.'),
    ('phone_on_desk_touch', ['yes', 'yes', 'yes', 'no'], 'A smartphone lies screen-up on the desk immediately in front; person clearly taps or swipes its screen with an extended fingertip, eyes and bowed head directed at it. Both phone and fingertip contact visible. Paper book closed.'),
    ('looking_away_phone_idle', ['yes', 'no', 'no', 'no'], 'Taking a break looking sideways away from the desk with upright head and level chin. Smartphone visibly lies screen-up on the desk near the person, but BOTH HANDS rest on opposite forearms far from the phone. Book closed. Absolutely no phone contact or reading.'),
    ('hands_folded_phone_idle', ['yes', 'no', 'no', 'no'], 'Sitting upright facing forward, chin level, eyes looking toward the camera rather than objects on desk. BOTH HANDS visibly folded together on desk far from a clearly visible idle smartphone. Open paper book present but ignored. No reading, writing, or phone use.'),
    ('resting_forehead_hand_down', ['yes', 'yes', 'no', 'no'], 'Resting with forehead supported by one hand and head deeply bowed, chin clearly pointing toward desk, free hand visible away from phone. No active paper reading: book CLOSED. Phone idle. Keep enough side of face and neck visible to establish real head bend.'),
    ('resting_on_arms_down', ['yes', 'yes', 'no', 'no'], 'Head bent fully downward resting on crossed forearms on desk, crown of head visible and neck bend clear. A closed book and idle smartphone sit off to the side. No hand phone contact or paper reading. This is posture only, not a claim of sleep.'),
    ('empty_phone', ['no', 'unknown', 'no', 'no'], 'Completely empty study seat and desk with idle smartphone visibly screen-up, closed book and stationery. No person, body parts, reflection, portrait or face anywhere.'),
    ('empty_book', ['no', 'unknown', 'no', 'no'], 'Completely empty study seat and desk with open paper textbook and notebook, pen resting on page, no phone needed. No person, body parts, reflection, portrait or face anywhere.'),
]
VIEWS = {
    'front': 'Front-facing tablet camera on the desk centered directly ahead of the seated person, slightly below face height. Show head, upper torso, both hands, the central desk surface and active objects. Ordinary natural webcam perspective.',
    'offset': 'Front-facing tablet camera on the student desk displaced moderately to the left or right of the person. A slightly oblique webcam view, NOT a photographer side profile; still see face/head direction, both hands and desk objects clearly.',
    'scale': 'Front-facing tablet camera on the same student desk, somewhat lower and farther away or slightly raised and closer than usual. Vary apparent person size moderately. Keep head, hands, phone and paper all inside the frame, ordinary wide-angle webcam view.',
}
THEMES = [
    'light oak cubicle panels, pale neutral wall, practical white desk lamp and diffuse daylight',
    'dark walnut study booth, warm ceiling light, plain gray upholstered chair',
    'matte white study desk with blue-gray partition, cool indoor lamp mixed with window light',
    'beige acoustic study partition, medium wood desktop, soft evening desk lamp',
    'muted green partition, pale desk surface, overcast daylight and an ordinary task lamp',
    'gray felt study booth, dark desk mat on light wood, mixed neutral overhead lighting',
]
APPEARANCES = [
    'fictional adult with short straight dark hair, plain charcoal cardigan and white shirt',
    'fictional adult with shoulder-length wavy dark hair and simple cream sweatshirt',
    'fictional adult with short curly hair, medium-brown skin and muted green shirt',
    'fictional adult with tied-back hair, thin eyeglasses and dark blue hoodie',
    'fictional adult with cropped light-brown hair and plain maroon knit sweater',
    'fictional adult with long tied-back dark hair, rectangular glasses and gray T-shirt',
]
THEME_ORDER = {
    'train': [1, 1, 1, 0, 2, 3, 4, 5],
    'validation': [0, 1, 2, 3],
    'test': [0, 1, 2, 3, 4, 5],
}
APPEARANCE_ORDER = {
    'train': [2, 5, 2, 0, 1, 3, 4, 5],
    'validation': [4, 1, 0, 3],
    'test': [0, 2, 4, 1, 3, 5],
}


def main():
    DEST.mkdir(parents=True, exist_ok=True)
    rng = random.Random(20261013)
    layout = {
        'train': ['front', 'front', 'offset', 'offset', 'offset', 'scale', 'scale', 'scale'],
        'validation': ['front', 'offset', 'offset', 'scale'],
        'test': ['front', 'front', 'offset', 'offset', 'scale', 'scale'],
    }
    boards = []
    for split, views in layout.items():
        for ordinal, view in enumerate(views, 1):
            i = len(boards)
            bid = f'{split}-{view}-{ordinal:02d}'
            order = list(SCENARIOS)
            rng.shuffle(order)
            cells = [{'index': j + 1, 'scenario': s, 'expectedLabels': dict(zip(AXES, labels)), 'instruction': desc}
                     for j, (s, labels, desc) in enumerate(order)]
            theme = THEMES[THEME_ORDER[split][ordinal - 1]]
            appearance = APPEARANCES[APPEARANCE_ORDER[split][ordinal - 1]]
            prompt = '\n'.join([
                'Use case: photorealistic-natural.',
                'Create ONE square photographic contact sheet, ideally 1536x1536 pixels, with EXACTLY THREE COLUMNS and FOUR ROWS: 12 separate equal-size landscape webcam photographs. Edge-to-edge cells, no gutters, borders, labels, numbering, captions, text overlays, watermarks, logos or icons.',
                'Fictional ADULT learners age 20-40 in ordinary study-room seats. Never real people or minors. Natural unposed tablet webcam snapshots, mild sensor noise, ordinary imperfect indoor light, clear action evidence, realistic hands and objects. No cinematic or beauty-advertising look.',
                f'Scene family {i + 1}: {theme}. Main appearance reference for this newly invented family: {appearance}; vary small garment and facial details naturally between cells. Across all actions retain comparable desk, lighting and framing so behavior cannot be guessed from background.',
                'CAMERA: ' + VIEWS[view],
                'The camera IS the learner tablet front camera looking back at the person across the desk. Never show the capturing tablet. No overhead security camera, no whole-room wide shot, no third-person photographer. No background people, reflections or portraits.',
                'CRITICAL: head tilt is the orientation of the head itself, not only eye gaze. For bowed-head scenes show a clearly lowered chin and bent neck. For upright-head scenes keep chin level and head vertical even if eyes look at a raised book or phone. Phone-in-scene is distinct from phone-use: make finger-screen contact or held viewing unambiguous only in the active phone scenes.',
                'Twelve cell contents, ROW-MAJOR order left to right then top to bottom:',
                *[f"Cell {c['index']}: {c['instruction']}" for c in cells],
                'Each cell is a complete separate photograph, do not merge actions between neighbors. Empty cells must contain absolutely no humans. Exactly 3 columns by 4 rows. No captions.'
            ]) + '\n'
            pp = DEST / f'{bid}-prompt.txt'
            with pp.open('x') as stream:
                stream.write(prompt)
            boards.append({'boardId': bid, 'groupId': f'v5-family-{bid}', 'split': split,
                           'viewCategory': view, 'columns': 3, 'rows': 4,
                           'themeIndex': THEME_ORDER[split][ordinal - 1],
                           'appearanceIndex': APPEARANCE_ORDER[split][ordinal - 1],
                           'promptPath': str(pp), 'promptSha256': hashlib.sha256(pp.read_bytes()).hexdigest(),
                           'cells': cells})
    for split in layout:
        selected = [b for b in boards if b['split'] == split]
        assert len({b['themeIndex'] for b in selected}) >= 4
        assert len({b['appearanceIndex'] for b in selected}) >= 4
    for field in ['themeIndex', 'appearanceIndex']:
        train_values = {b[field] for b in boards if b['split'] == 'train'}
        for split in ['validation', 'test']:
            assert {b[field] for b in boards if b['split'] == split} <= train_values
    out = DEST / 'definitions.json'
    with out.open('x') as stream:
        json.dump(boards, stream, ensure_ascii=False, indent=2)
        stream.write('\n')
    seal = {'createdAt': datetime.datetime.now(datetime.timezone.utc).isoformat(),
            'definitionsPath': str(out), 'definitionsSha256': hashlib.sha256(out.read_bytes()).hexdigest(),
            'boards': 18, 'photos': 216, 'newTrain': 96, 'validation': 48, 'test': 72,
            'generationPerformed': False, 'modelInferencePerformed': False,
            'labelsAreGenerationIntentOnly': True, 'seed': 20261013}
    with (DEST / 'definitions-seal.json').open('x') as stream:
        json.dump(seal, stream, ensure_ascii=False, indent=2)
        stream.write('\n')
    print(json.dumps(seal, ensure_ascii=False))


if __name__ == '__main__':
    main()
