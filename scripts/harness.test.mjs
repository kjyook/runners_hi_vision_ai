import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, renameSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { anchors, checkHarness, checkManifest, checkMarkdownLinks, checkSymlinks, inspectLifecycle, loadHarnessContract, markdownLinks, validateDocs } from './docs-lib.mjs';
import { runCheck, runSteps } from './check.mjs';
import { isDocumentationPath, parseArguments, runPrePr } from './pre-pr.mjs';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
function temporary(t) {
  const root = realpathSync(mkdtempSync(path.join(os.tmpdir(), 'runners-hi-harness-')));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  return root;
}
function write(root, file, value) {
  mkdirSync(path.dirname(path.join(root, file)), { recursive: true });
  writeFileSync(path.join(root, file), value);
}
const template = (name) => readFileSync(path.join(repository, `docs/spec/templates/${name}.md`), 'utf8');
const contractMarkdown = (value) => `# Fixture contract\n\n\`\`\`json\n${JSON.stringify(value)}\n\`\`\`\n`;
const writeContract = (root, value) => write(root, 'docs/agent/harness.md', contractMarkdown(value));

// A synthetic role/link tree, not a copy of the implementation under test. It
// needs no product files, Claude account/network access or native agent calls.
function harnessFixture(t) {
  const root = temporary(t);
  const contract = loadHarnessContract();
  for (const file of contract.requiredFiles) if (!(file in contract.expectedLinks)) write(root, file, '# Fixture source\n');
  for (const role of contract.roles) {
    const roleFile = `${contract.roleSources.markdownDirectory}/${role}.md`;
    write(root, roleFile, `---\nname: ${role}\ndescription: Fixture ${role}\n---\n\n# ${role}\n${contract.roleSources.requiredInstructions.join('\n')}\n`);
    write(root, `${contract.roleSources.codexDirectory}/${role}.toml`, `name = "${role}"\ndescription = "Fixture ${role}"\ndeveloper_instructions = ${JSON.stringify(contract.roleSources.codexInstructionTemplate.replace('{role}', role))}\n`);
  }
  for (const [file, settings] of Object.entries(contract.expectedSettings)) write(root, file, JSON.stringify(settings));
  for (const [file, destination] of Object.entries(contract.expectedLinks)) {
    const full = path.join(root, file);
    const target = path.resolve(path.dirname(full), destination);
    if (!existsSync(target)) mkdirSync(target, { recursive: true });
    mkdirSync(path.dirname(full), { recursive: true });
    symlinkSync(destination, full);
  }
  writeContract(root, contract);
  return { root, contract };
}

function lifecycleFixture(t, { first = [], second = [], approved = false } = {}) {
  const root = temporary(t);
  let spec = template('spec').replaceAll('SPEC-<번호>', 'SPEC-001')
    .replace('<SPEC-번호-WI-번호>', 'SPEC-001-WI-02');
  if (approved) {
    spec = spec.replace('| 승인 상태 | draft |', '| 승인 상태 | approved |')
      .replace('| <승인 전> | <승인 전> | <대상 버전> | <전체 또는 명시한 범위> | <대화·기록 참조와 승인 내용> |',
        '| 사용자 | 2026-10-10 | 1 | 전체 | 사용자 직접 승인 대화 참조 |')
      .replace('| <AC-NN> | <상황> | <구체적 판정 기준> | <자동/수동, fixture/실제 연동> | <WI ID> |',
        '| AC-01 | fixture | 기대 출력 | 자동 fixture | SPEC-001-WI-01, SPEC-001-WI-02 |');
  }
  write(root, 'docs/spec/001-demo/spec.md', spec);
  for (const [number, deps] of [['01', first], ['02', second]]) {
    const source = template('workitem').replaceAll('SPEC-<번호>-WI-<번호>', `SPEC-001-WI-${number}`)
      .replace('<상위 spec.md 링크·스펙 ID>', '[SPEC-001](../spec.md)')
      .replace('<상위 스펙의 사람 승인 기록 링크; 이 문서의 계획 본문도 해당 승인 범위에 포함>', '[승인 기록](../spec.md#사람의-승인-기록)')
      .replace('<상위 스펙의 계획 버전>', '1')
      .replace(/(\| 착수 선행 workitem·필요 산출물 \| )[^\n]+/, `$1${deps.join(', ') || '없음'} |`)
      .replace(/(\| 완료 전 통합 의존성 \| )[^\n]+/, '$1없음 |')
      .replace('| 연결한 기능 완료 조건 | <AC ID> |', `| 연결한 기능 완료 조건 | ${approved ? 'AC-01' : '없음'} |`);
    write(root, `docs/spec/001-demo/workitem/wi-${number}.md`, source);
  }
  const rows = [['01', first], ['02', second]].map(([number, deps], index) =>
    `| ${index + 1} | SPEC-001 v1 / [SPEC-001-WI-${number}](001-demo/workitem/wi-${number}.md) | 미배정 | ${deps.join(', ') || '없음'} | 없음 | pending | 미수행 | 미게시 | 로컬 | 없음 |`).join('\n');
  const todo = template('todo').replace(/^\| <우선순위>[^\n]+$/m, rows);
  write(root, 'docs/spec/todo.md', todo);
  return root;
}

