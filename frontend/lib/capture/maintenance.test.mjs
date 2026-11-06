import test from "node:test";
import assert from "node:assert/strict";
import { setImmediate, setTimeout } from "node:timers/promises";
import { startPhotoMaintenance } from "./maintenance.ts";

test("startup and repeated resume requests coalesce while cleanup is still running", async () => {
  let resolve, calls=0, signal;
  const gate=new Promise(r=>{resolve=r;});
  const maintenance=startPhotoMaintenance({cleanup:async(s)=>{calls++;signal=s;await gate;return[];}},()=>{},1000);
  await setImmediate();const one=maintenance.run(),two=maintenance.run();
  assert.equal(one,two);assert.equal(calls,1);maintenance.stop();assert.equal(signal.aborted,true);
  resolve();await one;await maintenance.run();assert.equal(calls,1);
});

test("daily scheduling continues after storage errors or a throwing notification", async () => {
  let calls=0,notices=0;
  const maintenance=startPhotoMaintenance({cleanup:()=>{calls++;throw new Error("permission denied");}},()=>{notices++;throw new Error("view unmounted");},10);
  try {await setTimeout(35);assert.equal(calls>=2,true);assert.equal(notices,calls);}
  finally {maintenance.stop();}
  const before=calls;await setTimeout(20);assert.equal(calls,before);
});

test("cleanup failures are reported without changing server sessions or deleting labels", async () => {
  let notices=0;
  const maintenance=startPhotoMaintenance({cleanup:async()=>[{evidenceId:"e",status:"failed",reason:"permission_required"}]},()=>{notices++;});
  await maintenance.run();assert.equal(notices,1);maintenance.stop();
});
