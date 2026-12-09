import { useLayoutEffect, useMemo, useState, useSyncExternalStore } from "react";
import type { ReactNode } from "react";
import type { BoundedReportCounts, BoundedReportDetail, BoundedReportTarget } from "@runners-high/contracts";
import { TeacherDailyReport } from "./TeacherDailyReport.tsx";
import { BoundedReportController } from "./bounded-controller.ts";
import type { BoundedPageQuery, BoundedReportSource } from "./bounded-transport.ts";
import type { ConfirmationAssignment } from "./confirmation-access.ts";
import type { DayReport, TeacherReportSource, ReadFailure } from "./contract.ts";
import { BoundedReportContent, ReportAt } from "./BoundedReportContent.tsx";
import { LocalPhotoReferences } from "./LocalPhotoReferences.tsx";
import { reportLocalPhotoReferences } from "./local-photo-references.ts";
import "./teacher-report.css";
export type BoundedEvidenceRenderer=(target:BoundedReportTarget,document:BoundedReportDetail["document"],deny:()=>void)=>ReactNode;
interface Props {
  source:BoundedReportSource;legacySource:TeacherReportSource;facilities:readonly {id:string;label:string}[];
  initialServiceDate:string;generation:string;accountId:string;createAssignmentCheck:(facilityId:string)=>ConfirmationAssignment;
  confirmationScope:(facilityId:string)=>DayReport["scope"];renderEvidence?:BoundedEvidenceRenderer;
}
const failures:Record<ReadFailure,string>={forbidden:"이 발행본을 열거나 확인할 권한이 없습니다.",not_found:"해당 발행본을 찾을 수 없습니다.",roster_unavailable:"명부를 확인할 수 없어 아직 보고를 발행하지 못했습니다.",retryable_error:"보고를 불러오지 못했습니다. 다시 조회해 주세요.",invalid_request:"학습관과 운영일을 확인해 주세요."};
const reasons={absence_observed:"자리비움 관찰",phone_interaction_observed:"휴대전화 상호작용",desk_resting_observed:"엎드린 모습"};
const sourceText={"raw-observations-v1":"원관찰 자료","interval-v1":"15분 구간 자료","no-data-v1":"관찰 자료 없음","mixed-unsupported-v1":"입력 자료 연결 미확인"};
function Counts({counts}:{counts:BoundedReportCounts}){return <><dl className="teacher-report-counts"><div><dt>명부</dt><dd>{counts.rosterStudents}명</dd></div><div><dt>관리 사유</dt><dd>{counts.managementStudents}명</dd></div><div><dt>자료 부족</dt><dd>{counts.limitedStudents}명</dd></div><div><dt>관찰 없음</dt><dd>{counts.noDataStudents}명</dd></div><div><dt>처리 실패</dt><dd>{counts.processingFailedStudents}명</dd></div></dl>
  <ul>{Object.entries(counts.byReason).map(([reason,count])=><li key={reason}>{reasons[reason as keyof typeof reasons]} {count}명</li>)}</ul></>;}