test('Korean and duplicate GitHub anchors and explicit HTML anchors', () => {
  const actual = anchors('# 검증 결과\n## 검증 결과\n## 검증 결과-1\n## `source_sha` 확인\n<a id="custom"></a>\n');
  assert(actual.has('검증-결과'));
  assert(actual.has('검증-결과-1'));
  assert(actual.has('검증-결과-1-1'));
  assert(actual.has('custom'));
  assert(actual.has('source_sha-확인'));
});

test('links support escaped/nested destinations, angle paths and references; code is ignored', () => {
  const links = markdownLinks('[예](docs/a(b).md#한글) [공백](<docs/a b.md>) [참조][id]\n[id]: docs/c.md\n`[가짜](missing.md)`\n```md\n[가짜](missing.md)\n```');
  assert.deepEqual(new Set(links.map((link) => link.destination)), new Set(['docs/a(b).md#한글', 'docs/a b.md', 'docs/c.md']));
});

test('broken internal anchors fail while external URLs and template placeholders are ignored', (t) => {
  const root = temporary(t);
  write(root, 'docs/target.md', '# 검증 결과\n## 검증 결과');
  const source = path.join(root, 'README.md');
  const valid = '[예](docs/target.md#검증-결과-1) [외부](https://example.invalid/no) [양식](<SPEC-번호>)';
  assert.deepEqual(checkMarkdownLinks(root, new Map([[source, valid]])).errors, []);
  const result = checkMarkdownLinks(root, new Map([[source, '[오류](docs/target.md#없는-앵커) [밖](../escape.md)']]));
  assert.equal(result.errors.length, 2);
});

test('relative symlinks cannot escape the repository or point to missing sources', (t) => {
  const root = temporary(t);
  const outside = temporary(t);
  write(outside, 'outside.md', '# outside');
  symlinkSync(path.relative(root, path.join(outside, 'outside.md')), path.join(root, 'escape.md'));
  symlinkSync('missing.md', path.join(root, 'missing-link.md'));
  assert.equal(checkSymlinks(root, [path.join(root, 'escape.md'), path.join(root, 'missing-link.md')], false).length, 2);
});

test('both clients share one AGENTS entry and matching canonical roles/settings', (t) => {
  const { root } = harnessFixture(t);
  assert.deepEqual(checkHarness(root), []);
});

test('missing or invalid contracts cannot silently skip structural checks', (t) => {
  const root = temporary(t);
  assert.throws(() => validateDocs(root), /harness\.md/);
  write(root, 'docs/agent/harness.md', '{invalid');
  assert.throws(() => loadHarnessContract(root), /harness\.md/);
  for (const mutate of [
    (value) => { value.roles = []; },
    (value) => { value.roles.push(value.roles[0]); },
    (value) => { value.workStates = 'done'; },
    (value) => { delete value.requiredHeadings.spec; },
    (value) => { value.requiredFiles = []; },
    (value) => { value.forbiddenFiles = []; },
    (value) => { value.forbiddenFiles.push(value.forbiddenFiles[0]); },
    (value) => { value.requiredFiles.push(value.forbiddenFiles[0]); },
    (value) => { value.forbiddenFiles.push('docs/agent'); },
    (value) => { value.forbiddenFiles.push(value.roleSources.requiredInstructions[0]); },
    (value) => { value.expectedLinks['AGENTS.md'] = 'docs/agent/entry.md'; },
    (value) => { value.schemaVersion = 1; },
    (value) => { value.expectedImports = {}; },
    (value) => { value.markdownOnlyDirectories = []; },
    (value) => { value.roleSources.codexInstructionTemplate += '\nMore rules'; },
  ]) {
    const contract = loadHarnessContract();
    mutate(contract);
    writeContract(root, contract);
    assert.throws(() => loadHarnessContract(root), /harness\.md/);
  }
});

