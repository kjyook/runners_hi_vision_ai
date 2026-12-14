import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawnSync } from "node:child_process";
import { createRequire } from "node:module";
import { fileURLToPath, URL } from "node:url";

// Actual immutable TypeScript source is compiled in an isolated evidence directory. No source or
// assertion is changed. Copied tests call wrappers that independently evaluate JSON-normalized
// arguments with the same actual oracle; unsupported non-JSON calls are not corpus inputs.
const options = Object.fromEntries(process.argv.slice(2).reduce((out, item, index, all) => {
  if (item.startsWith("--")) out.push([item.slice(2), all[index + 1]]);
  return out;
}, []));
if (!options["legacy-root"] || !options["evidence-dir"]) throw Error("Required --legacy-root and --evidence-dir");
const legacy = path.resolve(options["legacy-root"]), evidence = path.resolve(options["evidence-dir"]);
const build = path.join(evidence, `golden-build-${crypto.randomUUID()}`);
fs.mkdirSync(build, { recursive: true });
const expected = {
 "backend/src/aggregation/aggregate.ts":"6e87000b0db2ebc09934811cb4b10eb255022f8393c4f2a6753e89f3857c0366",
 "backend/src/aggregation/episodes.ts":"5de0521b39fca6ad5a0b4f0960f0ad1de1d8f4114638280a81e552716213ae4d",
 "backend/src/aggregation/metrics.ts":"609896d7fccea155c664a9254f4e28a258f37e4188f60e00186862f255a8374a",
 "backend/src/aggregation/preparation.ts":"ef31cf501ce0b54120280b116bf2fe0170f976adb914dc140097568482af87dd",
 "backend/src/aggregation/types.ts":"d9dfdef9a58813ed9fd8688e082bed495dd9b17e72e3095c2827355fbd1c6d6d",
 "backend/src/aggregation/validation.ts":"fbbc50d694f00657b5c95dce9fee766e0ac8b884512f7e4814c0ccde29d84083",
};
// Test hashes come from the preserved v6 manifest, supplied through the original immutable file.
const manifest = JSON.parse(fs.readFileSync(path.resolve(legacy, "../../study-aggregation-2026-11-03/source-v6.json"), "utf8"));
const sources = {};
for (const [name, hash] of Object.entries(manifest.files)) {
  const actual = crypto.createHash("sha256").update(fs.readFileSync(path.join(legacy, name))).digest("hex");
  if (actual !== hash) throw Error(`Legacy source changed: ${name}`);
  sources[name] = actual;
}
for (const [name, hash] of Object.entries(expected).filter(([name]) => name.includes("/src/"))) if (sources[name] !== hash) throw Error(`Unexpected baseline: ${name}`);
const tsc = path.join(legacy, "node_modules/typescript/bin/tsc");
function run(label, args, cwd = legacy, env = {}) {
  const result = spawnSync(process.execPath, args, { cwd, env: { ...process.env, ...env }, encoding: "utf8", maxBuffer: 32 * 1024 * 1024 });
  fs.writeFileSync(path.join(evidence, `${label}.log`), `${result.stdout ?? ""}${result.stderr ?? ""}`);
  if (result.error || result.status !== 0) throw Error(`Oracle command failed: ${label}`);
  return result.stdout;
}
run("golden-contracts-tsc", [tsc, "-p", path.join(legacy,"packages/contracts/tsconfig.json"), "--outDir", path.join(build,"contracts"), "--declaration", "false", "--declarationMap", "false", "--sourceMap", "false"]);
run("golden-backend-tsc", [tsc, "-p", path.join(legacy,"backend/tsconfig.json"), "--outDir", path.join(build,"backend"), "--declaration", "false", "--sourceMap", "false"]);
fs.writeFileSync(path.join(build,"contracts/package.json"), JSON.stringify({name:"@runners-high/contracts",main:"index.js",type:"commonjs"}));
fs.mkdirSync(path.join(build,"node_modules/@runners-high"), {recursive:true});
fs.symlinkSync(path.join(build,"contracts"),path.join(build,"node_modules/@runners-high/contracts"),"dir");
fs.mkdirSync(path.join(build,"test/support"),{recursive:true});fs.mkdirSync(path.join(build,"wrappers"),{recursive:true});
fs.copyFileSync(path.join(legacy,"backend/test/support/aggregation-fixtures.mjs"),path.join(build,"test/support/aggregation-fixtures.mjs"));
const lines=path.join(build,"cases.jsonl");
const instrumentation = `import fs from "node:fs";
const clone=v=>JSON.parse(JSON.stringify(v));
export function wrap(kind,fn){return (...args)=>{const invoke=()=>{try{return {expected:clone(fn(...clone(args)))}}catch(error){return {throws:{name:error.name,message:error.message}}}};let captured;try{clone(args);captured=invoke()}catch{};try{const value=fn(...args);if(captured)fs.appendFileSync(${JSON.stringify(lines)},JSON.stringify({kind,args:clone(args),...captured})+"\\n");return value}catch(error){if(captured)fs.appendFileSync(${JSON.stringify(lines)},JSON.stringify({kind,args:clone(args),...captured})+"\\n");throw error}};}
`;
fs.writeFileSync(path.join(build,"wrappers/instrument.mjs"),instrumentation);
const specs={preparation:{prepareStudent:"prepare",canonical:"canonical",manifestHash:"manifest"},validation:{validateAggregationInput:"validate",isAggregationPolicy:"policy"},episodes:{analyzeEpisodes:"episodes"},metrics:{aggregateStudentMetrics:"metrics"},aggregate:{aggregateFacility:"aggregate"}};
for(const [module,exports]of Object.entries(specs))fs.writeFileSync(path.join(build,`wrappers/${module}.mjs`),`import api from ${JSON.stringify(path.join(build,`backend/aggregation/${module}.js`))};
import {wrap} from "./instrument.mjs";
${Object.entries(exports).map(([name,kind])=>`export const ${name}=wrap(${JSON.stringify(kind)},api.${name});`).join("\n")}
`);
const testNames=["aggregation-preparation.test.mjs","aggregation-episodes.test.mjs","aggregation-metrics.test.mjs"];
let passed=0;
for(const name of testNames){
 let text=fs.readFileSync(path.join(legacy,"backend/test",name),"utf8");
 text=text.replaceAll(/\.\.\/dist\/aggregation\/([a-z]+)\.js/g,"../wrappers/$1.mjs");
 fs.writeFileSync(path.join(build,"test",name),text);
 const output=run(`golden-${name}`, ["--test",path.join(build,"test",name)],build);
 const match=output.match(/# pass (\d+)/)||output.match(/ℹ pass (\d+)/);if(!match)throw Error("Missing actual test result");passed+=Number(match[1]);
}
if(passed!==98)throw Error(`Expected actual original 98 tests, observed ${passed}`);
const captured=fs.readFileSync(lines,"utf8").trim().split("\n").filter(Boolean).map(line=>JSON.parse(line));
const unique=new Map();
for(const row of captured)unique.set(JSON.stringify(row),row);
const cases=[...unique.values()];
const require=createRequire(import.meta.url), upstream=require(path.join(build,"contracts/index.js"));
const add=(kind,args,fn)=>{const actual=JSON.parse(JSON.stringify(args));try{cases.push({kind,args:actual,expected:JSON.parse(JSON.stringify(fn(...actual)))})}catch(error){cases.push({kind,args:actual,throws:{name:error.name,message:error.message}})}};
for(const row of [...cases]){
 if(["aggregate","validate"].includes(row.kind)&&row.args[0]&&typeof row.args[0]==="object"){
  const input=row.args[0];if(input.period){add("period",[input.period],upstream.validateStudyPeriod);if(Array.isArray(input.rosterPages))add("roster",[input.rosterPages,input.period],upstream.createRosterSnapshot);}
  if(input.sessions&&Array.isArray(input.sessions.events))for(const id of [...new Set(input.sessions.events.map(event=>event.sessionId))])add("replay",[input.sessions.events,{sessionId:id,dataCutoff:input.dataCutoff}],upstream.replayStudySession);
 }
 if(row.kind==="metrics"&&row.expected?.focus)add("focus",[row.expected.focus],upstream.validateFocusSummary);
}
const deduped=[...new Map(cases.map(row=>[JSON.stringify(row),row])).values()].map((row,index)=>({name:`${row.kind}-${index+1}`,...row}));
const dependencies={};
for(const filename of fs.readdirSync(path.join(legacy,"packages/contracts/src/service")).filter(name=>name.endsWith(".ts"))){const relative=`packages/contracts/src/service/${filename}`;dependencies[relative]=crypto.createHash("sha256").update(fs.readFileSync(path.join(legacy,relative))).digest("hex");}
dependencies["backend/src/observations/intake.ts"]=crypto.createHash("sha256").update(fs.readFileSync(path.join(legacy,"backend/src/observations/intake.ts"))).digest("hex");
const corpus={schemaVersion:1,oracle:"actual preserved TypeScript v6 plus original contract functions; JSON-normalized inputs",originalTestsPassed:passed,capturedCalls:captured.length,sourceSha256:sources,dependencySha256:dependencies,cases:deduped};
const output=options.output?path.resolve(options.output):fileURLToPath(new URL("../../backend/src/test/resources/aggregation-golden.json",import.meta.url));
fs.mkdirSync(path.dirname(output),{recursive:true});fs.writeFileSync(output,JSON.stringify(corpus,null,2)+"\n");
const counts=Object.fromEntries([...new Set(deduped.map(row=>row.kind))].map(kind=>[kind,deduped.filter(row=>row.kind===kind).length]));
console.log(JSON.stringify({cases:deduped.length,counts,originalTestsPassed:passed,capturedCalls:captured.length,sha256:crypto.createHash("sha256").update(fs.readFileSync(output)).digest("hex")}));
