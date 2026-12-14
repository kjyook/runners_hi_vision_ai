/* global Headers */
import assert from "node:assert/strict";
import test from "node:test";
import {createBoundedReportSource, createEndReportSource} from "./bounded-transport.ts";
import {detail,page,query} from "./bounded-fixtures.mjs";
const {Response,AbortController,structuredClone}=globalThis;
const signal=()=>new AbortController().signal;
const json=(body,status=200,headers={"X-RHV-Directory-Version":"directory-v1"})=>new Response(JSON.stringify(body),{status,headers:{"Content-Type":"application/json",...headers}});
test("index verifies strict contract and preserves current directory proof and exact route",async()=>{let url,options;const source=createBoundedReportSource(async(u,o)=>{url=u;options=o;return json(page());});const result=await source.readIndex(query(),signal());assert.equal(result.status,"available");assert.equal(result.directoryVersion,"directory-v1");assert.equal(url,`/api/reports/${query().facilityId}/${query().serviceDate}/index?limit=50`);assert.equal(options.credentials,"same-origin");assert.equal(options.cache,"no-store");assert.equal(options.redirect,"error");});
test("detail uses exact student/report/revision URL and rejects wrong revision or facility parent",async()=>{let url;const d=detail();const source=createBoundedReportSource(async u=>{url=u;return json(d);});assert.equal((await source.readDetail(d.target,signal())).status,"available");assert.equal(url,`/api/reports/${query().facilityId}/${query().serviceDate}/students/student-a/${d.target.reportId}/revisions/1`);assert.equal((await source.readDetail({...d.target,facilityRevision:2},signal())).status,"retryable_error");assert.equal((await source.readDetail({...d.target,studentId:"student-b"},signal())).status,"retryable_error");});
test("only an exact legacy response triggers fallback; MIME/status/missing proof fail closed",async()=>{for(const [body,headers,status,expected] of [[{status:"legacy"},{},200,"legacy"],[{status:"legacy",extra:1},{},200,"retryable_error"],[{status:"legacy"},{},503,"retryable_error"],[page(),{},200,"retryable_error"],[page(),{"X-RHV-Directory-Version":"directory-v1,directory-v2"},200,"retryable_error"],[{status:"roster_unavailable"},{},200,"roster_unavailable"]]){const source=createBoundedReportSource(async()=>json(body,status,headers));assert.equal((await source.readIndex(query(),signal())).status,expected);}const html=createBoundedReportSource(async()=>new Response("html",{headers:{"Content-Type":"text/html"}}));assert.equal((await html.readIndex(query(),signal())).status,"retryable_error");});
test("page rejects out-of-order cursor, duplicates, wrong facility, over-limit items and inconsistent continuation",async()=>{for(const change of [p=>p.items.push(p.items[0]),p=>p.header.period.facilityId="other",p=>p.nextCursor="other",p=>p.items[0].displayName="\u0000name"]){const p=page();change(p);const source=createBoundedReportSource(async()=>json(p));assert.equal((await source.readIndex(query(),signal())).status,"retryable_error");}
 const d=detail();const p=page(["student-a","student-b"]);const source=createBoundedReportSource(async()=>json(p));assert.equal((await source.readIndex({...query(),limit:1},signal())).status,"retryable_error");assert.equal((await source.readIndex({...query(),facilityRevision:d.target.facilityRevision,afterStudentId:"student-a"},signal())).status,"retryable_error");});
test("request bounds and byte stream are checked; forbidden doesn't need a JSON body",async()=>{let calls=0;const source=createBoundedReportSource(async()=>{calls++;return json(page());});for(const t of [{...query(),afterStudentId:"s"},{...query(),limit:101},{...query(),facilityRevision:0},{...query(),serviceDate:"2026-02-30"}])assert.equal((await source.readIndex(t,signal())).status,"invalid_request");assert.equal(calls,0);
 for(const response of [new Response("{}",{headers:{"Content-Type":"application/json","Content-Length":"9000000"}}),json({status:"available"}),new Response("bad",{status:403})]){const r=await createBoundedReportSource(async()=>response).readIndex(query(),signal());assert.equal(r.status,response.status===403?"forbidden":"retryable_error");}});
