import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { validateDocs } from './docs-lib.mjs';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
try {
  const result = validateDocs(root);
  if (result.errors.length) {
    for (const error of result.errors) console.error(`FAIL ${error}`);
    console.error(`문서 검사 실패: ${result.errors.length}건`);
    process.exitCode = 1;
  } else {
    console.log(`문서 검사 통과: Markdown ${result.documents}, 내부 링크 ${result.links}, symlink ${result.symlinks}, `
      + `스펙 ${result.specs}, workitem ${result.workitems}, 보존 파일 ${result.preservedFiles}`);
  }
} catch (error) {
  console.error(`문서 검사 실행 실패: ${error.message}`);
  process.exitCode = 1;
}
