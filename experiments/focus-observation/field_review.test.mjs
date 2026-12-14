import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

// Pure JavaScript form tests. No browser, network, or native UI automation.
function fixture(mode = 'fixture') {
  const sample = id => ({ reviewId: id, study_visual_support: null, reason: '',
    visibility: { eyes: null, face: null, hands: null, book: null },
    head: { yaw: null, pitch: null }, gaze: null, partialBodyConditions: [] });
  const template = { schema: 'focus-blind-field-review-v1', packetId: 'test-packet',
    reviewer: { id: '', kind: null }, completedAtUtc: null,
    attestations: { directPixelReview: false, blindToModelPredictions: false, independentOfModelDevelopment: false },
    samples: [sample('a'), sample('b')] };
  const packet = { mode, packetId: template.packetId, template,
    samples: [{ reviewId: 'a', image: 'images/a.png' }, { reviewId: 'b', image: 'images/b.png' }] };
  const elements = new Map(), downloads = [];
  function node(tag = 'div') {
    const n = { tag, value: '', checked: false, textContent: '', disabled: false, children: [],
      append(...children) { this.children.push(...children); },
      click() { if (this.download) downloads.push({ name: this.download, url: this.href }); } };
    Object.defineProperty(n, 'id', { set(id) { this._id = id; elements.set(id, this); }, get() { return this._id; } });
    return n;
  }
  const document = { getElementById(id) { if (!elements.has(id)) { const n = node(); n.id = id; } return elements.get(id); },
    createElement: node, createTextNode: text => ({ textContent: text }) };
  const blobs = [];
  const context = vm.createContext({ document, structuredClone, Blob,
    URL: { createObjectURL(blob) { blobs.push(blob); return `blob:test-${blobs.length}`; }, revokeObjectURL() {} },
    setTimeout(fn) { fn(); }, console });
  const html = readFileSync(new URL('./field_review.html', import.meta.url), 'utf8');
  const script = html.match(/<script>([\s\S]*?)<\/script>/)[1].replace('/*PACKET_JSON*/null', JSON.stringify(packet));
  vm.runInContext(script, context);
  return { context, elements, downloads, blobs, template, read: expression => vm.runInContext(expression, context),
    run: source => vm.runInContext(source, context), element: id => document.getElementById(id) };
}

function fillUnknown(f) {
  f.element('study').value = 'unknown'; f.element('reason').value = 'Fixture; no real human judgment.';
  for (const k of ['eyes', 'face', 'hands', 'book']) f.element(`vis-${k}`).value = 'unknown';
  for (const k of ['yaw', 'pitch', 'gaze']) f.element(`dir-${k}`).value = 'unknown';
}

test('initial labels stay unwritten and complete export is blocked', () => {
  const f = fixture();
  assert.equal(f.element('study').value, '');
  f.element('export').onclick();
  assert.equal(f.downloads.length, 0);
  assert.match(f.element('notice').textContent, /미작성/);
});

test('navigation preserves answers and revisits incomplete photos', () => {
  const f = fixture(); fillUnknown(f); f.element('next').onclick();
  assert.equal(f.element('study').value, '');
  f.element('prev').onclick(); assert.equal(f.element('study').value, 'unknown');
  f.element('export').onclick(); assert.equal(f.read('position'), 1);
  assert.equal(f.downloads.length, 0);
});

test('nonvisible eyes with a known gaze are rejected without overwriting the answer', () => {
  const f = fixture(); fillUnknown(f); f.element('dir-gaze').value = 'down'; f.element('export').onclick();
  assert.match(f.element('notice').textContent, /눈이 보이지/);
  assert.equal(f.element('dir-gaze').value, 'down');
});

test('draft export is explicitly incomplete and does not manufacture independence', async () => {
  const f = fixture(); f.element('draft').onclick();
  const data = JSON.parse(await f.blobs[0].text());
  assert.equal(data.completedAtUtc, null);
  assert.equal(data.samples[0].study_visual_support, null);
  assert.equal(data.attestations.independentOfModelDevelopment, false);
});

test('fixture completion remains agent-authored with false human independence declarations', async () => {
  const f = fixture(); fillUnknown(f); f.element('next').onclick(); fillUnknown(f);
  f.element('reviewer').value = 'automated-fixture'; f.element('kind').value = 'agent';
  f.element('export').onclick();
  assert.equal(f.downloads.length, 1);
  const data = JSON.parse(await f.blobs[0].text());
  assert.equal(data.reviewer.kind, 'agent');
  assert.ok(Object.values(data.attestations).every(v => v === false));
  assert.equal(data.samples.length, 2); assert.ok(data.completedAtUtc);
});

test('field completion requires explicit human review and independence declarations', () => {
  const f = fixture('field'); fillUnknown(f); f.element('next').onclick(); fillUnknown(f);
  f.element('reviewer').value = 'test'; f.element('kind').value = 'human'; f.element('export').onclick();
  assert.equal(f.downloads.length, 0); assert.match(f.element('notice').textContent, /확인 항목/);
  for (const k of ['direct', 'blind', 'independent']) f.element(k).checked = true;
  f.element('kind').value = 'agent'; f.element('export').onclick();
  assert.equal(f.downloads.length, 0); assert.match(f.element('notice').textContent, /독립된 사람/);
});

test('corrupt import does not replace the current valid draft', async () => {
  const f = fixture(); fillUnknown(f); f.run('save()');
  const before = f.read('JSON.stringify(data)');
  const malformed = structuredClone(f.template); malformed.reviewer = null;
  await f.element('import').onchange({ target: { files: [{ text: async () => JSON.stringify(malformed) }] } });
  assert.match(f.element('notice').textContent, /불러오기 실패/);
  assert.equal(f.read('JSON.stringify(data)'), before);
});

test('foreign, duplicate or malformed photo rows cannot enter the current draft', async () => {
  for (const change of [d => d.packetId = 'foreign', d => d.samples[1] = d.samples[0], d => d.samples[0].visibility.eyes = 'inferred']) {
    const f = fixture(); const d = structuredClone(f.template); change(d);
    const before = f.read('JSON.stringify(data)');
    await f.element('import').onchange({ target: { files: [{ text: async () => JSON.stringify(d) }] } });
    assert.match(f.element('notice').textContent, /불러오기 실패/);
    assert.equal(f.read('JSON.stringify(data)'), before);
  }
});

test('saved draft restores by opaque ID even when file order differs', async () => {
  const f = fixture(); const d = structuredClone(f.template);
  d.samples[0].reason = 'retained draft'; d.samples.reverse();
  await f.element('import').onchange({ target: { files: [{ text: async () => JSON.stringify(d) }] } });
  assert.equal(f.element('reason').value, 'retained draft');
  assert.equal(f.read('data.samples[0].reviewId'), 'a');
});
