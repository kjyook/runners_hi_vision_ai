import assert from "node:assert/strict";
import { test } from "node:test";
import { setImmediate } from "node:timers";
import { createBrowserCaptureLocks, CaptureLockError } from "./browser-locks.ts";

const { AbortController } = globalThis;

const tick = () => new Promise((resolve) => setImmediate(resolve));
function managerFixture({ defer = false } = {}) {
  const held = new Set();
  const requests = [];
  const callbacks = [];
  const manager = {
    request(name, options, callback) {
      requests.push({ name, options });
      return new Promise((resolve, reject) => {
        const run = () => {
          if (held.has(name)) { resolve(callback(null)); return; }
          held.add(name);
          Promise.resolve(callback({ name, mode: "exclusive" })).then(
            (value) => { held.delete(name); resolve(value); },
            (error) => { held.delete(name); reject(error); },
          );
        };
        if (defer) callbacks.push(run); else run();
      });
    },
  };
  return { manager, held, requests, callbacks };
}
const failure = (code) => (error) => error instanceof CaptureLockError && error.code === code && error.message === code;

test("exclusive same-origin lease rejects concurrent acquisition and releases idempotently", async () => {
  const fixture = managerFixture();
  const firstTab = createBrowserCaptureLocks(fixture.manager);
  const secondTab = createBrowserCaptureLocks(fixture.manager);
  const one = await firstTab.tryAcquire("photo:opaque-id");
  assert.ok(one);
  assert.equal(await secondTab.tryAcquire("photo:opaque-id"), null);
  const other = await secondTab.tryAcquire("photo:different");
  assert.ok(other);
  assert.deepEqual(fixture.requests[0], { name: "runners-high:photo:opaque-id", options: { mode: "exclusive", ifAvailable: true } });
  one.release(); one.release(); other.release();
  await tick();
  assert.equal(fixture.held.size, 0);
  const next = await secondTab.tryAcquire("photo:opaque-id");
  assert.ok(next); next.release(); await tick();
});

test("aborting after acquisition never releases a native I/O lease", async () => {
  const fixture = managerFixture();
  const lock = createBrowserCaptureLocks(fixture.manager);
  const abort = new AbortController();
  const lease = await lock.tryAcquire("folder:one", abort.signal);
  abort.abort(); await tick();
  assert.equal(await lock.tryAcquire("folder:one"), null);
  lease.release(); await tick();
  const reacquired = await lock.tryAcquire("folder:one");
  assert.ok(reacquired); reacquired.release(); await tick();
});

test("pre-aborted request never reaches the manager", async () => {
  const fixture = managerFixture();
  const abort = new AbortController(); abort.abort();
  await assert.rejects(createBrowserCaptureLocks(fixture.manager).tryAcquire("photo:one", abort.signal), failure("cancelled"));
  assert.equal(fixture.requests.length, 0);
});

test("pending request rejects promptly on abort and relinquishes a late grant", async () => {
  const fixture = managerFixture({ defer: true });
  const abort = new AbortController();
  const pending = createBrowserCaptureLocks(fixture.manager).tryAcquire("capture:student", abort.signal);
  abort.abort();
  await assert.rejects(pending, failure("cancelled"));
  fixture.callbacks[0](); await tick();
  assert.equal(fixture.held.size, 0);
});

test("native synchronous and asynchronous errors are sanitized", async () => {
  for (const manager of [
    { request() { throw new Error("private path"); } },
    { request() { return Promise.reject(new Error("private path")); } },
  ]) await assert.rejects(createBrowserCaptureLocks(manager).tryAcquire("photo:one"), failure("lock_error"));
});

test("invalid lock keys are rejected without requesting a native lock", async () => {
  const fixture = managerFixture();
  const locks = createBrowserCaptureLocks(fixture.manager);
  for (const key of [null, [], "", "x\nsecret", "x".repeat(1025)])
    await assert.rejects(locks.tryAcquire(key), failure("invalid_input"));
  assert.equal(fixture.requests.length, 0);
  const permitted = await locks.tryAcquire('-reserved-name-is-prefixed');
  assert.ok(permitted); permitted.release(); await tick();
});

test("missing Web Locks fails closed, without an in-memory substitute", async () => {
  await assert.rejects(createBrowserCaptureLocks({}).tryAcquire("photo:one"), failure("unsupported"));
});
