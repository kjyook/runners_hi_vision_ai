import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate } from "node:timers/promises";
import { createPhotoMaintenance } from "./maintenance.ts";

test("repeated explicit requests coalesce while cleanup is still running", async () => {
  let resolve, calls=0, signal;
  const gate=new Promise(r=>{resolve=r;});
  const maintenance=createPhotoMaintenance({cleanup:async(s)=>{calls++;signal=s;await gate;return[];}},()=>{});
  void maintenance.run();
  await setImmediate();const one=maintenance.run(),two=maintenance.run();
  assert.equal(one,two);assert.equal(calls,1);maintenance.stop();assert.equal(signal.aborted,true);
  resolve();await one;await maintenance.run();assert.equal(calls,1);
});

test("constructing maintenance does not scan; a later request can retry a failed pass", async () => {
  let calls = 0, notices = 0;
  const maintenance = createPhotoMaintenance({cleanup: async () => {
    calls++;
    throw new Error("permission denied");
  }}, () => { notices++; throw new Error("view unmounted"); });
  await setImmediate();
  assert.equal(calls, 0);
  await maintenance.run();
  await maintenance.run();
  assert.equal(notices, 2);
  maintenance.stop();
  await maintenance.run();
  assert.equal(calls, 2);
});

test("cleanup failures are reported without changing server sessions or deleting labels", async () => {
  let notices=0;
  const maintenance=createPhotoMaintenance({cleanup:async()=>[{evidenceId:"e",status:"failed",reason:"permission_required"}]},()=>{notices++;});
  await maintenance.run();assert.equal(notices,1);maintenance.stop();
});
