"""Freeze v6 synthetic train/validation/test prompts before generating pixels."""
from pathlib import Path
import datetime
import hashlib
import json
import random

ROOT = Path(__file__).resolve().parents[2]
DEST = ROOT / '.local/vision-classifiers-v6/dataset/boards/generation-v3'
AXES = ['person_visible', 'head_down', 'phone_interaction', 'reading_or_writing']
SCENARIOS = [
    ('reading_book_upright_small', ['yes', 'no', 'no', 'yes'], 'Reading a SMALL printed paperback held up near eye level and slightly beside the face, roughly smartphone size but unmistakably an OPEN PAPER BOOK: two paper pages, central binding, a thick stack of leaf edges. One hand supports the spine and the other turns or traces a PAPER page. Head and neck upright, chin level, eyes at the pages. Idle smartphone lies far from both hands. Keep the face orientation visible.'),
    ('reading_book_upright_large', ['yes', 'no', 'no', 'yes'], 'Reading a LARGE open printed textbook held up near eye level and slightly beside the face, clear two facing PAPER pages, central binding and thick page edges. Head and neck upright, chin level, eyes at the book. Hands support or turn its paper pages, no screen touch. Idle smartphone lies far away on the desk. Keep face orientation visible.'),
    ('reading_desk_down', ['yes', 'yes', 'no', 'yes'], 'Reading an OPEN printed paper textbook flat on the desk, head itself clearly tilted down with bent neck and chin toward the pages. One hand supports the side of the forehead while the OTHER HAND traces a line of PAPER text, eyes clearly OPEN and directed at the pages. This is active reading despite the supporting hand. Smartphone lies idle at the far desk edge away from both hands.'),
    ('writing_down', ['yes', 'yes', 'no', 'yes'], 'Actively writing on PAPER with a pen, pen tip visibly contacting the paper and the other hand holding the notebook page. Head itself bent steeply down, neck bent and chin toward writing. A smartphone lies idle at the far desk edge away from both hands.'),
    ('phone_eye_level', ['yes', 'no', 'yes', 'no'], 'Actively using a SMARTPHONE held near eye level slightly beside the face, head upright and chin level. A fingertip clearly touches its FLAT GLASS screen; show a single rigid thin rectangular device with NO paper pages or book spine. Both phone and finger contact visible. {{BACKGROUND_BOOK}} No paper reading or writing; eyes clearly directed at phone.'),
    ('phone_low', ['yes', 'yes', 'yes', 'no'], 'Actively using a SMARTPHONE held low above the desk in both hands, thumb clearly touching its flat glass screen, head visibly bowed toward the device with chin down and neck bent. A single rigid thin rectangular phone, not a paper book. {{BACKGROUND_BOOK}} No paper reading; eyes clearly directed at phone.'),
    ('phone_on_desk_touch', ['yes', 'yes', 'yes', 'no'], 'A SMARTPHONE lies flat screen-up on the desk; the learner actively taps or swipes its flat glass screen with an extended fingertip, eyes and clearly bowed head directed to it. Finger-screen contact and the complete phone visible. {{BACKGROUND_BOOK}} No paper reading or writing; eyes clearly directed at phone.'),
    ('resting_forehead_hand_down', ['yes', 'yes', 'no', 'no'], 'RESTING with forehead supported by one hand and head deeply bowed, chin clearly pointing down and neck visibly bent. Eyes visibly CLOSED, not reading. An OPEN paper textbook sits in front on the desk, but the free hand rests flat on bare desk without tracing pages, holding a pen or touching phone. Idle smartphone lies away from both hands. Keep enough side of face and neck visible to establish head bend.'),
    ('resting_on_arms_down', ['yes', 'yes', 'no', 'no'], 'RESTING with head fully bent downward on crossed forearms on the desk, crown visible and neck bend clear. An OPEN paper textbook sits beside the crossed arms and resting head, with paper pages clearly visible but ignored; no writing or pen held. Smartphone idle well away from arms. No phone contact or paper reading. Show the physical posture only, do not imply a diagnosis.'),
    ('resting_cheek_hand_upright', ['yes', 'no', 'no', 'no'], 'RESTING with one cheek supported by a hand but the HEAD UPRIGHT, neck vertical and chin level: no forward head bow. Eyes look sideways at the room, not at any book or screen. An OPEN paper textbook is clearly visible on the desk but ignored; the other hand rests on bare desk far from the pages and idle smartphone, no pen held. Clearly distinguish this upright cheek rest from bowed forehead rest.'),
    ('looking_away_phone_idle', ['yes', 'no', 'no', 'no'], 'Taking a break looking sideways away from the desk with HEAD UPRIGHT and chin level. A smartphone visibly lies screen-up near the learner, but BOTH HANDS rest on opposite forearms well away from it. An OPEN paper textbook lies on the desk but is visibly ignored. Absolutely no phone contact, paper reading or writing.'),
    ('empty_book_phone', ['no', 'unknown', 'no', 'no'], 'Completely EMPTY study seat and desk with an idle smartphone visibly screen-up, an open paper textbook and pen resting on the page. No person, body parts, reflection, portrait or face anywhere.'),
]
VIEWS = {
    'front': 'Front-facing tablet camera on the desk centered directly ahead of the seated person, slightly below face height. Show head, upper torso, both hands, the central desk surface and active objects. Ordinary natural webcam perspective.',
    'offset': 'Front-facing tablet camera on the student desk displaced moderately toward the seated person\'s {camera_side} side. A slightly oblique webcam view, NOT a photographer side profile; still see face/head direction, both hands and desk objects clearly.',
    'scale': 'Front-facing tablet camera on the same student desk, somewhat lower and farther away or slightly raised and closer than usual. Vary apparent person size moderately. Keep head, hands, phone and paper all inside the frame, ordinary wide-angle webcam view.',
}
THEMES = [
    'light oak study partition, pale neutral wall, white task lamp, diffuse daylight',
    'dark walnut study booth, beige wall, ordinary warm overhead light and desk lamp',
    'white laminate desk, blue-gray study partition, cool indoor lamp mixed with window light',
    'gray felt study booth, neutral wood desk, muted task lighting with overcast daylight',
]
APPEARANCES = [
    'a newly invented adult age 24, short straight dark hair, charcoal cardigan over ivory shirt',
    'a newly invented adult age 31, shoulder-length wavy auburn hair, plain navy sweatshirt',
    'a newly invented adult age 27, cropped curly hair, medium-brown skin, muted green overshirt',
    'a newly invented adult age 36, tied-back dark hair, narrow eyeglasses, burgundy pullover',
    'a newly invented adult age 23, side-parted light-brown hair, cream knit sweater',
    'a newly invented adult age 32, long low ponytail, rectangular glasses, gray T-shirt',
    'a newly invented adult age 29, close-cropped black hair, dark skin, beige hoodie',
    'a newly invented adult age 38, short silver-flecked hair, olive cardigan',
    'a newly invented adult age 26, chin-length straight brown bob, plum sweatshirt',
    'a newly invented adult age 34, short wavy black hair, round eyeglasses, pale-blue sweater',
    'a newly invented adult age 22, dark braided hair, medium-dark skin, plain rust T-shirt',
    'a newly invented adult age 39, pulled-back light-brown hair, plain charcoal shirt',
    'a newly invented adult age 28, short tousled auburn hair, forest-green knit sweater',
    'a newly invented adult age 35, black hair in a loose bun, rimless glasses, muted pink sweatshirt',
    'a newly invented adult age 25, tight short curls, deep-brown skin, pale-gray cardigan',
    'a newly invented adult age 33, shoulder-length straight dark hair, dark-teal shirt',
    'a newly invented adult age 30, cropped sandy hair, square glasses, navy cardigan',
    'a newly invented adult age 37, short side-swept dark hair, brown skin, ivory hoodie',
    'a newly invented adult age 21, long chestnut braid, simple olive sweatshirt',
    'a newly invented adult age 40, short salt-and-pepper curls, plain cobalt knit top',
]
THEME_ORDER = {
    'train': [0, 1, 2, 3, 0, 1, 2, 3],
    'validation': [2, 3, 0, 1],
    'test': [1, 2, 3, 0, 1, 2, 3, 0],
}
LAYOUT = {
    'train': ['front', 'front', 'offset', 'offset', 'offset', 'offset', 'scale', 'scale'],
    'validation': ['front', 'offset', 'offset', 'scale'],
    'test': ['front', 'front', 'offset', 'offset', 'offset', 'offset', 'scale', 'scale'],
}
SEED = 20261014