function ReportHost({props,target,navigate}:{props:Props;target:BoundedPageQuery;navigate:(query:BoundedPageQuery)=>void}) {
  const assignment=useMemo(()=>props.createAssignmentCheck(target.facilityId),[props.createAssignmentCheck,target.facilityId]);
  const scope=props.confirmationScope(target.facilityId);
  const controller=useMemo(()=>new BoundedReportController(props.source,props.legacySource,assignment,props.accountId,scope),[props.source,props.legacySource,assignment,props.accountId,scope]);
  const state=useSyncExternalStore(controller.subscribe,controller.snapshot,controller.snapshot);
  useLayoutEffect(()=>{void controller.openDay(target);return controller.reset;},[controller,target]);
  useLayoutEffect(()=>{const check=()=>void controller.revalidate();const timer=window.setInterval(check,5000);window.addEventListener("focus",check);return()=>{window.clearInterval(timer);window.removeEventListener("focus",check);};},[controller]);
  if(state.mode==="legacy")return <TeacherDailyReport key={JSON.stringify([props.generation,target])} source={props.legacySource}
    facilities={props.facilities.filter(f=>f.id===target.facilityId)} initialServiceDate={target.serviceDate} initialRevision={target.facilityRevision} initialFacilityReportId={target.facilityReportId}
    access={{generation:props.generation,canRead:true}} createAssignmentCheck={props.createAssignmentCheck} revalidateAccess embedded
    onOpenDay={query=>navigate({facilityId:query.facilityId,serviceDate:query.serviceDate,facilityRevision:query.revision,facilityReportId:query.facilityReportId})}/>;
  const page=state.page,detail=state.detail;
  return <>{state.notice==="scope_changed"&&<p role="status">현재 권한이나 명부가 변경되어 이전 목록·상세를 정리했습니다. 현재 권한으로 첫 학생 목록을 다시 조회합니다.</p>}
    {page.status==="idle"||page.status==="loading"?<p role="status">발행 보고를 불러오는 중입니다.</p>:page.status!=="ready"?<p role="alert">{failures[page.status]}</p>:<div className="teacher-report-layout">
      <section aria-label="학습관 보고"><h3>{props.facilities.find(f=>f.id===target.facilityId)?.label??target.facilityId} · {page.value.document.header.period.serviceDate}</h3>
        <p>{{first:"최초 발행",delayed_first:"지연 최초 발행",supplement:"보완 발행"}[page.value.document.header.publicationKind]} · 학습관 발행본 {page.value.document.header.facilityRevision} · 현재 허용된 학생 범위</p>
        <p>운영 범위 <ReportAt at={page.value.document.header.period.start}/> ~ <ReportAt at={page.value.document.header.period.end}/></p>
        <p>발행 <ReportAt at={page.value.document.header.publishedAt}/> · 수신 자료 cutoff <ReportAt at={page.value.document.header.dataCutoff}/></p>
        <Counts counts={page.value.document.counts}/>
        <button type="button" onClick={()=>navigate({facilityId:target.facilityId,serviceDate:target.serviceDate})}>최신 발행본 조회</button>
        {page.value.document.header.supersedes&&<button type="button" onClick={()=>{const previous=page.value.document.header.supersedes;if(previous)navigate({facilityId:target.facilityId,serviceDate:target.serviceDate,facilityRevision:previous.revision,facilityReportId:previous.facilityReportId});}}>이전 학습관 발행본 보기</button>}
        <h4>학생 목록</h4>{page.value.document.items.length===0?<p>현재 허용 범위에 표시할 학생이 없습니다.</p>:<ul>{page.value.document.items.map(row=><li key={row.studentId}>{row.status==="failed"?<span>{row.displayName} · 보고 처리 실패</span>:<button type="button" aria-pressed={detail.status==="ready"&&detail.value.document.target.studentId===row.studentId} onClick={()=>void controller.openStudent(row.target)}>{row.displayName} · 발행본 {row.target.revision} · {sourceText[row.sourceKind]}{row.limited?" · 자료 부족":""}</button>}</li>)}</ul>}
        {page.value.query.afterStudentId&&<button type="button" onClick={()=>void controller.openDay({...page.value.query,afterStudentId:undefined})}>첫 학생 목록</button>}
        {page.value.document.nextCursor&&<button type="button" onClick={()=>void controller.nextPage()}>다음 학생 목록</button>}
        <details><summary>발행 계산 버전</summary><p>준비 {page.value.document.header.preparationVersion} · 집계 의미 {page.value.document.header.semanticVersion}</p></details>
      </section>
      <section aria-label="학생 보고">{detail.status==="idle"?<p>목록에서 학생 보고를 선택해 주세요.</p>:detail.status==="loading"?<p role="status">학생 발행본을 불러오는 중입니다.</p>:detail.status!=="ready"?<p role="alert">{failures[detail.status]}</p>:<article key={JSON.stringify([page.value.directoryVersion,detail.value.document.target])}>
        <h3>{detail.value.name} · 학생 발행본 {detail.value.document.target.revision}</h3>
        <p>이 학생 발행본의 학습관 버전 {detail.value.document.target.facilityRevision} · 발행 <ReportAt at={detail.value.document.document.publishedAt}/></p>
        <p>보고 범위 <ReportAt at={detail.value.document.header.period.start}/> ~ <ReportAt at={detail.value.document.header.period.end}/> · 수신 자료 cutoff <ReportAt at={detail.value.document.header.dataCutoff}/></p>
        {detail.value.document.supersedes&&<button type="button" onClick={()=>void controller.previousStudent()}>이전 학생 발행본 보기</button>}
        <BoundedReportContent document={detail.value.document.document} photoTarget={scope === "facility" && detail.value.document.document.sourceKind === "interval-v1" ? {
          facilityId: detail.value.document.target.facilityId, studentId: detail.value.document.target.studentId,
          serviceDate: detail.value.document.target.serviceDate, reportId: detail.value.document.target.reportId,
          revision: detail.value.document.target.revision,
        } : undefined}/>
        <details open={!detail.value.document.document.dayTimeline}><summary>선정 근거 사진</summary>{props.renderEvidence?props.renderEvidence(detail.value.document.target,detail.value.document.document,controller.deny):<LocalPhotoReferences references={reportLocalPhotoReferences(detail.value.document)} source={scope === "facility" && detail.value.document.document.sourceKind === "interval-v1" ? {kind:"report",facilityId:detail.value.document.target.facilityId,serviceDate:detail.value.document.target.serviceDate,studentId:detail.value.document.target.studentId,reportId:detail.value.document.target.reportId,revision:detail.value.document.target.revision} : undefined}/>}</details>
        <h4>보고 확인</h4><div aria-live="polite">
          {detail.value.confirmation.status==="loading"&&<p>이 학생 발행본의 내 확인 상태를 불러오는 중입니다.</p>}
          {detail.value.confirmation.status==="saving"&&<p>이 학생 발행본 확인을 기록하는 중입니다.</p>}
          {detail.value.confirmation.status==="confirmed"&&<p>내 확인 완료 · <ReportAt at={detail.value.confirmation.confirmation.confirmedAt}/></p>}
          {detail.value.confirmation.status==="unconfirmed"&&<p>이 학생 발행본은 미확인입니다.{detail.value.confirmationAccess==="read_only"?" 담당 교사만 확인할 수 있습니다.":""}</p>}
          {detail.value.confirmation.status==="read_failed"&&<p>확인 상태를 불러오지 못했습니다.</p>}
          {detail.value.confirmation.status==="save_failed"&&<p>확인 기록 응답을 확인하지 못했습니다. 현재 발행본을 대상으로 다시 시도할 수 있습니다.</p>}
        </div>
        {detail.value.confirmation.status==="read_failed"&&<button type="button" onClick={()=>void controller.retryConfirmation()}>확인 상태 다시 조회</button>}
        {detail.value.confirmationAccess==="allowed"&&["unconfirmed","saving","save_failed"].includes(detail.value.confirmation.status)&&<button type="button" disabled={detail.value.confirmation.status==="saving"} onClick={()=>void controller.confirm()}>이 발행본 확인{detail.value.confirmation.status==="save_failed"?" 다시 시도":""}</button>}
        <details><summary>학생 발행 계산 버전</summary><p>표현 {detail.value.document.document.content.templateVersion} · 관리 규칙 {detail.value.document.document.ruleVersion??"미설정"}</p></details>
      </article>}</section>
    </div>}
  </>;
}
export function BoundedDailyReport(props:Props) {
  const [facility,setFacility]=useState(props.facilities[0]?.id??"");const [date,setDate]=useState(props.initialServiceDate);
  const [selection,setSelection]=useState<{query:BoundedPageQuery;epoch:number}>();
  const navigate=(query:BoundedPageQuery)=>setSelection(old=>({query,epoch:(old?.epoch??0)+1}));
  return <section className="teacher-report" aria-label="교사 일일 보고"><header><h2>일일 학습 보고</h2><p>학습관과 운영일의 발행본을 조회합니다. 시각은 한국 시간으로 표시합니다.</p></header>
    <form onSubmit={e=>{e.preventDefault();navigate({facilityId:facility,serviceDate:date});}}><label>학습관 <select value={facility} onChange={e=>{setSelection(undefined);setFacility(e.target.value);}} required>{props.facilities.map(f=><option key={f.id} value={f.id}>{f.label}</option>)}</select></label><label>운영일 <input type="date" value={date} onChange={e=>{setSelection(undefined);setDate(e.target.value);}} required/></label><button type="submit" disabled={!facility||!date}>보고 조회</button></form>
    {selection&&props.facilities.some(f=>f.id===selection.query.facilityId)?<ReportHost key={JSON.stringify([props.generation,selection])} props={props} target={selection.query} navigate={navigate}/>:<p>조회할 학습관과 운영일을 선택해 주세요.</p>}
  </section>;
}
