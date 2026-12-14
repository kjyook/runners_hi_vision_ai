import assert from "node:assert/strict";
import test from "node:test";
const {structuredClone}=globalThis;
import { validateIntervalEvidenceSelection,validateIntervalEvidencePermit,validateIntervalEvidenceAck,validateIntervalEvidenceResult,validateIntervalEvidenceCommand } from "../dist/index.js";
const source={intervalId:"interval",revision:1,batchId:"batch",contentHash:"a".repeat(64)};
const scope={facilityId:"f",studentId:"s",deviceId:"d"};
const permit={schemaVersion:1,permitId:"permit",fence:1,source,...scope,captureId:"c",evidenceId:"e",contentHash:"b".repeat(64),capturedAt:"2026-11-18T01:00:00.000Z",mimeType:"image/jpeg",byteSize:5,reason:"phone_interaction_observed",episodeKey:"f/s/session/stream/plan/phone_interaction_observed/0",requestedAt:"2026-11-18T01:01:00.000Z",expiresAt:"2026-11-18T01:03:00.000Z"};
const ack={permitId:"permit",assetId:"asset",evidenceId:"e",contentHash:permit.contentHash,storedAt:permit.requestedAt,serverExpiresAt:"2026-11-25T01:01:00.000Z"};
test("strict sparse selection separates source hash, photo hash, fixed fence TTL and independent storage ACK",()=>{
 assert.equal(validateIntervalEvidenceSelection({schemaVersion:1,scope,source,evidenceId:"e"}).ok,true);
 assert.equal(validateIntervalEvidencePermit(permit).ok,true);assert.equal(validateIntervalEvidenceAck(ack).ok,true);
 assert.equal(validateIntervalEvidenceCommand({schemaVersion:1,scope,permitId:"permit",fence:1}).ok,true);
 for(const result of [{status:"permitted",permit},{status:"stored",ack},{status:"released"},{status:"unavailable",reason:"quota_full"}])assert.equal(validateIntervalEvidenceResult(result).ok,true);
 assert.equal(validateIntervalEvidencePermit({...permit,rawCaptures:[]}).ok,false);assert.equal(validateIntervalEvidencePermit({...permit,fence:0}).ok,false);
 assert.equal(validateIntervalEvidencePermit({...permit,expiresAt:"2026-11-18T01:03:00.001Z"}).ok,false);
 assert.equal(validateIntervalEvidenceAck({...ack,serverExpiresAt:"2026-11-25T01:01:00.001Z"}).ok,false);
 assert.equal(validateIntervalEvidenceResult({status:"accepted",receipt:ack}).ok,false);
});
test("getters, prototypes, hidden fields, symbols and mutation cannot become accepted selection",()=>{
 const v=structuredClone(permit),result=validateIntervalEvidencePermit(v);assert.equal(result.ok,true);v.source.contentHash="c".repeat(64);assert.equal(result.value.source.contentHash,source.contentHash);assert.equal(Object.isFrozen(result.value),true);
 const hidden=structuredClone(permit);Object.defineProperty(hidden,"hidden",{value:true});assert.equal(validateIntervalEvidencePermit(hidden).ok,false);
 const symbolic=structuredClone(permit);symbolic[Symbol("x")]=1;assert.equal(validateIntervalEvidencePermit(symbolic).ok,false);
 const getter=structuredClone(permit);let reads=0;Object.defineProperty(getter,"source",{enumerable:true,get(){reads++;return source;}});assert.equal(validateIntervalEvidencePermit(getter).ok,false);assert.equal(reads,0);
 const inherited=Object.assign(Object.create({extra:true}),permit);assert.equal(validateIntervalEvidencePermit(inherited).ok,false);
});
