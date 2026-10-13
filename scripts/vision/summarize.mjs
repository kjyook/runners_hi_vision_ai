import { open, mkdir } from "node:fs/promises";
import { resolve, dirname } from "node:path";
import { summarizeVisionExperiment, renderVisionEvaluationMarkdown, EvaluationInputError } from "../../frontend/lib/vision/evaluation.ts";

const usage = "사용법: node --experimental-transform-types scripts/vision/summarize.mjs INPUT.json [--format json|markdown] [--output PATH]";
async function main() {
  const args = globalThis.process.argv.slice(2);
  if (args.length === 1 && args[0] === "--help") { globalThis.process.stdout.write(usage + "\n"); return; }
  let input = null; let output = null; let format = "json";
  for (let index = 0; index < args.length; index++) {
    const arg = args[index];
    if (arg === "--format" || arg === "--output") {
      const value = args[++index];
      if (!value || value.startsWith("--")) throw new Error("argument_value_missing");
      if (arg === "--format") { if (!["json", "markdown"].includes(value)) throw new Error("invalid_format"); format = value; }
      else { if (output !== null) throw new Error("duplicate_output_argument"); output = value; }
    } else if (arg.startsWith("--") || input !== null) throw new Error("invalid_argument");
    else input = arg;
  }
  if (input === null) throw new Error("input_required");
  const inputPath = resolve(input);
  const outputPath = output === null ? null : resolve(output);
  if (inputPath === outputPath) throw new Error("input_output_must_differ");
  let inputFile;
  try { inputFile = await open(inputPath, "r"); }
  catch (error) { throw new Error("input_read_failed", { cause: error }); }
  try {
    let experiment;
    try { experiment = JSON.parse(await inputFile.readFile("utf8")); }
    catch (error) { throw new Error(error instanceof SyntaxError ? "invalid_json" : "input_read_failed", { cause: error }); }
    const summary = summarizeVisionExperiment(experiment);
    const rendered = format === "markdown" ? renderVisionEvaluationMarkdown(summary) : JSON.stringify(summary, null, 2) + "\n";
    if (outputPath === null) { globalThis.process.stdout.write(rendered); return; }
    await mkdir(dirname(outputPath), { recursive: true });
    // Opening without truncation lets physical identity be checked first. The
    // same handles are then used for writing, so replacing a path cannot turn
    // an earlier string/realpath check into a write through an input alias.
    const outputFile = await open(outputPath, "a");
    try {
      const inputIdentity = await inputFile.stat({ bigint: true });
      const outputIdentity = await outputFile.stat({ bigint: true });
      if (inputIdentity.dev === outputIdentity.dev && inputIdentity.ino === outputIdentity.ino) throw new Error("input_output_must_differ");
      await outputFile.truncate(0);
      await outputFile.writeFile(rendered, "utf8");
    } finally { await outputFile.close(); }
  } finally { await inputFile.close(); }
}
try { await main(); }
catch (error) {
  const reason = error instanceof EvaluationInputError ? error.code : error instanceof Error && /^[a-z_]+$/.test(error.message) ? error.message : "summary_failed";
  globalThis.process.stderr.write(`Vision 집계 실패: ${reason}\n${usage}\n`);
  globalThis.process.exitCode = 1;
}
