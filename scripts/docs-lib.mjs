import { createHash } from 'node:crypto';
import { existsSync, lstatSync, readFileSync, readdirSync, readlinkSync, realpathSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { isDeepStrictEqual } from 'node:util';

const excluded = new Set([
  '.git', 'node_modules', '.pnpm-store', 'dist', '.next', '.turbo', 'artifacts', '.local',
  'coverage', 'data', '.venv', '__pycache__', '.aws', 'frontend', 'backend', 'packages', 'scripts',
]);
const repositoryRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const contractFile = 'docs/agent/harness.md';

// This is a format validator, not a second policy source. Required/forbidden
// paths, settings and role contracts are all supplied by docs.
export function loadHarnessContract(root = repositoryRoot) {
  root = realpathSync(root);
  const fail = (message) => { throw new Error(`${contractFile}: ${message}`); };
  const record = (value, label, keys) => {
    if (!value || typeof value !== 'object' || Array.isArray(value) || Object.keys(value).length === 0) fail(`${label}은 비어 있지 않은 객체여야 합니다`);
    if (keys && !isDeepStrictEqual(Object.keys(value).sort(), [...keys].sort())) fail(`${label} 필드 구성이 다릅니다`);
  };
  const strings = (value, label) => {
    if (!Array.isArray(value) || value.length === 0 || value.some((item) => typeof item !== 'string' || !item.trim() || item !== item.trim())) fail(`${label}은 비어 있지 않은 문자열 배열이어야 합니다`);
    if (new Set(value).size !== value.length) fail(`${label}에 중복 값이 있습니다`);
  };
  const relativePath = (value, label, base = root) => {
    if (typeof value !== 'string' || !value || /[\\\x00-\x20?#]/.test(value) || /^[a-z][a-z\d+.-]*:/i.test(value)
      || path.posix.isAbsolute(value) || path.posix.normalize(value) !== value) fail(`${label}: 상대 경로 형식이 잘못되었습니다`);
    const target = path.resolve(base, value);
    if (!isInside(root, target) || target === root) fail(`${label}: 저장소 밖 경로입니다`);
    return target;
  };
  const sourcePath = (value, label, base = root) => {
    const target = relativePath(value, label, base);
    if (!isInside(path.join(root, 'docs'), target) || target === path.join(root, 'docs')) fail(`${label}: 규칙 원본은 docs 안에 있어야 합니다`);
    return target;
  };
  try {
    if (!isInside(path.join(root, 'docs'), realpathSync(path.join(root, contractFile)))) fail('계약 원본이 docs 밖입니다');
    const source = readFileSync(checkedSource(root, contractFile, { regular: true }), 'utf8').replace(/\r\n/g, '\n');
    const fences = [...source.matchAll(/^ {0,3}(`{3,}|~{3,})([^\n]*)$/gm)];
    if (fences.length !== 2 || fences[0][1] !== '```' || fences[0][2] !== 'json' || fences[1][1] !== '```' || fences[1][2].trim()) fail('정확히 하나의 닫힌 json 코드 블록이 필요합니다');
    const value = JSON.parse(source.slice(fences[0].index + fences[0][0].length, fences[1].index));
    record(value, '계약', ['schemaVersion', 'roles', 'approvalStates', 'workStates', 'requiredHeadings', 'expectedLinks', 'expectedSettings', 'roleSources', 'requiredFiles', 'forbiddenFiles', 'markdownOnlyDirectories']);
    if (value.schemaVersion !== 3) fail('지원하지 않는 schemaVersion');
    for (const key of ['roles', 'approvalStates', 'workStates', 'requiredFiles', 'forbiddenFiles', 'markdownOnlyDirectories']) strings(value[key], key);
    for (const role of value.roles) if (!/^[a-z][a-z\d-]*$/.test(role)) fail(`잘못된 역할 이름: ${role}`);
    record(value.requiredHeadings, 'requiredHeadings', ['spec', 'workitem', 'todo']);
    for (const [key, titles] of Object.entries(value.requiredHeadings)) strings(titles, `requiredHeadings.${key}`);
    for (const key of ['requiredFiles', 'forbiddenFiles']) for (const file of value[key]) relativePath(file, key);
    record(value.expectedLinks, 'expectedLinks');
    for (const [file, destination] of Object.entries(value.expectedLinks)) sourcePath(destination, `expectedLinks.${file}`, path.dirname(relativePath(file, 'expectedLinks')));
    record(value.expectedSettings, 'expectedSettings');
    for (const [file, settings] of Object.entries(value.expectedSettings)) {
      relativePath(file, 'expectedSettings');
      record(settings, `expectedSettings.${file}`);
    }
    record(value.roleSources, 'roleSources', ['markdownDirectory', 'codexDirectory', 'requiredInstructions', 'codexInstructionTemplate']);
    sourcePath(value.roleSources.markdownDirectory, 'roleSources.markdownDirectory');
    relativePath(value.roleSources.codexDirectory, 'roleSources.codexDirectory');
    strings(value.roleSources.requiredInstructions, 'roleSources.requiredInstructions');
    for (const source of value.roleSources.requiredInstructions) sourcePath(source, 'roleSources.requiredInstructions');
    const instruction = value.roleSources.codexInstructionTemplate;
    if (typeof instruction !== 'string' || /[\r\n]/.test(instruction) || instruction.split('{role}').length !== 2
      || !instruction.includes(`${value.roleSources.markdownDirectory}/{role}.md`)) fail('codexInstructionTemplate은 역할 Markdown 경로를 읽는 한 줄이어야 합니다');
    for (const directory of value.markdownOnlyDirectories) sourcePath(directory, 'markdownOnlyDirectories');
    const required = [...value.requiredFiles, ...Object.keys(value.expectedSettings), ...value.roleSources.requiredInstructions, ...value.markdownOnlyDirectories,
      value.roleSources.markdownDirectory, value.roleSources.codexDirectory,
      ...value.roles.flatMap((role) => [`${value.roleSources.markdownDirectory}/${role}.md`, `${value.roleSources.codexDirectory}/${role}.toml`]),
      ...Object.entries(value.expectedLinks).flatMap(([file, destination]) => [file, path.join(path.dirname(file), destination)]),
    ];
    for (const forbidden of value.forbiddenFiles) {
      if (required.some((file) => isInside(path.resolve(root, forbidden), path.resolve(root, file)))) fail(`필수·금지 경로가 충돌합니다: ${forbidden}`);
    }
    return value;
  } catch (error) {
    if (error.message.startsWith(`${contractFile}:`)) throw error;
    fail(error.message);
  }
}

// Lifecycle/pre-PR fixtures intentionally use this checker's canonical contract
// without copying the whole harness. validateDocs/checkHarness load the actual
// target checkout's contract instead; a missing/invalid contract is never skipped.
const canonicalContract = loadHarnessContract();
export const approvalStates = new Set(canonicalContract.approvalStates);
export const workStates = new Set(canonicalContract.workStates);

export function isInside(root, target) {
  const relative = path.relative(root, target);
  return relative === '' || (!relative.startsWith(`..${path.sep}`) && relative !== '..' && !path.isAbsolute(relative));
}

const relativeName = (root, file) => path.relative(root, file).split(path.sep).join('/');
const read = (root, file) => readFileSync(path.join(root, file), 'utf8');

// Remove fenced/inline code and HTML comments before looking for Markdown links.
// Preserve newlines so diagnostics still identify the original document line.
export function prose(markdown, inline = true) {
  let fence;
  const lines = markdown.replace(/<!--[^]*?-->/g, (value) => value.replace(/[^\n]/g, ' ')).split('\n');
  const result = lines.map((line) => {
    const marker = /^ {0,3}(`{3,}|~{3,})/.exec(line);
    if (!fence && marker) { fence = marker[1]; return ''; }
    if (fence) {
      if (new RegExp(`^ {0,3}${fence[0]}{${fence.length},}\\s*$`).test(line)) fence = undefined;
      return '';
    }
    return line;
  }).join('\n');
  return inline ? result.replace(/(`+)[^]*?\1/g, (value) => value.replace(/[^\n]/g, ' ')) : result;
}

function textOf(markdown) {
  return markdown.replace(/!?(?:\[([^\]]*)\])\([^]*?\)/g, '$1')
    .replace(/<[^>]+>/g, '').replace(/[\*_`~]/g, '').replace(/\\([\p{P}\p{S}])/gu, '$1')
    .replace(/&amp;/g, '&').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"').trim();
}

function headingText(markdown) {
  return markdown.replace(/!?(?:\[([^\]]*)\])\([^]*?\)/g, '$1').replace(/<[^>]+>/g, '')
    .replace(/(`+)([^]*?)\1/g, '$2').replace(/(\*\*|__|~~)([^]*?)\1/g, '$2')
    .replace(/\*([^*]+)\*/g, '$1').replace(/(?<![\p{L}\p{N}])_([^_]+)_(?![\p{L}\p{N}])/gu, '$1')
    .replace(/\\([\p{P}\p{S}])/gu, '$1').replace(/&amp;/g, '&').replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>').replace(/&quot;/g, '"').trim();
}

export function headings(markdown) {
  const lines = prose(markdown, false).split('\n');
  if (lines[0]?.trim() === '---') {
    const end = lines.findIndex((line, index) => index > 0 && line.trim() === '---');
    if (end > 0) for (let index = 0; index <= end; index += 1) lines[index] = '';
  }
  const found = [];
  for (let index = 0; index < lines.length; index += 1) {
    const atx = /^ {0,3}(#{1,6})[\t ]+(.+?)(?:[\t ]+#+[\t ]*)?$/.exec(lines[index]);
    if (atx) found.push({ depth: atx[1].length, title: headingText(atx[2]), line: index + 1 });
    else if (index > 0 && /^ {0,3}(?:=+|-+)\s*$/.test(lines[index]) && lines[index - 1].trim()
      && !/^\s*(?:\||---$|[>*])/.test(lines[index - 1])) {
      found.push({ depth: lines[index].trim()[0] === '=' ? 1 : 2, title: headingText(lines[index - 1]), line: index });
    }
  }
  return found;
}

export function anchors(markdown) {
  const used = new Set();
  for (const heading of headings(markdown)) {
    const base = heading.title.toLowerCase().replace(/[^\p{L}\p{M}\p{N}_\-\s]/gu, '').replace(/\s/g, '-');
    let slug = base;
    let suffix = 0;
    while (used.has(slug)) { suffix += 1; slug = `${base}-${suffix}`; }
    used.add(slug);
  }
  for (const match of prose(markdown, false).matchAll(/<(?:a|[a-z][\w-]*)\b[^>]*\b(?:id|name)\s*=\s*["']([^"']+)["'][^>]*>/gi)) used.add(match[1]);
  return used;
}

function destinationAt(value, offset) {
  let index = offset;
  while (/\s/.test(value[index] ?? '') && index < value.length) index += 1;
  if (value[index] === '<') {
    const close = value.indexOf('>', index + 1);
    return close === -1 ? null : { destination: value.slice(index + 1, close), end: close + 1 };
  }
  const start = index;
  let balance = 0;
  while (index < value.length) {
    if (value[index] === '\\') { index += 2; continue; }
    if (value[index] === '(') balance += 1;
    if (value[index] === ')') { if (balance === 0) break; balance -= 1; }
    if (/\s/.test(value[index]) && balance === 0) break;
    index += 1;
  }
  return { destination: value.slice(start, index).replace(/\\([()<>\s])/g, '$1'), end: index };
}

export function markdownLinks(markdown) {
  const value = prose(markdown);
  const result = [];
  const definitions = new Map();
  const definitionRanges = [];
  for (const match of value.matchAll(/^ {0,3}\[([^\]\n]+)\]:[\t ]*(.*)$/gm)) {
    const destination = destinationAt(match[2], 0);
    if (destination) {
      definitions.set(match[1].trim().replace(/\s+/g, ' ').toLowerCase(), destination.destination);
      definitionRanges.push([match.index, match.index + match[0].length]);
      result.push({ destination: destination.destination, line: value.slice(0, match.index).split('\n').length });
    }
  }
  for (let index = 0; index < value.length; index += 1) {
    if (value[index] !== '[' || value[index - 1] === '\\' || definitionRanges.some(([start, end]) => index >= start && index < end)) continue;
    let close = index + 1;
    let balance = 1;
    while (close < value.length && balance > 0) {
      if (value[close] === '\\') { close += 2; continue; }
      if (value[close] === '[') balance += 1;
      if (value[close] === ']') balance -= 1;
      if (balance > 0) close += 1;
    }
    if (balance !== 0) continue;
    const label = value.slice(index + 1, close);
    let destination;
    if (value[close + 1] === '(') destination = destinationAt(value, close + 2)?.destination;
    else {
      let reference = label;
      if (value[close + 1] === '[') {
        const end = value.indexOf(']', close + 2);
        if (end === -1) continue;
        reference = value.slice(close + 2, end) || label;
      }
      destination = definitions.get(reference.trim().replace(/\s+/g, ' ').toLowerCase());
    }
    if (destination !== undefined) result.push({ destination, line: value.slice(0, index).split('\n').length });
    index = close;
  }
  return result;
}

function decode(value) {
  try { return decodeURIComponent(value); } catch { throw new Error(`잘못된 URL 인코딩: ${value}`); }
}

export function resolveLink(root, source, destination) {
  if (!destination || /^[a-z][a-z\d+.-]*:/i.test(destination) || destination.startsWith('//')
    || /<[^<>]+>/.test(destination) || /^(?:SPEC|ADR|AC|WI|Q|S)-(?:번호|NN)(?:$|-)/.test(destination)) return null;
  const hash = destination.indexOf('#');
  const fragment = hash < 0 ? null : decode(destination.slice(hash + 1));
  const location = decode((hash < 0 ? destination : destination.slice(0, hash)).split('?')[0]);
  if (/<[^<>]+>/.test(location)) return null;
  const target = location ? (path.isAbsolute(location) && isInside(root, location) ? location
    : path.resolve(location.startsWith('/') ? root : path.dirname(source), location.startsWith('/') ? `.${location}` : location)) : source;
  if (!isInside(root, target)) throw new Error(`저장소 밖 내부 링크: ${destination}`);
  return { target, fragment };
}

export function checkMarkdownLinks(root, documents) {
  const errors = [];
  let count = 0;
  const anchorCache = new Map();
  for (const [file, content] of documents) {
    for (const link of markdownLinks(content)) {
      const label = `${relativeName(root, file)}:${link.line}`;
      try {
        const resolved = resolveLink(root, file, link.destination);
        if (!resolved) continue;
        count += 1;
        if (!existsSync(resolved.target)) throw new Error(`대상 없음: ${link.destination}`);
        if (!isInside(root, realpathSync(resolved.target))) throw new Error(`링크 원본이 저장소 밖: ${link.destination}`);
        if (resolved.fragment && /\.md$/i.test(resolved.target)) {
          // A symlink's links are relative to its canonical source document.
          const real = realpathSync(resolved.target);
          if (!anchorCache.has(real)) anchorCache.set(real, anchors(readFileSync(real, 'utf8')));
          if (!anchorCache.get(real).has(resolved.fragment)) throw new Error(`앵커 없음: ${link.destination}`);
        }
      } catch (error) { errors.push(`${label}: ${error.message}`); }
    }
  }
  return { errors, count };
}

function walk(root) {
  const documents = new Map();
  const links = [];
  function visit(directory) {
    for (const entry of readdirSync(directory, { withFileTypes: true })) {
      if (excluded.has(entry.name)) continue;
      const file = path.join(directory, entry.name);
      if (entry.isSymbolicLink()) links.push(file);
      else if (entry.isDirectory()) visit(file);
      else if (entry.isFile() && /\.md$/i.test(entry.name)) documents.set(file, readFileSync(file, 'utf8'));
    }
  }
  visit(root);
  return { documents, links };
}

export function checkSymlinks(root, links, requireEntryLinks = true, contract = canonicalContract) {
  const errors = [];
  for (const file of links) {
    try {
      const destination = readlinkSync(file);
      if (path.isAbsolute(destination)) throw new Error('상대 경로 symlink가 필요합니다');
      const target = path.resolve(path.dirname(file), destination);
      if (!isInside(root, target) || !isInside(root, realpathSync(file))) throw new Error('symlink 원본이 저장소 밖입니다');
    } catch (error) { errors.push(`${relativeName(root, file)}: ${error.message}`); }
  }
  if (requireEntryLinks) {
    for (const [file, destination] of Object.entries(contract.expectedLinks)) {
      const full = path.join(root, file);
      try {
        if (!lstatSync(full).isSymbolicLink() || readlinkSync(full) !== destination) throw new Error(`필수 연결은 ${destination} 상대 symlink입니다`);
      } catch (error) { errors.push(`${file}: ${error.message}`); }
    }
  }
  return errors;
}

function scalar(value) {
  const trimmed = value.trim();
  if (trimmed.startsWith('"')) return JSON.parse(trimmed);
  if (trimmed.startsWith("'")) {
    if (!trimmed.endsWith("'")) throw new Error('닫히지 않은 문자열');
    return trimmed.slice(1, -1).replace(/''/g, "'");
  }
  return trimmed;
}

function roleFrontmatter(markdown) {
  const match = /^---\r?\n([^]*?)\r?\n---(?:\r?\n|$)/.exec(markdown);
  if (!match) throw new Error('역할 Markdown frontmatter가 없습니다');
  const fields = {};
  for (const line of match[1].split(/\r?\n/)) {
    const pair = /^(name|description):\s*(.+)$/.exec(line);
    if (!pair) throw new Error('역할 frontmatter는 name/description 문자열이어야 합니다');
    if (fields[pair[1]] !== undefined) throw new Error(`중복 frontmatter: ${pair[1]}`);
    fields[pair[1]] = scalar(pair[2]);
  }
  return fields;
}

// These Codex role registrations use three string fields only, so their complete
// supported TOML subset can be checked without adding a runtime dependency.
function roleToml(content) {
  const fields = {};
  const lines = content.split(/\r?\n/);
  for (let index = 0; index < lines.length; index += 1) {
    if (!lines[index].trim() || /^\s*#/.test(lines[index])) continue;
    const pair = /^([a-z_]+)\s*=\s*(.*)$/.exec(lines[index]);
    if (!pair || !['name', 'description', 'developer_instructions'].includes(pair[1])) throw new Error('지원하지 않는 Codex 역할 등록 TOML 형식');
    if (fields[pair[1]] !== undefined) throw new Error(`중복 TOML 필드: ${pair[1]}`);
    let value = pair[2].trim();
    if (value.startsWith('"""')) {
      value = value.slice(3);
      while (!value.includes('"""') && index + 1 < lines.length) { index += 1; value += `\n${lines[index]}`; }
      const end = value.indexOf('"""');
      if (end === -1 || value.slice(end + 3).trim()) throw new Error('닫히지 않은 TOML 여러 줄 문자열');
      fields[pair[1]] = value.slice(0, end);
    } else {
      if (!value.startsWith('"') || !value.endsWith('"')) throw new Error('TOML은 문자열 값이어야 합니다');
      fields[pair[1]] = JSON.parse(value);
    }
  }
  return fields;
}

function checkedSource(root, file, { inDocs = true, regular = false } = {}) {
  const target = path.join(root, file);
  const real = realpathSync(target);
  if (!isInside(inDocs ? path.join(root, 'docs') : root, real)) throw new Error(inDocs ? '규칙 원본이 docs 밖입니다' : '실행 설정이 저장소 밖입니다');
  if (regular && !lstatSync(target).isFile()) throw new Error('원본은 실제 일반 파일이어야 합니다');
  return target;
}

function checkRoles(root, contract) {
  const errors = [];
  const { roles, roleSources } = contract;
  for (const [directory, extension] of [[roleSources.markdownDirectory, '.md'], [roleSources.codexDirectory, '.toml']]) {
    try {
      const actual = readdirSync(checkedSource(root, directory, { inDocs: extension === '.md' })).filter((name) => name.endsWith(extension)).sort();
      const expected = roles.map((role) => `${role}${extension}`).sort();
      if (!isDeepStrictEqual(actual, expected)) throw new Error('역할 파일 목록과 harness.md roles가 다릅니다');
    } catch (error) { errors.push(`${directory}: ${error.message}`); }
  }
  for (const role of roles) {
    try {
      const markdownPath = `${roleSources.markdownDirectory}/${role}.md`;
      const markdownSource = readFileSync(checkedSource(root, markdownPath, { regular: true }), 'utf8');
      const markdown = roleFrontmatter(markdownSource);
      const toml = roleToml(readFileSync(checkedSource(root, `${roleSources.codexDirectory}/${role}.toml`, { inDocs: false, regular: true }), 'utf8'));
      if (markdown.name !== role || toml.name !== role) throw new Error('name과 파일 이름이 다릅니다');
      if (!markdown.description || markdown.description !== toml.description) throw new Error('Markdown/TOML description이 다릅니다');
      if (toml.developer_instructions !== roleSources.codexInstructionTemplate.replace('{role}', role)) throw new Error('developer_instructions는 지정한 한 줄 역할 Markdown 참조여야 합니다');
      for (const source of roleSources.requiredInstructions) {
        checkedSource(root, source);
        if (!markdownSource.includes(source)) throw new Error(`역할 Markdown 시작 참조 누락: ${source}`);
      }
    } catch (error) { errors.push(`${role} 역할: ${error.message}`); }
  }
  return errors;
}

export function checkHarness(root, contract = loadHarnessContract(root)) {
  root = realpathSync(root);
  const errors = [];
  for (const file of contract.forbiddenFiles) {
    try {
      // existsSync follows symlinks, so it would miss a forbidden broken link.
      if (lstatSync(path.join(root, file), { throwIfNoEntry: false })) errors.push(`${file}: 폐기한 하네스 경로가 남아 있습니다`);
    } catch (error) { errors.push(`${file}: ${error.message}`); }
  }
  function markdownOnly(directory) {
    try {
      const full = checkedSource(root, directory);
      if (!lstatSync(full).isDirectory()) throw new Error('하네스 원본 폴더는 실제 디렉터리여야 합니다');
      for (const entry of readdirSync(full, { withFileTypes: true })) {
        const file = `${directory}/${entry.name}`;
        if (entry.isDirectory()) markdownOnly(file);
        else if (!entry.isFile() || !entry.name.endsWith('.md')) errors.push(`${file}: 하네스 원본은 Markdown 일반 파일만 허용합니다`);
      }
    } catch (error) { errors.push(`${directory}: ${error.message}`); }
  }
  for (const directory of contract.markdownOnlyDirectories) markdownOnly(directory);
  const files = new Set([...contract.requiredFiles, ...contract.roles.flatMap((role) => [
    `${contract.roleSources.markdownDirectory}/${role}.md`, `${contract.roleSources.codexDirectory}/${role}.toml`,
  ])]);
  for (const file of files) {
    try {
      const full = path.join(root, file);
      if (!existsSync(full)) throw new Error('필수 파일 없음');
      const actual = realpathSync(full);
      if (!isInside(root, actual)) throw new Error('필수 파일 원본이 저장소 밖입니다');
      if (!lstatSync(actual).isFile()) throw new Error('필수 경로는 파일이어야 합니다');
    } catch (error) { errors.push(`${file}: ${error.message}`); }
  }
  errors.push(...checkSymlinks(root, Object.keys(contract.expectedLinks).map((file) => path.join(root, file)), true, contract));
  for (const [file, expected] of Object.entries(contract.expectedSettings)) {
    try {
      const actual = JSON.parse(readFileSync(checkedSource(root, file, { inDocs: false, regular: true }), 'utf8'));
      if (!isDeepStrictEqual(actual, expected)) throw new Error('JSON 설정이 harness.md 계약과 다릅니다');
    } catch (error) { errors.push(`${file}: ${error.message}`); }
  }
  errors.push(...checkRoles(root, contract));
  return errors;
}

export function tables(markdown) {
  const lines = prose(markdown, false).split('\n');
  const titleLines = new Map(headings(markdown).map((heading) => [heading.line, heading]));
  const result = [];
  let section = '';
  let subsection = '';
  for (let index = 0; index < lines.length; index += 1) {
    const heading = titleLines.get(index + 1);
    if (heading?.depth === 2) { section = heading.title; subsection = ''; }
    if (heading?.depth === 3) subsection = heading.title;
    if (!/^\s*\|/.test(lines[index])) continue;
    const cells = (line) => line.trim().replace(/^\|/, '').replace(/\|$/, '').split(/(?<!\\)\|/).map((cell) => cell.trim());
    const header = cells(lines[index]);
    const separator = lines[index + 1] ? cells(lines[index + 1]) : [];
    if (separator.length !== header.length || !separator.every((cell) => /^:?-{3,}:?$/.test(cell))) continue;
    index += 2;
    const rows = [];
    while (index < lines.length && /^\s*\|/.test(lines[index])) {
      rows.push({ cells: cells(lines[index]), line: index + 1 });
      index += 1;
    }
    result.push({ header, rows, section, subsection });
    index -= 1;
  }
  return result;
}

const withoutPlaceholders = (value) => value.replace(/<[^<>]*>/g, '');
export const workitemIds = (value) => [...new Set(withoutPlaceholders(value).match(/\bSPEC-\d{3,}-WI-\d{2,}\b/g) ?? [])];
const unresolved = (value) => !value?.trim() || /<[^<>]*>/.test(value) || /^(?:없음|해당 없음|승인 전|기록 전|미수행|미확인|미정|미판정)$/.test(textOf(value));
const plain = (value) => textOf(withoutPlaceholders(value ?? ''));
const versionOf = (value) => /^\d+$/.test(plain(value)) && Number.isSafeInteger(Number(plain(value))) && Number(plain(value)) > 0 ? Number(plain(value)) : null;

function fieldsOf(markdown, section) {
  const table = tables(markdown).find((item) => item.section === section && item.header.join('|') === '항목|값');
  if (!table) throw new Error(`${section}의 항목/값 표가 없습니다`);
  const fields = {};
  for (const row of table.rows) {
    if (row.cells.length !== 2) throw new Error(`${section} 표의 열 수가 다릅니다`);
    const key = plain(row.cells[0]);
    if (fields[key] !== undefined) throw new Error(`${section} 중복 항목: ${key}`);
    fields[key] = row.cells[1];
  }
  return fields;
}

function requireHeadings(markdown, kind, file, errors, contract = canonicalContract) {
  const actual = new Set(headings(markdown).map((heading) => heading.title));
  for (const title of contract.requiredHeadings[kind]) if (!actual.has(title)) errors.push(`${file}: 필수 제목 없음: ${title}`);
}

export function approvalRows(markdown, version) {
  const table = tables(markdown).find((item) => item.subsection === '사람의 승인 기록');
  if (!table) return [];
  const expected = ['승인자', '날짜', '요구사항 버전', '승인 대상 범위', '실제 승인 근거'];
  if (table.header.join('|') !== expected.join('|')) return [];
  return table.rows.filter((row) => row.cells.length === 5 && versionOf(row.cells[2]) === version
    && !unresolved(row.cells[0]) && /^\d{4}-\d{2}-\d{2}/.test(plain(row.cells[1]))
    && !unresolved(row.cells[3]) && !unresolved(row.cells[4]));
}

export function inspectLifecycle(root, contract = canonicalContract) {
  const errors = [];
  const allowedApprovals = new Set(contract.approvalStates);
  const allowedWork = new Set(contract.workStates);
  const specs = new Map();
  const workitems = new Map();
  const specRoot = path.join(root, 'docs/spec');
  if (!existsSync(specRoot)) return { errors: ['docs/spec가 없습니다'], specs, workitems };
  for (const directory of readdirSync(specRoot, { withFileTypes: true })) {
    if (!directory.isDirectory() || directory.name === 'templates') continue;
    const file = path.join(specRoot, directory.name, 'spec.md');
    const folder = /^(\d{3,})-[a-z\d][a-z\d-]*$/.exec(directory.name);
    if (!folder) { errors.push(`docs/spec/${directory.name}: 기능 폴더는 NNN-kebab-name 형식이어야 합니다`); continue; }
    if (!existsSync(file)) { errors.push(`${relativeName(root, file)}: 스펙 파일 없음`); continue; }
    try {
      if (!isInside(root, realpathSync(file))) throw new Error('스펙 원본이 저장소 밖입니다');
      const content = readFileSync(file, 'utf8');
      requireHeadings(content, 'spec', relativeName(root, file), errors, contract);
      const fields = fieldsOf(content, '기본 정보');
      const id = plain(fields['스펙 ID']);
      const version = versionOf(fields['요구사항 버전']);
      const state = plain(fields['승인 상태']);
      if (id !== `SPEC-${folder[1]}`) throw new Error('스펙 ID와 기능 폴더 번호가 다릅니다');
      if (!version) throw new Error('요구사항 버전은 양의 정수입니다');
      if (!allowedApprovals.has(state)) throw new Error(`알 수 없는 승인 상태: ${state}`);
      if (specs.has(id)) throw new Error(`스펙 ID 중복: ${id}`);
      if (headings(content)[0]?.title.split(':')[0] !== id) throw new Error('스펙 문서 제목과 ID가 다릅니다');
      if (state === 'approved' && approvalRows(content, version).length === 0) throw new Error('approved 버전의 사람 승인 기록이 없습니다');
      specs.set(id, { id, version, state, fields, content, file, folder: path.dirname(file) });
      const workRoot = path.join(path.dirname(file), 'workitem');
      if (!existsSync(workRoot)) continue;
      for (const entry of readdirSync(workRoot, { withFileTypes: true })) {
        if (!entry.isFile() || !entry.name.endsWith('.md')) continue;
        const wiFile = path.join(workRoot, entry.name);
        try {
          if (!isInside(root, realpathSync(wiFile))) throw new Error('workitem 원본이 저장소 밖입니다');
          const wiContent = readFileSync(wiFile, 'utf8');
          requireHeadings(wiContent, 'workitem', relativeName(root, wiFile), errors, contract);
          const wiFields = fieldsOf(wiContent, '기본 정보');
          const scopeFields = fieldsOf(wiContent, '작업 범위와 완료 조건');
          const number = /^wi-(\d{2,})\.md$/.exec(entry.name);
          const wiId = plain(wiFields['workitem ID']);
          if (!number || wiId !== `${id}-WI-${number[1]}`) throw new Error('workitem ID와 파일 번호가 다릅니다');
          if (workitems.has(wiId)) throw new Error(`workitem ID 중복: ${wiId}`);
          if (headings(wiContent)[0]?.title.split(':')[0] !== wiId) throw new Error('workitem 문서 제목과 ID가 다릅니다');
          if (!(wiFields['상위 스펙']?.includes(id))) throw new Error('상위 스펙 ID가 다릅니다');
          const parentLink = markdownLinks(wiFields['상위 스펙']).some((link) => resolveLink(root, wiFile, link.destination)?.target === file);
          if (!parentLink) throw new Error('상위 spec.md 링크가 필요합니다');
          if (versionOf(wiFields['기준 요구사항 버전']) !== version) throw new Error('workitem의 요구사항 버전이 상위 스펙과 다릅니다');
          if (state === 'approved' && !markdownLinks(wiFields['승인 기준'] ?? '').some((link) => {
            const resolved = resolveLink(root, wiFile, link.destination);
            return resolved?.target === file && resolved.fragment === '사람의-승인-기록';
          })) throw new Error('승인 계획은 상위 스펙의 사람 승인 기록 링크가 필요합니다');
          for (const key of ['착수 선행 workitem·필요 산출물', '완료 전 통합 의존성', '연결한 기능 완료 조건']) {
            if (!(key in scopeFields)) throw new Error(`작업 범위 필수 항목 없음: ${key}`);
            if (state === 'approved' && /<[^<>]*>/.test(scopeFields[key])) throw new Error(`승인 계획의 미작성 항목: ${key}`);
          }
          workitems.set(wiId, { id: wiId, specId: id, version, file: wiFile, content: wiContent,
            fields: wiFields, scopeFields, start: workitemIds(scopeFields['착수 선행 workitem·필요 산출물']),
            integration: workitemIds(scopeFields['완료 전 통합 의존성']) });
        } catch (error) { errors.push(`${relativeName(root, wiFile)}: ${error.message}`); }
      }
    } catch (error) { errors.push(`${relativeName(root, file)}: ${error.message}`); }
  }
  for (const spec of specs.values()) {
    const owners = workitemIds(spec.fields['기능 전체 검증 담당 workitem'] ?? '');
    if (spec.state === 'approved' && owners.length !== 1) errors.push(`${spec.id}: 승인 스펙의 기능 전체 검증 담당 workitem이 필요합니다`);
    for (const owner of owners) if (!workitems.has(owner) || workitems.get(owner).specId !== spec.id) errors.push(`${spec.id}: 기능 전체 검증 담당 없음/상위 스펙 불일치: ${owner}`);
    const dependencyText = withoutPlaceholders(spec.fields['선행 스펙·workitem'] ?? '');
    for (const wiId of workitemIds(dependencyText)) if (!workitems.has(wiId)) errors.push(`${spec.id}: 없는 선행 workitem: ${wiId}`);
    for (const specId of dependencyText.match(/\bSPEC-\d{3,}\b(?!-WI-)/g) ?? []) if (!specs.has(specId)) errors.push(`${spec.id}: 없는 선행 스펙: ${specId}`);
    const acTable = tables(spec.content).find((table) => table.section === '기능 완료 조건' && table.header[0] === 'ID');
    const acOwners = new Map();
    for (const row of acTable?.rows ?? []) {
      if (unresolved(row.cells[0])) continue;
      const ac = plain(row.cells[0]);
      if (!/^AC-\d{2,}$/.test(ac) || acOwners.has(ac)) { errors.push(`${spec.id}: 잘못된/중복 AC ID: ${ac}`); continue; }
      const ownedBy = workitemIds(row.cells[4] ?? '');
      acOwners.set(ac, ownedBy);
      for (const wiId of ownedBy) {
        const wi = workitems.get(wiId);
        if (!wi || wi.specId !== spec.id) errors.push(`${spec.id}/${ac}: 담당 workitem 없음/상위 스펙 불일치: ${wiId}`);
        else if (!plain(wi.scopeFields['연결한 기능 완료 조건']).split(/[\s,·/]+/).includes(ac)) errors.push(`${spec.id}/${ac}: ${wiId}의 연결한 기능 완료 조건에 없습니다`);
      }
      if (spec.state === 'approved' && ownedBy.length === 0) errors.push(`${spec.id}/${ac}: 승인 AC의 담당 workitem이 없습니다`);
    }
    if (spec.state === 'approved' && acOwners.size === 0) errors.push(`${spec.id}: 승인 스펙의 기능 완료 조건이 없습니다`);
    for (const wi of workitems.values()) {
      if (wi.specId !== spec.id) continue;
      for (const ac of plain(wi.scopeFields['연결한 기능 완료 조건']).match(/\bAC-\d{2,}\b/g) ?? []) if (!acOwners.has(ac)) errors.push(`${wi.id}: 상위 스펙에 없는 AC: ${ac}`);
    }
  }
  for (const wi of workitems.values()) {
    for (const dependency of [...wi.start, ...wi.integration]) if (!workitems.has(dependency)) errors.push(`${wi.id}: 없는 의존 workitem: ${dependency}`);
  }
  const visiting = new Set();
  const visited = new Set();
  function visit(id, chain) {
    if (visiting.has(id)) { errors.push(`workitem 의존 순환: ${[...chain, id].join(' → ')}`); return; }
    if (visited.has(id) || !workitems.has(id)) return;
    visiting.add(id);
    const wi = workitems.get(id);
    for (const dependency of [...wi.start, ...wi.integration]) visit(dependency, [...chain, id]);
    visiting.delete(id);
    visited.add(id);
  }
  for (const id of workitems.keys()) visit(id, []);
  const todoFile = path.join(root, 'docs/spec/todo.md');
  if (!existsSync(todoFile)) errors.push('docs/spec/todo.md가 없습니다');
  else {
    const content = readFileSync(todoFile, 'utf8');
    requireHeadings(content, 'todo', 'docs/spec/todo.md', errors, contract);
    const table = tables(content).find((item) => item.section === '작업 선택 목록' && item.header.includes('스펙·버전 / workitem 링크'));
    const entries = new Set();
    if (!table) errors.push('docs/spec/todo.md: 작업 선택 목록 표가 없습니다');
    for (const row of table?.rows ?? []) {
      const fields = Object.fromEntries(table.header.map((key, index) => [key, row.cells[index] ?? '']));
      const cell = fields['스펙·버전 / workitem 링크'];
      const ids = workitemIds(cell);
      if (unresolved(cell) && ids.length === 0) continue;
      if (ids.length !== 1) { errors.push(`docs/spec/todo.md:${row.line}: 행별 workitem 하나가 필요합니다`); continue; }
      const wi = workitems.get(ids[0]);
      if (!wi) { errors.push(`docs/spec/todo.md:${row.line}: 없는 workitem: ${ids[0]}`); continue; }
      if (entries.has(wi.id)) errors.push(`docs/spec/todo.md:${row.line}: workitem 중복: ${wi.id}`);
      entries.add(wi.id);
      const version = /(?:\bv\s*|버전\s*|@)(\d+)\b/i.exec(plain(cell));
      if (!version || Number(version[1]) !== wi.version) errors.push(`docs/spec/todo.md:${row.line}: ${wi.id} 버전은 v${wi.version} 표기가 필요합니다`);
      if (!markdownLinks(cell).some((link) => resolveLink(root, todoFile, link.destination)?.target === wi.file)) errors.push(`docs/spec/todo.md:${row.line}: ${wi.id}의 개별 문서 링크가 필요합니다`);
      if (!allowedWork.has(plain(fields['상태']))) errors.push(`docs/spec/todo.md:${row.line}: 잘못된 실행 상태`);
      wi.state = plain(fields['상태']);
      for (const [key, expected] of [['착수 선행 workitem·산출물', wi.start], ['완료 전 통합 의존성', wi.integration]]) {
        const actual = workitemIds(fields[key]);
        if ([...actual].sort().join('|') !== [...expected].sort().join('|')) errors.push(`docs/spec/todo.md:${row.line}: ${wi.id} ${key}가 원본과 다릅니다`);
      }
    }
    for (const wi of workitems.values()) if (!entries.has(wi.id)) errors.push(`docs/spec/todo.md: ${wi.id} 행이 없습니다`);
  }
  return { errors, specs, workitems };
}

export function checkManifest(root) {
  root = realpathSync(root);
  const errors = [];
  let count = 0;
  try {
    const manifest = JSON.parse(read(root, 'references/manifest.json'));
    if (!Array.isArray(manifest.files) || manifest.files.length === 0) throw new Error('files에 보존 파일 목록이 필요합니다');
    const seen = new Set();
    for (const entry of manifest.files) {
      try {
        if (typeof entry.path !== 'string' || path.isAbsolute(entry.path) || !/^[a-f\d]{64}$/.test(entry.sha256)
          || !Number.isSafeInteger(entry.bytes) || entry.bytes < 0) throw new Error('잘못된 path/bytes/sha256');
        const file = path.resolve(root, entry.path);
        if (!isInside(root, file) || !isInside(root, realpathSync(file))) throw new Error('저장소 밖의 manifest 파일');
        if (seen.has(file)) throw new Error('중복 manifest 파일');
        seen.add(file);
        const bytes = readFileSync(file);
        if (bytes.length !== entry.bytes || createHash('sha256').update(bytes).digest('hex') !== entry.sha256) throw new Error('원본 bytes/SHA-256 불일치');
        count += 1;
      } catch (error) { errors.push(`references/manifest.json (${entry?.path ?? '잘못된 행'}): ${error.message}`); }
    }
  } catch (error) { errors.push(`references/manifest.json: ${error.message}`); }
  return { errors, count };
}

export function validateDocs(root) {
  root = realpathSync(root);
  const contract = loadHarnessContract(root);
  const errors = checkHarness(root, contract);
  const { documents, links } = walk(root);
  errors.push(...checkSymlinks(root, links, false, contract));
  const linked = checkMarkdownLinks(root, documents);
  errors.push(...linked.errors);
  for (const [kind, file] of Object.entries({ spec: 'docs/spec/templates/spec.md', workitem: 'docs/spec/templates/workitem.md', todo: 'docs/spec/templates/todo.md' })) {
    if (existsSync(path.join(root, file))) requireHeadings(read(root, file), kind, file, errors, contract);
  }
  const lifecycle = inspectLifecycle(root, contract);
  const manifest = checkManifest(root);
  errors.push(...lifecycle.errors, ...manifest.errors);
  return { errors, documents: documents.size, links: linked.count, symlinks: links.length,
    specs: lifecycle.specs.size, workitems: lifecycle.workitems.size, preservedFiles: manifest.count };
}