test('contract paths cannot point outside the repository or put rule sources outside docs', (t) => {
  const root = temporary(t);
  for (const mutate of [
    (value) => { value.requiredFiles.push('../outside.md'); },
    (value) => { value.expectedLinks['AGENTS.md'] = '../outside.md'; },
    (value) => { value.forbiddenFiles.push('/tmp/outside.md'); },
    (value) => { value.forbiddenFiles.push('../outside.md'); },
    (value) => { value.roleSources.markdownDirectory = 'other/agents'; },
    (value) => { value.roleSources.codexDirectory = '../agents'; },
    (value) => { value.markdownOnlyDirectories = ['/tmp/agent']; },
    (value) => { value.expectedSettings = { '../settings.json': {} }; },
  ]) {
    const contract = loadHarnessContract();
    mutate(contract);
    writeContract(root, contract);
    assert.throws(() => loadHarnessContract(root), /harness\.md/);
  }
});

test('a contract symlink to an outside source is rejected before reading it', (t) => {
  const root = temporary(t);
  const outside = temporary(t);
  write(outside, 'contract.md', contractMarkdown(loadHarnessContract()));
  mkdirSync(path.join(root, 'docs/agent'), { recursive: true });
  symlinkSync(path.join(outside, 'contract.md'), path.join(root, 'docs/agent/harness.md'));
  assert.throws(() => loadHarnessContract(root), /계약 원본이 docs 밖/);
});

test('retired entry paths cannot return as files, directories or broken symlinks', (t) => {
  const { root, contract } = harnessFixture(t);
  for (const file of contract.forbiddenFiles) {
    const full = path.join(root, file);
    for (const create of [() => write(root, file, '# Duplicate entry\n'), () => mkdirSync(full), () => symlinkSync('missing-source.md', full)]) {
      create();
      assert(checkHarness(root).some((error) => error.startsWith(`${file}:`) && error.includes('폐기한 하네스 경로')), file);
      rmSync(full, { recursive: true });
    }
  }
  assert.deepEqual(checkHarness(root), []);
});

test('AGENTS must link to the shared README and its source must stay available inside docs', (t) => {
  const { root } = harnessFixture(t);
  const entry = path.join(root, 'AGENTS.md');
  const target = path.join(root, 'docs/agent/README.md');
  rmSync(entry);
  write(root, 'AGENTS.md', readFileSync(target, 'utf8'));
  assert(checkHarness(root).some((error) => error.startsWith('AGENTS.md:') && error.includes('필수 연결')));
  rmSync(entry);
  symlinkSync('docs/agent/common.md', entry);
  assert(checkHarness(root).some((error) => error.startsWith('AGENTS.md:') && error.includes('필수 연결')));
  rmSync(entry);
  symlinkSync('docs/agent/README.md', entry);
  rmSync(target);
  assert(checkHarness(root).some((error) => error.startsWith('AGENTS.md:')));
  const outside = temporary(t);
  write(outside, 'outside.md', '# Outside\n');
  symlinkSync(path.join(outside, 'outside.md'), target);
  assert(checkHarness(root).some((error) => error.startsWith('AGENTS.md:') && error.includes('원본이 저장소 밖')));
});