def validate_plan(boards):
    from collections import Counter
    assert len(boards) == 20
    assert len({board['appearanceIndex'] for board in boards}) == 20
    assert len({board['groupId'] for board in boards}) == 20
    scenario_names = {scenario[0] for scenario in SCENARIOS}
    for split, views in LAYOUT.items():
        selected = [board for board in boards if board['split'] == split]
        offset_boards = [board for board in selected if board['viewCategory'] == 'offset']
        assert Counter(board['cameraSide'] for board in offset_boards) == {'left': len(offset_boards) // 2, 'right': len(offset_boards) // 2}
        for scenario in [item[0] for item in SCENARIOS if item[0].startswith(('phone_', 'resting_')) or item[0] == 'looking_away_phone_idle']:
            states = [cell['backgroundPaperBookState'] for board in selected for cell in board['cells'] if cell['scenario'] == scenario]
            assert Counter(states) == {'open': len(selected) // 2, 'closed': len(selected) // 2}
        assert Counter(board['viewCategory'] for board in selected) == Counter(views)
        assert Counter(board['themeIndex'] for board in selected) == Counter(THEME_ORDER[split])
        assert set(board['themeIndex'] for board in selected) == set(range(4))
        assert len({board['appearanceIndex'] for board in selected}) == len(views)
        for board in selected:
            assert {cell['scenario'] for cell in board['cells']} == scenario_names
            assert len(board['cells']) == 12
            expected_counts = {'person_visible': {'yes': 11, 'no': 1},
                               'head_down': {'yes': 6, 'no': 5, 'unknown': 1},
                               'phone_interaction': {'yes': 3, 'no': 9},
                               'reading_or_writing': {'yes': 4, 'no': 8}}
            for axis, counts in expected_counts.items():
                assert Counter(cell['expectedLabels'][axis] for cell in board['cells']) == counts


def create_plan(destination=DEST):
    rng = random.Random(SEED)
    boards = []
    for split, views in LAYOUT.items():
        for ordinal, view in enumerate(views, 1):
            i = len(boards)
            bid = f'{split}-{view}-{ordinal:02d}'
            order = list(SCENARIOS)
            rng.shuffle(order)
            cells = []
            for j, (scenario, labels, description) in enumerate(order):
                state = None
                if '{{BACKGROUND_BOOK}}' in description:
                    scenario_index = next(k for k, item in enumerate(SCENARIOS) if item[0] == scenario)
                    state = 'open' if (ordinal + scenario_index) % 2 == 0 else 'closed'
                    background = ('An OPEN paper textbook is clearly visible on the desk beside the phone, but no hand touches or traces its pages.'
                                  if state == 'open' else
                                  'A CLOSED paper textbook is clearly visible on the desk beside the phone, untouched by either hand.')
                    description = description.replace('{{BACKGROUND_BOOK}}', background)
                if scenario.startswith('resting_') or scenario == 'looking_away_phone_idle':
                    scenario_index = next(k for k, item in enumerate(SCENARIOS) if item[0] == scenario)
                    state = 'open' if (ordinal + scenario_index) % 2 == 0 else 'closed'
                    if state == 'closed':
                        description = description.replace('An OPEN paper textbook', 'A CLOSED paper textbook')
                        description = description.replace('with paper pages clearly visible but ignored', 'with its closed cover clearly visible but ignored')
                cell = {'index': j + 1, 'scenario': scenario, 'expectedLabels': dict(zip(AXES, labels)),
                        'instruction': description}
                if state is not None:
                    cell['backgroundPaperBookState'] = state
                cells.append(cell)
            offset_ordinal = views[:ordinal].count('offset')
            camera_side = ('left' if offset_ordinal % 2 else 'right') if view == 'offset' else 'center'
            theme_index = THEME_ORDER[split][ordinal - 1]
            prompt = '\n'.join([
                'Use case: photorealistic-natural.',
                'Create ONE square photographic contact sheet, ideally 1536x1536 pixels, with EXACTLY THREE COLUMNS and FOUR ROWS: 12 separate equal-size 4:3 landscape webcam photographs. Contiguous edge-to-edge matrix, no gutters, grid lines, borders, labels, numbering, captions, text overlays, watermarks, logos or icons.',
                'All depicted people are fictional ADULT learners over 18, never real people or minors. Natural unposed tablet webcam snapshots, mild sensor noise, ordinary imperfect indoor light, realistic hands, legible physical action evidence. No cinematic or beauty-advertising style.',
                f'Scene family {i + 1}: {THEMES[theme_index]}. Appearance for this newly invented family: {APPEARANCES[i]}. This is a distinct individual and distinct study seat from every other family. Within these twelve cells keep the same learner appearance, clothing, desk, lighting and framing so action cannot be guessed from background.',
                'CAMERA: ' + VIEWS[view].format(camera_side=camera_side.upper()),
                'The camera IS the learner tablet front camera looking back at the person across the desk. Never show the capturing tablet or camera. No overhead security camera, whole-room shot, or viewpoint of a separate photographer beside the learner. No other people, reflections or portraits.',
                'CRITICAL: head tilt means the orientation of the head itself, not eye gaze. Bowed scenes show a lowered chin and bent neck; upright scenes keep chin level and neck vertical. Make active phone use depend on visible hand-to-glass-screen interaction, never on a phone merely lying on the desk. A small book and phone may occupy similar sizes and positions, but show PAPER pages and central binding for books versus one FLAT GLASS screen for phones. In rest and idle scenes, books remain visible with the OPEN or CLOSED state specified for each cell; closed eyes or eyes looking away and inactive hands must make absence of paper reading clear.',
                'Twelve cell contents, ROW-MAJOR order left to right then top to bottom:',
                *[f"Cell {cell['index']}: {cell['instruction']}" for cell in cells],
                'Each cell is a complete separate photograph. Do not merge neighboring actions. The empty-seat cell must contain absolutely no humans. Exactly 3 columns by 4 rows, 12 photographs, no captions.'
            ]) + '\n'
            prompt_path = destination / f'{bid}-prompt.txt'
            boards.append({'boardId': bid, 'groupId': f'v6-family-{bid}', 'split': split,
                           'viewCategory': view, 'cameraSide': camera_side, 'columns': 3, 'rows': 4,
                           'themeIndex': theme_index, 'appearanceIndex': i,
                           'promptPath': str(prompt_path),
                           'promptSha256': hashlib.sha256(prompt.encode()).hexdigest(),
                           'prompt': prompt, 'cells': cells})
    validate_plan(boards)
    return boards


def main():
    boards_with_prompts = create_plan()
    outputs = {Path(board['promptPath']): board['prompt'].encode() for board in boards_with_prompts}
    boards = [{key: value for key, value in board.items() if key != 'prompt'} for board in boards_with_prompts]
    out = DEST / 'definitions.json'
    data = (json.dumps(boards, ensure_ascii=False, indent=2) + '\n').encode()
    outputs[out] = data
    seal = {'createdAt': datetime.datetime.now(datetime.timezone.utc).isoformat(),
            'definitionsPath': str(out), 'definitionsSha256': hashlib.sha256(data).hexdigest(),
            'generatorSourcePath': str(Path(__file__).resolve()),
            'generatorSourceSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
            'boards': 20, 'photos': 240, 'newTrain': 96, 'validation': 48, 'test': 96,
            'viewCounts': {split: {view: views.count(view) for view in ['front', 'offset', 'scale']}
                           for split, views in LAYOUT.items()},
            'themesPerSplit': THEME_ORDER, 'distinctAppearances': 20,
            'generationPerformed': False, 'modelInferencePerformed': False,
            'labelsAreGenerationIntentOnly': True, 'seed': SEED,
            'supersedesBeforeAnyGeneration': str(DEST.parent / 'generation-v2/definitions.json'),
            'revisionReason': 'Pre-generation review: assign exact balanced left/right cameraSide within each split and alternate open/closed background books equally for each phone and rest/idle scenario. Preserve cells, labels, shuffle, counts and hyperparameters.',
            'generationCountAtRevision': 0, 'trainingCountAtRevision': 0}
    outputs[DEST / 'definitions-seal.json'] = (json.dumps(seal, ensure_ascii=False, indent=2) + '\n').encode()
    if any(path.exists() for path in outputs):
        raise ValueError('Definition output already exists; never overwrite frozen prompts')
    DEST.mkdir(parents=True, exist_ok=True)
    for path, data in outputs.items():
        with path.open('xb') as stream:
            stream.write(data)
    print(json.dumps(seal, ensure_ascii=False))


if __name__ == '__main__':
    main()
