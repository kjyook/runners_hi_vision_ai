import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const mode = process.argv[2];
if (!['dev', 'check'].includes(mode)) {
  console.error('Usage: node scripts/service/backend.mjs dev|check');
  process.exitCode = 2;
} else {
  // Run from the Java project, regardless of the caller's working directory.
  // No process environment, database credentials or form input is printed.
  const result = spawnSync('./gradlew', mode === 'dev' ? ['bootRun'] : ['check', 'bootJar'], {
    cwd: fileURLToPath(new URL('../../backend/', import.meta.url)), stdio: 'inherit', shell: false,
  });
  if (result.error) console.error('Java service could not start. Check Java 21, Gradle wrapper access and Docker.');
  process.exitCode = Number.isInteger(result.status) ? result.status : 1;
}
