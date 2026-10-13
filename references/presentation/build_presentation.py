from pathlib import Path
from base64 import b64encode
root = Path('/Users/kjyook/Documents/Codex/2026-09-29/new-chat')
s = (root/'work/runners-high-presentation.template.html').read_text()
image = b64encode((root/'outputs/runners-high-preview.png').read_bytes()).decode()
s = s.replace('__PROTOTYPE_SCREEN__','data:image/png;base64,'+image)
output = root/'outputs/runners-high-presentation.html'
output.write_text(s)
js=s.split('<script>',1)[1].split('</script>',1)[0]
(root/'work/presentation.js').write_text(js)
print(f'{output.name}: {output.stat().st_size:,} bytes, 10 slides')