test('Claude settings must be a regular repository file with the exact JSON contract', (t) => {
  const { root, contract } = harnessFixture(t);
  const canonical = Object.keys(contract.expectedSettings)[0];
  for (const wrong of [
    '{}', '{broken',
    '{"attribution":{"commit":"tool footer","pr":"","sessionUrl":false}}',
    '{"attribution":{"commit":"","pr":""}}',
    '{"attribution":{"commit":"","pr":"","sessionUrl":true}}',
    '{"attribution":{"commit":"","pr":"","sessionUrl":false},"permissions":{"defaultMode":"bypassPermissions"}}',
  ]) {
    write(root, canonical, wrong);
    assert(checkHarness(root).some((error) => error.startsWith(`${canonical}:`)));
  }
  write(root, '.local/settings-copy.json', JSON.stringify(contract.expectedSettings[canonical]));
  rmSync(path.join(root, canonical));
  symlinkSync('../.local/settings-copy.json', path.join(root, canonical));
  assert(checkHarness(root).some((error) => error.startsWith(`${canonical}:`) && error.includes('실제 일반 파일')));
  rmSync(path.join(root, canonical));
  const outside = temporary(t);
  write(outside, 'settings.json', JSON.stringify(contract.expectedSettings[canonical]));
  symlinkSync(path.join(outside, 'settings.json'), path.join(root, canonical));
  assert(checkHarness(root).some((error) => error.startsWith(`${canonical}:`) && error.includes('저장소 밖')));
});

test('role inventories and required shared instructions agree for both clients', (t) => {
  const { root, contract } = harnessFixture(t);
  const extra = `${contract.roleSources.markdownDirectory}/unassigned.md`;
  write(root, extra, '---\nname: unassigned\ndescription: Extra\n---\n');
  assert(checkHarness(root).some((error) => error.includes('역할 파일 목록')));
  rmSync(path.join(root, extra));
  const file = `${contract.roleSources.markdownDirectory}/${contract.roles[0]}.md`;
  write(root, file, readFileSync(path.join(root, file), 'utf8').replace('docs/agent/README.md', ''));
  assert(checkHarness(root).some((error) => error.includes('역할 Markdown 시작 참조 누락: docs/agent/README.md')));
});

