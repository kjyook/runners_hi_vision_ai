"""Rebuild the standalone HTML from the checked-in presentation fixtures."""

import base64
import json
from pathlib import Path
import re

root = Path(__file__).resolve().parent
board = root / 'presentation-dashboard'
archive = {
    revision: json.loads((root / 'fixtures' / f'revision-{revision}.json').read_text(encoding='utf-8'))['report']
    for revision in ('1', '2')
}
assert all(len(report['reports']) == 12 for report in archive.values())
photos = {
    path.stem: 'data:image/jpeg;base64,' + base64.b64encode(path.read_bytes()).decode('ascii')
    for path in sorted((board / 'photos').glob('*.jpg'))
}
assert len(photos) == 12
assert sum(row['status'] == 'available' for row in archive['2']['evidenceAvailability']) == 3

html = (board / 'index.html').read_text(encoding='utf-8')
css = (board / 'board.css').read_text(encoding='utf-8')
js = (board / 'board.js').read_text(encoding='utf-8')
js = re.sub(r'const reportPath = .*?;\n', '', js, count=1)
js, count = re.subn(r'image\.src = reportPath \+ .*?\.join\("/"\);', 'image.src = photos[student.id];', js, count=1, flags=re.S)
assert count == 1
js = js.replace('image.src = "./photos/" + student.id + ".jpg";', 'image.src = photos[student.id];')
start = js.index('async function loadReport()')
end = js.index('dom.revision.addEventListener', start)
js = js[:start] + 'function loadReport() {\n  report = archive[dom.revision.value];\n  render();\n}\n\n' + js[end:]
js = js.replace('let request;\n', '')

def javascript(value):
    return json.dumps(value, ensure_ascii=False).replace('<', '\\u003c')

js = 'const archive = ' + javascript(archive) + ';\nconst photos = ' + javascript(photos) + ';\n' + js
html = html.replace('<link rel="stylesheet" href="./board.css">', '<style>\n' + css + '</style>')
html = html.replace('<script src="./board.js" defer></script>', '')
html = html.replace('<a class="link" href="/">일일 보고서 화면 ↗</a>', '<span class="link">오프라인 발표 예비본</span>')
html = html.replace('상태는 선택한 일일 발행본 기준', '11월 11일 시연 발행본 보관본')
html = html.replace('</body>', '<script>\n' + js + '\n</script>\n</body>')
assert 'fetch(' not in html and 'src="./' not in html and 'href="./' not in html
(root / 'dashboard-offline.html').write_text('\n'.join(line.rstrip() for line in html.splitlines()) + '\n', encoding='utf-8')
