import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { lstatSync, readFileSync, realpathSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { approvalRows, inspectLifecycle, isInside, workitemIds } from './docs-lib.mjs';

const repositoryRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const shaPattern = /^(?:[a-f\d]{40}|[a-f\d]{64})$/;

export class GateError extends Error {}
const assert = (condition, message) => { if (!condition) throw new GateError(message); };

function gitResult(root, args) {
  const result = spawnSync('git', args, { cwd: root, encoding: 'utf8', shell: false, maxBuffer: 32 * 1024 * 1024 });
  if (result.error || result.signal) throw new GateError(`git ${args[0]} 실행 실패 (${result.error?.code ?? result.signal})`);
  return result;
}

function git(root, args) {
  const result = gitResult(root, args);
  // Do not echo remote stderr/URLs: a misconfigured remote can contain credentials.
  assert(result.status === 0, `git ${args[0]} 실패 (exit ${result.status}). 네트워크·sandbox 접근 또는 Git 상태를 확인하세요.`);
  return result.stdout;
}

const fingerprint = (bytes) => createHash('sha256').update(bytes).digest('hex');

function localEvidenceFile(root, supplied, { json = false } = {}) {
  assert(typeof supplied === 'string' && supplied.length > 0, '근거 파일 경로가 필요합니다');
  const file = path.resolve(root, supplied);
  const relative = path.relative(root, file).split(path.sep).join('/');
  assert(isInside(root, file) && relative.startsWith('.local/pre-pr/'), '근거는 저장소 .local/pre-pr/ 안에 둡니다');
  assert(json ? /\.json$/i.test(file) : /\.(?:json|md|txt)$/i.test(file), '허용되지 않은 근거 파일 형식');
  try {
    assert(lstatSync(file).isFile(), '근거 파일은 일반 파일이어야 합니다');
    assert(isInside(path.join(root, '.local/pre-pr'), realpathSync(file)), '근거 파일의 실제 위치가 .local/pre-pr/ 밖입니다');
  } catch (error) { if (error instanceof GateError) throw error; throw new GateError(`근거 파일을 읽을 수 없습니다: ${relative}`); }
  assert(gitResult(root, ['check-ignore', '--quiet', '--no-index', '--', relative]).status === 0, `근거 파일이 Git 제외되지 않았습니다: ${relative}`);
  assert(git(root, ['ls-files', '--', relative]).length === 0, `근거 파일을 Git에 추적하면 안 됩니다: ${relative}`);
  const bytes = readFileSync(file);
  assert(bytes.length > 0 && bytes.length <= 1024 * 1024, '근거 파일은 비어 있지 않은 1 MiB 이하 파일이어야 합니다');
  return { file, fingerprint: fingerprint(bytes), bytes };
}

export function isDocumentationPath(file) {
  if (/^[^/]+\.md$/i.test(file)) return true;
  if (/^docs\/.*\.(?:md|txt)$/i.test(file)) return true;
  if (/^docs\/agent\/adapters\/codex\/(?:planner|implementer|verifier|reviewer)\.toml$/.test(file)) return true;
  return ['.github/pull_request_template.md', '.claude/CLAUDE.md', '.codex/agents', '.claude/agents', '.claude/rules'].includes(file);
}

export function parseArguments(args) {
  const options = { base: 'develop', mode: 'feature' };
  if (args.length === 1 && (args[0] === '--help' || args[0] === '-h')) return { help: true };
  const names = new Map([['--base', 'base'], ['--mode', 'mode'], ['--evidence', 'evidence'], ['--workitem', 'workitem']]);
  const used = new Set();
  for (let index = 0; index < args.length; index += 2) {
    const name = names.get(args[index]);
    assert(name && !used.has(name) && args[index + 1] && !args[index + 1].startsWith('--'), `잘못된/중복 인수: ${args[index]}`);
    used.add(name);
    options[name] = args[index + 1];
  }
  assert(['develop', 'main'].includes(options.base), '--base는 develop 또는 main입니다');
  assert(['feature', 'docs'].includes(options.mode), '--mode는 feature 또는 docs입니다');
  assert(options.evidence, '--evidence .local/pre-pr/evidence.json이 필요합니다');
  assert(options.mode !== 'feature' || options.workitem, 'feature 모드에는 --workitem이 필요합니다');
  assert(options.mode !== 'docs' || !options.workitem, 'docs 모드에는 --workitem을 지정하지 않습니다');
  return options;
}

function approvedWorkitem(root, options, evidence, baseSha) {
  const file = path.resolve(root, options.workitem);
  assert(isInside(root, file) && /^docs\/spec\/\d{3,}-[a-z\d-]+\/workitem\/wi-\d{2,}\.md$/.test(path.relative(root, file).split(path.sep).join('/')), '정식 개별 workitem 경로가 필요합니다');
  const lifecycle = inspectLifecycle(root);
  assert(lifecycle.errors.length === 0, `스펙/workitem/TODO 검사 실패: ${lifecycle.errors.join('; ')}`);
  const wi = [...lifecycle.workitems.values()].find((item) => item.file === file);
  assert(wi, '지정한 workitem 문서를 찾을 수 없습니다');
  const spec = lifecycle.specs.get(wi.specId);
  assert(spec.state === 'approved' && wi.version === spec.version, '현재 workitem 버전의 상위 스펙이 approved여야 합니다');
  assert(wi.state === 'reviewing', '게시 전 workitem 상태는 reviewing이어야 합니다. 로컬 리뷰만으로 done을 기록하지 않습니다.');
  assert(approvalRows(spec.content, spec.version).some((row) => /전체/.test(row.cells[3]) || workitemIds(row.cells[3]).includes(wi.id)), '현재 버전·workitem 범위를 포함한 사람의 승인 기록이 필요합니다');
  assert(evidence.workitemId === wi.id && evidence.specId === spec.id && evidence.requirementsVersion === spec.version, '근거의 workitemId/specId/requirementsVersion이 문서와 다릅니다');
  for (const id of new Set([...wi.start, ...wi.integration])) {
    const dependency = lifecycle.workitems.get(id);
    assert(dependency?.state === 'done', `필수 의존 workitem이 done이 아닙니다: ${id}`);
    const recorded = /^- 병합 결과·squash 커밋:\s*(.+)$/m.exec(dependency.content)?.[1] ?? '';
    const commits = recorded.match(/\b(?:[a-f\d]{64}|[a-f\d]{40})\b/g) ?? [];
    assert(commits.length === 1, `의존 workitem의 실제 squash commit SHA 한 개가 필요합니다: ${id}`);
    assert(gitResult(root, ['merge-base', '--is-ancestor', commits[0], baseSha]).status === 0, `의존 workitem이 정확한 대상 base에 반영되지 않았습니다: ${id}`);
  }
  return wi.id;
}

function defaultCheck(root) {
  const pnpm = process.platform === 'win32' ? 'pnpm.cmd' : 'pnpm';
  const result = spawnSync(pnpm, ['check'], { cwd: root, stdio: 'inherit', shell: false });
  if (result.error || result.signal) throw new GateError(`pnpm check 실행 실패 (${result.error?.code ?? result.signal})`);
  return result.status ?? 1;
}

export function runPrePr(options, { root = repositoryRoot, check = defaultCheck, log = console.log } = {}) {
  root = realpathSync(root);
  assert(['develop', 'main'].includes(options.base) && ['feature', 'docs'].includes(options.mode), '허용되지 않은 base/mode');
  const head = gitResult(root, ['rev-parse', '--verify', 'HEAD^{commit}']);
  assert(head.status === 0 && shaPattern.test(head.stdout.trim()), 'unborn HEAD: 최초 커밋 전에는 exact-base gate를 통과할 수 없습니다');
  const sourceSha = head.stdout.trim();
  log(`원격 기준 확인: git fetch --no-tags origin refs/heads/${options.base}`);
  git(root, ['fetch', '--no-tags', 'origin', `refs/heads/${options.base}`]);
  const baseSha = git(root, ['rev-parse', '--verify', 'FETCH_HEAD^{commit}']).trim();
  assert(shaPattern.test(baseSha), 'fetch한 원격 base commit이 없습니다');
  log(`source ${sourceSha}\nbase ${baseSha}`);
  assert(git(root, ['status', '--porcelain=v1', '-z', '--untracked-files=all']).length === 0, 'source가 깨끗하지 않습니다: 추적 변경·untracked 파일을 먼저 정리하세요');
  assert(gitResult(root, ['merge-base', '--is-ancestor', baseSha, sourceSha]).status === 0, 'source에 정확한 원격 base가 포함되지 않습니다. 기준 동기화와 영향 검증이 필요합니다.');
  // Treat renames as a deletion plus an addition, so moving product code under
  // docs/ cannot hide the original code path from the documentation-only gate.
  const changes = git(root, ['diff', '--no-renames', '--name-only', '-z', baseSha, sourceSha, '--']).split('\0').filter(Boolean);
  assert(changes.length > 0, 'base와 source의 변경이 없습니다');
  if (options.mode === 'docs') {
    const outOfScope = changes.filter((file) => !isDocumentationPath(file));
    assert(outOfScope.length === 0, `docs 모드에 코드/설정 변경이 포함되었습니다: ${outOfScope.join(', ')}`);
  } else assert(options.workitem, 'feature 모드에는 --workitem이 필요합니다');
  const files = [localEvidenceFile(root, options.evidence, { json: true })];
  let evidence;
  try { evidence = JSON.parse(files[0].bytes.toString('utf8')); } catch { throw new GateError('근거 JSON을 해석할 수 없습니다'); }
  assert(evidence && evidence.schemaVersion === 1 && evidence.mode === options.mode, '근거 schemaVersion/mode가 다릅니다');
  assert(evidence.sourceSha === sourceSha && evidence.baseSha === baseSha, '근거 sourceSha/baseSha가 현재 정확한 source/base와 다릅니다');
  for (const role of ['verifier', 'reviewer']) {
    const record = evidence[role];
    assert(record?.status === 'pass' && record.sourceSha === sourceSha && record.baseSha === baseSha, `${role}의 pass/sourceSha/baseSha 근거가 일치하지 않습니다`);
    files.push(localEvidenceFile(root, record.reportPath));
  }
  const workitem = options.mode === 'feature' ? approvedWorkitem(root, options, evidence, baseSha) : null;
  log('실행: pnpm check');
  const code = check(root);
  assert(code === 0, `pnpm check 실패 (exit ${code})`);
  assert(git(root, ['rev-parse', '--verify', 'HEAD^{commit}']).trim() === sourceSha, '검사 중 source commit이 바뀌었습니다');
  assert(git(root, ['status', '--porcelain=v1', '-z', '--untracked-files=all']).length === 0, '검사 중 source 파일이 바뀌었습니다');
  for (const file of files) assert(fingerprint(readFileSync(file.file)) === file.fingerprint, '검사 중 검증/리뷰 근거가 바뀌었습니다');
  const remote = git(root, ['ls-remote', '--exit-code', 'origin', `refs/heads/${options.base}`]).trim().split(/\s+/);
  assert(remote.length === 2 && remote[0] === baseSha && remote[1] === `refs/heads/${options.base}`, '검사 중 원격 base가 바뀌었습니다. fetch·영향 근거 갱신·전체 gate 재실행이 필요합니다.');
  log('기술 검사 통과. 이 결과는 사람 승인·게시·PR 리뷰·병합 권한을 대신하지 않습니다.');
  return { sourceSha, baseSha, mode: options.mode, workitem, changedFiles: changes.length };
}

const help = `사용법:
  pnpm pre-pr --base develop --mode feature --workitem docs/spec/001-feature/workitem/wi-01.md --evidence .local/pre-pr/evidence.json
  pnpm pre-pr --base develop --mode docs --evidence .local/pre-pr/evidence.json

근거 JSON (schemaVersion 1):
  mode: feature | docs
  sourceSha, baseSha: 실제 commit SHA
  verifier, reviewer: { status: "pass", sourceSha, baseSha, reportPath: ".local/pre-pr/<역할>.md" }
  feature 추가 필드: workitemId, specId, requirementsVersion (정수)
근거·보고서는 Git 제외된 .local/pre-pr/ 일반 파일이어야 합니다.
실제 pnpm check를 실행하며 원격 읽기는 fetch/ls-remote만 수행합니다. 커밋·푸시·PR 생성·병합은 하지 않습니다.
`;

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const options = parseArguments(process.argv.slice(2));
    if (options.help) console.log(help);
    else runPrePr(options);
  } catch (error) {
    console.error(`게시 전 검사 실패: ${error.message}`);
    process.exitCode = 1;
  }
}