test('Markdown contract requires exactly one complete JSON fence', (t) => {
  const root = temporary(t);
  const expected = loadHarnessContract();
  const valid = contractMarkdown(expected);
  for (const invalid of ['# No block\n', valid.replace(/\n```\n$/, ''), valid + valid,
    valid.replace('```json', '```yaml'), valid.replace('\n{', '\n{broken'), `${valid}\n\`\`\`text\nextra\n\`\`\`\n`]) {
    write(root, 'docs/agent/harness.md', invalid);
    assert.throws(() => loadHarnessContract(root), /harness\.md/);
  }
  write(root, 'docs/agent/harness.md', valid);
  assert.deepEqual(loadHarnessContract(root), expected);
});

test('Markdown-only harness excludes report HTML and handoff text from its format restriction', (t) => {
  const { root } = harnessFixture(t);
  write(root, 'docs/reports/demo.html', '<p>Report</p>');
  write(root, 'docs/handoff/demo.txt', 'Handoff');
  assert.deepEqual(checkHarness(root), []);
  for (const file of ['docs/agent/extra.json', 'docs/agent/subagents/extra.toml', 'docs/agent/nested/extra.txt']) {
    write(root, file, 'Extra');
    assert(checkHarness(root).some((error) => error.startsWith(`${file}:`) && error.includes('Markdown 일반 파일')));
    rmSync(path.join(root, file));
  }
});

test('Codex registration is a regular file with three fields and one role pointer', (t) => {
  const { root, contract } = harnessFixture(t);
  const role = contract.roles[0];
  const file = `${contract.roleSources.codexDirectory}/${role}.toml`;
  const original = readFileSync(path.join(root, file), 'utf8');
  write(root, file, `${original}model = "unrequested-model"\n`);
  assert(checkHarness(root).some((error) => error.startsWith(`${role} 역할:`) && error.includes('지원하지 않는')));
  const instruction = contract.roleSources.codexInstructionTemplate.replace('{role}', role);
  for (const altered of [`${instruction} Extra rule.`, `${instruction}\nExtra rule.`]) {
    write(root, file, original.replace(JSON.stringify(instruction), JSON.stringify(altered)));
    assert(checkHarness(root).some((error) => error.includes('지정한 한 줄 역할 Markdown 참조')));
  }
  write(root, '.local/registration-copy.toml', original);
  rmSync(path.join(root, file));
  symlinkSync('../../.local/registration-copy.toml', path.join(root, file));
  assert(checkHarness(root).some((error) => error.startsWith(`${role} 역할:`) && error.includes('실제 일반 파일')));
});

test('zero specs/workitems and an empty TODO are valid', (t) => {
  const root = temporary(t);
  write(root, 'docs/spec/todo.md', template('todo'));
  assert.deepEqual(inspectLifecycle(root).errors, []);
  assert.equal(inspectLifecycle(root).specs.size, 0);
});

test('future specs check versions and TODO linkage without fixed feature counts', (t) => {
  const root = lifecycleFixture(t);
  assert.deepEqual(inspectLifecycle(root).errors, []);
  const file = 'docs/spec/001-demo/workitem/wi-01.md';
  write(root, file, readFileSync(path.join(root, file), 'utf8').replace('| 기준 요구사항 버전 | 1 |', '| 기준 요구사항 버전 | 2 |'));
  assert(inspectLifecycle(root).errors.some((error) => error.includes('버전이 상위 스펙과 다릅니다')));
});

test('missing dependencies and dependency cycles fail even if TODO summaries match', (t) => {
  const missing = lifecycleFixture(t, { first: ['SPEC-099-WI-01'] });
  assert(inspectLifecycle(missing).errors.some((error) => error.includes('없는 의존 workitem')));
  const cycle = lifecycleFixture(t, { first: ['SPEC-001-WI-02'], second: ['SPEC-001-WI-01'] });
  assert(inspectLifecycle(cycle).errors.some((error) => error.includes('의존 순환')));
});

test('approved status alone cannot replace a matching human approval record', (t) => {
  const root = lifecycleFixture(t, { approved: true });
  assert.deepEqual(inspectLifecycle(root).errors, []);
  const file = 'docs/spec/001-demo/spec.md';
  write(root, file, readFileSync(path.join(root, file), 'utf8').replace('| 사용자 | 2026-10-10 | 1 | 전체 |', '| 사용자 | 2026-10-10 | 2 | 전체 |'));
  assert(inspectLifecycle(root).errors.some((error) => error.includes('사람 승인 기록')));
});

test('reference archive mutation is caught by bytes and SHA-256', (t) => {
  const root = temporary(t);
  const bytes = Buffer.from('preserved prototype');
  write(root, 'references/prototype.html', bytes);
  write(root, 'references/manifest.json', JSON.stringify({ files: [{ path: 'references/prototype.html', bytes: bytes.length,
    sha256: createHash('sha256').update(bytes).digest('hex') }] }));
  assert.deepEqual(checkManifest(root).errors, []);
  write(root, 'references/prototype.html', 'changed prototype');
  assert.equal(checkManifest(root).errors.length, 1);
});

test('check wrapper stops at failed exit codes and process spawn failures', () => {
  assert.equal(runSteps([[process.execPath, ['-e', 'process.exit(7)']], [process.execPath, ['-e', 'throw Error("must not run")']]], { log() {} }), 7);
  assert.equal(runSteps([['runners-hi-missing-command-for-test', []]], { log() {} }), 1);
});

test('check fails when workspace commands succeed but the final document check detects a changed harness', () => {
  const calls = [];
  let documentChecks = 0;
  const result = runCheck({ log() {}, spawn(command, args) {
    calls.push([command, ...args]);
    if (args[0] === 'scripts/check-docs.mjs') {
      documentChecks += 1;
      return { status: documentChecks === 2 ? 12 : 0 };
    }
    return { status: 0 };
  } });
  assert.equal(result, 12);
  assert.equal(documentChecks, 2);
  assert.deepEqual(calls.filter((call) => call.includes('turbo')).map((call) => call.at(-1)), ['lint', 'typecheck', 'test', 'build']);
  assert.deepEqual(calls.at(-1), [process.execPath, 'scripts/check-docs.mjs']);
});

test('pre-pr CLI rejects injection-shaped and duplicate options', () => {
  assert.throws(() => parseArguments(['--base', 'develop; echo token', '--mode', 'docs', '--evidence', '.local/pre-pr/evidence.json']));
  assert.throws(() => parseArguments(['--mode', 'docs', '--mode', 'docs', '--evidence', '.local/pre-pr/evidence.json']));
  assert.equal(parseArguments(['--mode', 'docs', '--evidence', '.local/pre-pr/evidence.json']).base, 'develop');
  assert(!isDocumentationPath('frontend/app/page.tsx'));
  assert(!isDocumentationPath('docs/service/feature.js'));
  assert(!isDocumentationPath('.github/workflows/ci.yml'));
});

function localGit(root, args) {
  return execFileSync('git', ['-C', root, ...args], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}
function commit(root, message) {
  localGit(root, ['add', '--all']);
  localGit(root, ['-c', 'user.name=Harness Fixture', '-c', 'user.email=fixture@example.invalid', 'commit', '--quiet', '-m', message]);
}
function gateFixture(t, { code = false, renameCode = false } = {}) {
  const directory = temporary(t);
  const root = path.join(directory, 'source');
  const origin = path.join(directory, 'origin.git');
  mkdirSync(root);
  execFileSync('git', ['init', '--quiet', '--bare', '--initial-branch=develop', origin]);
  localGit(root, ['init', '--quiet', '--initial-branch=develop']);
  write(root, '.gitignore', '.local/\n');
  write(root, 'README.md', '# fixture baseline\n');
  if (renameCode) write(root, 'backend/source.ts', 'export const fixture = 1;\n');
  commit(root, 'fixture baseline');
  const baseSha = localGit(root, ['rev-parse', 'HEAD']);
  localGit(root, ['remote', 'add', 'origin', origin]);
  localGit(root, ['push', '--quiet', 'origin', 'develop']);
  localGit(root, ['switch', '--quiet', '-c', 'codex/fixture']);
  write(root, code ? 'frontend/app/page.tsx' : 'README.md', code ? 'export default function Page() { return null; }\n' : '# fixture changed\n');
  if (renameCode) {
    mkdirSync(path.join(root, 'docs'));
    renameSync(path.join(root, 'backend/source.ts'), path.join(root, 'docs/source.md'));
  }
  commit(root, 'fixture change');
  const sourceSha = localGit(root, ['rev-parse', 'HEAD']);
  const evidence = { schemaVersion: 1, mode: 'docs', sourceSha, baseSha };
  for (const role of ['verifier', 'reviewer']) {
    const reportPath = `.local/pre-pr/${role}.md`;
    write(root, reportPath, `Synthetic ${role} evidence for Git guard tests; pnpm check is stubbed.\n`);
    evidence[role] = { status: 'pass', sourceSha, baseSha, reportPath };
  }
  write(root, '.local/pre-pr/evidence.json', JSON.stringify(evidence));
  return { root, origin, directory, evidence, options: { base: 'develop', mode: 'docs', evidence: '.local/pre-pr/evidence.json' } };
}

function featureGateFixture(t, options = {}) {
  const fixture = gateFixture(t);
  const plans = lifecycleFixture(t, { approved: true, ...options });
  cpSync(path.join(plans, 'docs'), path.join(fixture.root, 'docs'), { recursive: true });
  const todo = 'docs/spec/todo.md';
  write(fixture.root, todo, readFileSync(path.join(fixture.root, todo), 'utf8').replace('| pending |', '| reviewing |'));
  commit(fixture.root, 'fixture approved feature plan');
  fixture.options.mode = 'feature';
  fixture.options.workitem = 'docs/spec/001-demo/workitem/wi-01.md';
  fixture.evidence.mode = 'feature';
  fixture.evidence.specId = 'SPEC-001';
  fixture.evidence.workitemId = 'SPEC-001-WI-01';
  fixture.evidence.requirementsVersion = 1;
  updateSourceEvidence(fixture);
  return fixture;
}

function updateSourceEvidence(fixture) {
  fixture.evidence.sourceSha = localGit(fixture.root, ['rev-parse', 'HEAD']);
  for (const role of ['verifier', 'reviewer']) fixture.evidence[role].sourceSha = fixture.evidence.sourceSha;
  write(fixture.root, '.local/pre-pr/evidence.json', JSON.stringify(fixture.evidence));
}

test('unborn HEAD fails before an unavailable base/evidence can be mistaken for success', (t) => {
  const root = temporary(t);
  localGit(root, ['init', '--quiet']);
  assert.throws(() => runPrePr({ base: 'develop', mode: 'docs', evidence: '.local/pre-pr/evidence.json' }, { root, log() {}, check: () => 0 }), /unborn HEAD/);
});

test('documentation mode cannot bypass feature code checks', (t) => {
  const fixture = gateFixture(t, { code: true });
  let called = false;
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check() { called = true; return 0; } }), /코드\/설정 변경/);
  assert.equal(called, false);
});

