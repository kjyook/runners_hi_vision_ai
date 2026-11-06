import { spawnSync } from 'node:child_process';
import { readdirSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

export const repositoryRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

export function runSteps(steps, { cwd = repositoryRoot, spawn = spawnSync, log = console.log } = {}) {
  for (const [command, args] of steps) {
    log(`실행: ${command === process.execPath ? 'node' : command} ${args.join(' ')}`);
    const result = spawn(command, args, { cwd, stdio: 'inherit', shell: false });
    if (result.error || result.signal || result.status !== 0) {
      log(`실패: ${result.error?.message ?? result.signal ?? `exit ${result.status ?? 'unknown'}`}`);
      return Number.isInteger(result.status) && result.status > 0 ? result.status : 1;
    }
  }
  return 0;
}

export function runCheck(options = {}) {
  const cwd = options.cwd ?? repositoryRoot;
  const tests = readdirSync(path.join(cwd, 'scripts')).filter((file) => file.endsWith('.test.mjs')).sort();
  const pnpm = process.platform === 'win32' ? 'pnpm.cmd' : 'pnpm';
  const steps = [[process.execPath, ['scripts/check-docs.mjs']]];
  if (tests.length) steps.push([process.execPath, ['--test', ...tests.map((file) => `scripts/${file}`)]]);
  for (const task of ['lint', 'typecheck', 'test', 'build']) steps.push([pnpm, ['exec', 'turbo', 'run', task]]);
  steps.push([process.execPath, ['scripts/service/backend.mjs', 'check']]);
  // Tooling can rewrite entry files during lint/build. Validate the resulting
  // documents and links as well as their state before the workspace commands.
  steps.push([process.execPath, ['scripts/check-docs.mjs']]);
  return runSteps(steps, { ...options, cwd });
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) process.exitCode = runCheck();
