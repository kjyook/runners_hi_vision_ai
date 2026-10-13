import { spawn } from "node:child_process";
import { once } from "node:events";
import { fileURLToPath } from "node:url";

const compiler = fileURLToPath(import.meta.resolve("typescript/bin/tsc"));
const children = new Set();
let stopping = false;
let exitCode = 0;

function stop(code) {
  if (stopping) return;
  stopping = true;
  exitCode = code;

  for (const child of children) {
    try {
      if (process.platform !== "win32") {
        process.kill(-child.pid, "SIGTERM");
      } else {
        child.kill("SIGTERM");
      }
    } catch (error) {
      if (error.code !== "ESRCH") console.error(error);
    }
  }

  if (children.size === 0) process.exit(exitCode);
}

function launch(command, args) {
  const child = spawn(command, args, {
    stdio: "inherit",
    detached: process.platform !== "win32",
  });
  children.add(child);
  child.once("error", (error) => {
    console.error("개발 프로세스를 시작하지 못했습니다.", error.message);
    children.delete(child);
    stop(1);
  });
  child.once("exit", () => {
    children.delete(child);
    if (stopping && children.size === 0) process.exit(exitCode);
  });

  return child;
}

function watch(command, args) {
  const child = launch(command, args);
  child.once("exit", (code) => {
    if (!stopping) stop(code ?? 1);
  });
}

process.once("SIGINT", () => stop(130));
process.once("SIGTERM", () => stop(143));

const build = launch(process.execPath, [compiler, "-p", "tsconfig.json"]);
const [buildCode] = await once(build, "exit");

if (buildCode !== 0) stop(buildCode ?? 1);

if (!stopping) {
  watch(process.execPath, [compiler, "-p", "tsconfig.json", "--watch", "--preserveWatchOutput"]);
  watch(process.execPath, ["--env-file-if-exists=.env", "--watch", "dist/main.js"]);
}