test('renaming product code to Markdown cannot bypass documentation mode', (t) => {
  const fixture = gateFixture(t, { renameCode: true });
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 0 }), /backend\/source\.ts/);
});

test('stale reviewer SHA and failed checks remain failures', (t) => {
  const fixture = gateFixture(t);
  fixture.evidence.reviewer.sourceSha = fixture.evidence.baseSha;
  write(fixture.root, '.local/pre-pr/evidence.json', JSON.stringify(fixture.evidence));
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 0 }), /reviewer/);
  fixture.evidence.reviewer.sourceSha = fixture.evidence.sourceSha;
  write(fixture.root, '.local/pre-pr/evidence.json', JSON.stringify(fixture.evidence));
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 9 }), /check 실패/);
});

test('source mutation during check fails; clean matching local-remote guards pass', (t) => {
  const fixture = gateFixture(t);
  const result = runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 0 });
  assert.equal(result.sourceSha, fixture.evidence.sourceSha);
  assert.equal(result.baseSha, fixture.evidence.baseSha);
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check() {
    write(fixture.root, 'README.md', '# changed during check'); return 0;
  } }), /검사 중 source 파일/);
});

test('a remote base advancement during check forces refreshed evidence and a new full gate', (t) => {
  const fixture = gateFixture(t);
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check() {
    const other = path.join(fixture.directory, 'other');
    execFileSync('git', ['clone', '--quiet', fixture.origin, other]);
    write(other, 'README.md', '# concurrent base advancement');
    commit(other, 'fixture advancing remote');
    localGit(other, ['push', '--quiet', 'origin', 'develop']);
    return 0;
  } }), /원격 base가 바뀌었습니다/);
});