test("tampered immutable source hash is rejected on the detail boundary",async()=>{const d=structuredClone(detail());d.document.sourceManifest.manifestHash="0".repeat(64);const source=createBoundedReportSource(async()=>json(d));assert.equal((await source.readDetail(d.target,signal())).status,"retryable_error");});

test("both report detail readers opt in to the timeline and accept the previous response shape", async () => {
  const archived = detail();
  const { period, publishedAt } = archived.header;
  const ended = { ...archived, header: { period, publishedAt, publicationKind: "student_end", publicationState: "limited" },
    revisions: [{ revision: archived.target.revision, publishedAt }] };
  for (const [read, report] of [
    [createBoundedReportSource, archived],
    [createEndReportSource, ended],
  ]) {
    const client = read(async (_url, options) => {
      const headers = new Headers(options.headers);
      assert.equal(headers.get("X-RHV-Report-View"), "day-timeline-v1");
      assert.equal(headers.get("X-RHV-Report-Observations"), "1");
      return json(report);
    });
    const result = await (client.readDetail ?? client.detail)(archived.target, signal());
    assert.equal(result.status, "available");
  }
});

test("error responses retain authentic directory proof so a revoked keyset can recover",async()=>{const source=createBoundedReportSource(async()=>json({status:"invalid_request"},400,{"X-RHV-Directory-Version":"directory-v2"}));const result=await source.readIndex({...query(),facilityRevision:1,afterStudentId:"student-a"},signal());assert.equal(result.status,"invalid_request");assert.equal(result.directoryVersion,"directory-v2");});

test("an expired timeline keeps the exact report available without exposing timeline data", async () => {
  const published = detail();
  const expired = {
    ...published,
    document: { ...published.document, timeline: null, timelineStatus: "expired" },
  };
  const source = createBoundedReportSource(async () => json(expired));
  const result = await source.readDetail(expired.target, signal());
  assert.equal(result.status, "available");
  assert.deepEqual(result.detail.target, published.target);
  assert.deepEqual(result.detail.document.content, published.document.content);
  assert.equal(result.detail.document.timelineStatus, "expired");
  assert.equal(result.detail.document.timeline, null);

  const invalid = { ...expired, document: { ...expired.document, timeline: published.document.timeline } };
  const invalidSource = createBoundedReportSource(async () => json(invalid));
  assert.equal((await invalidSource.readDetail(invalid.target, signal())).status, "retryable_error");
});

test("student END report lists processing separately and binds published revisions to the requested student", async () => {
  const former = detail();
  const publishedAt = former.header.publishedAt;
  const index = {schemaVersion: 1, status: "available", nextStudentId: null, items: [
    {studentId: "student-a", displayName: "학생 A", endedAt: publishedAt, status: "limited",
      reportId: former.target.reportId, revision: 1, findingReasons: []},
    {studentId: "student-b", displayName: "학생 B", endedAt: publishedAt, status: "processing",
      reportId: null, revision: null, findingReasons: []},
  ]};
  const published = {...former, header: {period: former.header.period, publicationKind: "student_end",
    publicationState: "limited", publishedAt}, revisions: [{revision: 1, publishedAt}]};
  const fetch = createEndReportSource(async url => json(url.endsWith("/end-reports") ? index : published));
  const result = await fetch.index(query(), null, signal());
  assert.deepEqual(result.value.items, index.items);
  assert.equal((await fetch.detail(former.target, signal())).status, "available");
  assert.equal((await fetch.detail({...former.target, studentId: "student-b"}, signal())).status, "retryable_error");
  assert.equal((await fetch.detail({...former.target, revision: 2}, signal())).status, "retryable_error");
  const historical = createEndReportSource(async () => json({status: "not_found", reason: "end_report_disabled"}, 404));
  assert.deepEqual(await historical.index(query(), null, signal()), {status: "not_found", reason: "end_report_disabled"});
});