test('feature gate requires current human-approved workitem scope and matching version evidence', (t) => {
  const fixture = featureGateFixture(t);
  assert.equal(runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 0 }).workitem, 'SPEC-001-WI-01');
  for (const [field, invalid] of [['requirementsVersion', 2], ['workitemId', 'SPEC-001-WI-02'], ['specId', 'SPEC-099']]) {
    const previous = fixture.evidence[field];
    fixture.evidence[field] = invalid;
    write(fixture.root, '.local/pre-pr/evidence.json', JSON.stringify(fixture.evidence));
    assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 0 }), /workitemId\/specId\/requirementsVersion/, field);
    fixture.evidence[field] = previous;
  }
  const file = 'docs/spec/001-demo/spec.md';
  write(fixture.root, file, readFileSync(path.join(fixture.root, file), 'utf8').replace('| 1 | 전체 | 사용자 직접', '| 1 | SPEC-001-WI-02 | 사용자 직접'));
  commit(fixture.root, 'fixture narrowing human approval');
  updateSourceEvidence(fixture);
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 0 }), /workitem 범위를 포함한 사람의 승인/);
});

test('dependency marked done still requires an actual squash commit in the exact remote base', (t) => {
  const fixture = featureGateFixture(t, { first: ['SPEC-001-WI-02'] });
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 0 }), /done이 아닙니다/);
  const file = 'docs/spec/todo.md';
  write(fixture.root, file, readFileSync(path.join(fixture.root, file), 'utf8').replace('| pending |', '| done |'));
  const wi = 'docs/spec/001-demo/workitem/wi-02.md';
  write(fixture.root, wi, readFileSync(path.join(fixture.root, wi), 'utf8')
    .replace('- 병합 결과·squash 커밋: <미병합 또는 실제 결과>', `- 병합 결과·squash 커밋: ${fixture.evidence.sourceSha}`));
  commit(fixture.root, 'fixture recording unmerged dependency');
  updateSourceEvidence(fixture);
  assert.throws(() => runPrePr(fixture.options, { root: fixture.root, log() {}, check: () => 0 }), /정확한 대상 base에 반영되지/);
});
