import { useCallback, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import type { TeacherObservationDetail, TeacherObservationFailure, StudyIntervalSummary, StudyRecentStateValue } from "@runners-high/contracts";
import { TeacherObservationsController } from "./controller.ts";
import type { ObservationTarget, TeacherObservationSource } from "./transport.ts";
import { ObservationEvidence } from "./ObservationEvidence.tsx";
import type { TeacherObservationEvidencePort } from "./ObservationEvidence.tsx";
import { LocalPhotoReferences } from "../teacher-report/LocalPhotoReferences.tsx";
import { selectLocalPhotoReferences } from "../teacher-report/local-photo-references.ts";
import "./teacher-observations.css";
const failures:Record<TeacherObservationFailure,string>={forbidden:"현재 관찰 자료를 열람할 권한이 없습니다.",invalid_request:"학습관과 운영일을 확인해 주세요.",not_found:"학생 명부를 찾을 수 없습니다.",policy_unavailable:"이 운영일의 관찰 조회 정책이 준비되지 않았습니다.",scope_changed:"담당 범위나 명부가 변경되었습니다. 다시 조회해 주세요.",retryable_error:"관찰 자료를 불러오지 못했습니다. 다시 시도해 주세요."};
const factors={person_visible:"재석",phone_interaction:"휴대전화 상호작용",head_down:"머리 숙임",reading_or_writing:"읽기·필기",desk_resting:"엎드린 모습"};
const reasons={absence_observed:"자리비움 관찰",phone_interaction_observed:"휴대전화 상호작용 관찰",desk_resting_observed:"엎드린 모습 관찰",stable_study_observation:"읽기·필기 관찰",limited_observation:"자료 부족"};
const kind={repeated_across_periods:"여러 시간대 반복",single_prolonged:"한 번의 긴 관찰",stable_study_observation:"관찰 기준 충족",limited_observation:"판단 보류"};
const limitationText:Record<string,string>={quality_unverified:"관찰 품질이 검증되지 않았습니다.",attention_quality_unverified:"관리 사유 품질이 검증되지 않았습니다.",attention_policy_unconfigured:"관리 사유 정책이 준비되지 않았습니다.",absence_policy_unconfigured:"자리비움 연속성 정책이 준비되지 않았습니다.",absence_continuity_unknown:"자리비움 연속성을 확인할 수 없습니다.",interval_gap:"수신 구간 사이에 공백이 있습니다.",missing_interval_analysis:"구간 판독 자료가 부족합니다.",mixed_expected_slot_proof:"예정 촬영 범위 증명이 혼재합니다.",no_observations:"수신한 판독 자료가 없습니다.",no_target_captures:"대상 촬영 자료가 없습니다.",unknown_capture_coverage:"예정 촬영 분모가 미확정입니다.",unknown_presence_coverage:"예정 범위의 재석 판독 분모가 미확정입니다.",insufficient_capture_coverage:"예정 범위 촬영 수신이 부족합니다.",insufficient_presence_coverage:"재석 판독 범위가 부족합니다.",insufficient_presence_observations:"재석 판독 수가 부족합니다.",insufficient_period_distribution:"여러 시간대의 자료가 부족합니다.",mixed_sampling_policy:"서로 다른 촬영 정책의 자료가 포함됩니다.",mixed_interval_policy:"서로 다른 구간 정책의 자료가 포함됩니다.",learning_not_started:"학습 시작 기록이 없습니다.",session_end_unknown:"학습 종료 기록을 확인할 수 없습니다.",session_unresolved:"학습 구간을 확정하지 못했습니다."};
const limitation=(code:string)=>limitationText[code]??`추가 자료 제한: ${code}`;
const sessionText={observed:"학습 기록 있음",not_started:"학습 시작 기록 없음",end_unknown:"종료 기록 미확인",unresolved:"학습 구간 미확정"};
function At({value}:{value:string|null}){return value===null?<>확인된 시각 없음</>:<time dateTime={value}>{new Date(value).toLocaleString("ko-KR",{timeZone:"Asia/Seoul",hour12:false})}</time>;}
function Summary({value}:{value:StudyIntervalSummary}) {
  const c=value.counts;
  return <div className="observation-summary"><p>촬영 수신 {c.capturesReceived} · 판독 수신 {c.observationsReceived} · 재석 판독 가능 {c.presenceKnown} · 빈자리 판독 {c.absent}</p>
    <p>판독 불가 {c.unknownPresence} · 실패 {c.failed} · 건너뜀 {c.skipped} · 처리 대기 {c.pending} · 예정 미수신 {c.missingExpected} · 제외 {c.excluded} · 불일치 {c.inconsistent}</p>
    <dl>{Object.entries(factors).map(([key,label])=>{const metric=value.metrics[key as keyof typeof factors];return <div key={key}><dt>{label}</dt><dd>{metric.numerator}/{metric.denominator}{metric.denominator===0?" (판독 가능한 자료 없음)":" (관찰 수/유효 분모)"} · 판독 불가 {value.factorUnknownCounts[key as keyof typeof factors]}</dd></div>;})}</dl>
    <p>예정 촬영 범위 수신 {value.captureCoverage===null?"예정 분모 미확정":`${value.captureCoverage.numerator}/${value.captureCoverage.denominator}`} · 예정 범위 재석 판독 {value.presenceCoverage===null?"예정 분모 미확정":`${value.presenceCoverage.numerator}/${value.presenceCoverage.denominator}`}</p>
  </div>;
}
function Analysis({value}:{value:StudyRecentStateValue}){return <div className={`observation-analysis observation-quality-${value.quality}`}><p>자료 상태: {{sufficient:"관찰 기준 충족",limited:"자료 부족·판단 제한",no_data:"관찰 자료 없음"}[value.quality]} · {sessionText[value.sessionState]}</p>
  <Summary value={value.summary}/><ul>{value.findings.map((f,i)=><li key={i} className={`observation-finding observation-finding-${f.kind}`}>{reasons[f.reason]} · {kind[f.kind]}</li>)}</ul>
  <details><summary>자료 제한과 행동 구간 {value.episodes.length}건</summary><ul>{value.limitations.map(item=><li key={item}>{limitation(item)}</li>)}</ul>
    <ol>{value.episodes.map(e=><li key={e.episodeKey}>{reasons[e.reason]} · <At value={e.firstObservedAt}/> ~ <At value={e.lastObservedAt}/> · 실제 관찰 {e.observationCount}건 · {e.status==="candidate"?"확인 후보":"근거 제한"}</li>)}</ol>
  </details></div>;}
function Detail({value,controller,evidencePort,evidenceCallerIdentity}:{value:TeacherObservationDetail;controller:TeacherObservationsController;evidencePort?:TeacherObservationEvidencePort;evidenceCallerIdentity:string}) {
  const axis=useRef<HTMLOListElement>(null);
  const o=value.observation;const target=useMemo(()=>({facilityId:value.period.facilityId,serviceDate:value.period.serviceDate,studentId:value.student.studentId}),[value]);
  const forbidden=useCallback(()=>controller.denyPhoto(target),[controller,target]);
  return <article aria-label={`${value.student.displayName} 관찰 상세`}><h3>{value.student.displayName}</h3>
    <p>서버 조회 <At value={value.queryAt}/> · 마지막 촬영 <At value={o.latestObservedAt}/> · 마지막 구간 수신 <At value={o.latestReceivedAt}/></p>
    <p>사진에서 관찰한 표본입니다. 실제 집중도·행동 지속 시간·성적을 측정하지 않습니다. 학생 단말이 종료돼도 서버가 수신한 자료를 조회합니다.</p>
    <section aria-label="최근 30분 관찰"><h4>최근 30분 관찰 · 마지막 확인 기준</h4>
      {o.recent.status==="not_received"?<p role="status">최근 30분 요약은 서버에 수신되지 않았습니다.{o.baseStatus==="received"?" 아래 기본 구간 자료는 조회할 수 있습니다.":" 기본 구간 자료도 아직 수신되지 않았습니다."}</p>:<>
        <p>기준 <At value={o.recent.snapshot.asOf}/> · 실제 관찰 범위 <At value={o.recent.snapshot.window.start}/> ~ <At value={o.recent.snapshot.window.end}/> · 요약 수신 <At value={o.recent.receipt.receivedAt}/></p>
        <p>기준 이후 경과 {Math.floor(o.recent.ageMs/60000)}분 {Math.floor(o.recent.ageMs/1000)%60}초. 실시간 현재 상태가 아닙니다.</p>
        {o.recent.sourceStale?<p role="status">원자료가 변경되거나 더 최근 자료가 수신되어 이 요약은 최신 원자료와 다릅니다.</p>:<p>수신된 원자료와 일치하는 요약입니다. 표시된 기준 시각 이후의 상태는 확인되지 않았습니다.</p>}
        <Analysis value={o.recent.snapshot.result}/>
      </>}
    </section>
    <section aria-label="서버 기본 구간 관찰"><h4>15분 기본 시간축 · 서버 수신 자료</h4>
      <p>운영 범위 <At value={value.period.start}/> ~ <At value={value.period.end}/> · interval-v1 · 각 칸의 모든 부분 구간을 표시합니다.</p>
      {o.baseStatus==="not_received"&&<p role="status">기본 구간 자료가 아직 서버에 수신되지 않았습니다. 이 상태로 정상 학습이나 자리비움을 판단하지 않습니다.</p>}
      {o.baseStatus==="received"&&<button type="button" onClick={()=>axis.current?.querySelector(".observation-received")?.scrollIntoView({block:"nearest"})}>수신한 첫 구간 보기</button>}
      <ol ref={axis} className="observation-buckets">{o.buckets.map(b=><li key={b.start} className={`observation-bucket observation-${b.status}`}><strong><At value={b.start}/> ~ <At value={b.end}/></strong>
        {b.status!=="received"?<p>{b.status==="not_yet_due"?"아직 도래하지 않은 구간":"서버 구간 미수신 · 행동 미확인"}</p>:b.parts.map(p=><details key={p.source.intervalId}><summary>수신 부분 구간 <At value={p.window.start}/> ~ <At value={p.window.end}/> · revision {p.source.revision}</summary>
          <p>마지막 촬영 <At value={p.latestObservedAt}/> · 최초 수신 <At value={p.source.receivedAt}/> · {sessionText[p.sessionState]}</p><Summary value={p.summary}/><p>자료 제한: {p.limitations.length===0?"추가 제한 없음":p.limitations.map(limitation).join(" ")}</p>
        </details>)}
      </li>)}</ol>
    </section>
    {o.analysis&&<section aria-label="전체 수신 범위 관찰"><h4>전체 수신 범위의 관찰·사유</h4><p>기본 구간만 합산합니다. 최근 30분 요약을 다시 더하지 않습니다. 같은 행동 구간은 15분 경계에서 나누어 세지 않습니다.</p><Analysis value={o.analysis}/></section>}
    {evidencePort
      ? <ObservationEvidence key={JSON.stringify([value.directoryVersion,value.queryAt,target])} port={evidencePort} target={target} directoryVersion={value.directoryVersion} callerIdentity={evidenceCallerIdentity} onForbidden={forbidden}/>
      : <section aria-label="선정 근거 사진"><h4>선정 근거 사진</h4>
        <LocalPhotoReferences references={selectLocalPhotoReferences(
          o.buckets.flatMap(bucket => bucket.parts.flatMap(part => part.candidates)), value.period.start,
        )}/>
      </section>}
  </article>;
}
function ObservationDay({source,target,evidencePort,evidenceCallerIdentity}:{source:TeacherObservationSource;target:ObservationTarget;evidencePort?:TeacherObservationEvidencePort;evidenceCallerIdentity:string}) {
  const controller=useMemo(()=>new TeacherObservationsController(source),[source]);const state=useSyncExternalStore(controller.subscribe,controller.snapshot,controller.snapshot);
  useLayoutEffect(()=>{void controller.openDay(target);return controller.reset;},[controller,target]);
  useLayoutEffect(()=>{const revalidate=()=>{void controller.revalidate();};const timer=setInterval(revalidate,30000);window.addEventListener("focus",revalidate);document.addEventListener("visibilitychange",revalidate);return()=>{clearInterval(timer);window.removeEventListener("focus",revalidate);document.removeEventListener("visibilitychange",revalidate);};},[controller]);
  return <><button type="button" onClick={()=>void controller.openDay(target)}>관찰 자료 새로 조회</button>
    {state.page.status==="loading"?<p role="status">담당 학생 명부를 불러오는 중</p>:state.page.status==="ready"?<>
      <p>{state.page.value.scope==="facility"?"학습관 전체":"현재 담당 학생"} · 조회 <At value={state.page.value.queryAt}/></p>
      {state.page.value.students.length===0?<p role="status">현재 허용된 학생 명부가 비어 있습니다.</p>:<ul className="observation-roster">{state.page.value.students.map(s=><li key={s.studentId}><button type="button" onClick={()=>void controller.openStudent(s.studentId)}>{s.displayName}{s.status==="inactive"?" (비활성)":""}</button></li>)}</ul>}
      {state.page.value.page.nextAfter&&<button type="button" onClick={()=>void controller.openDay(target,state.page.status==="ready"?state.page.value.page.nextAfter??undefined:undefined)}>다음 학생</button>}
    </>:state.page.status!=="idle"?<p role="alert">{failures[state.page.status]}{"reason" in state.page&&state.page.reason==="capacity_exceeded"?" 조회 한도를 초과했습니다.":""}</p>:null}
    {state.detail.status==="loading"?<p role="status">학생 관찰 자료를 불러오는 중</p>:state.detail.status==="ready"?<Detail value={state.detail.value} controller={controller} evidencePort={evidencePort} evidenceCallerIdentity={evidenceCallerIdentity}/>:state.detail.status!=="idle"?<p role="alert">{failures[state.detail.status]}</p>:null}
  </>;
}
export function TeacherObservations({source,facilities,initialServiceDate,evidencePort,evidenceCallerIdentity=""}:{source:TeacherObservationSource;facilities:readonly {id:string;label:string}[];initialServiceDate:string;evidencePort?:TeacherObservationEvidencePort;evidenceCallerIdentity?:string}) {
  const [facility,setFacility]=useState(facilities[0]?.id??"");const [date,setDate]=useState(initialServiceDate);const target=useMemo(()=>({facilityId:facility,serviceDate:date}),[facility,date]);
  return <section className="teacher-observations" aria-label="교사 관찰 조회"><h2>학생 관찰</h2><div className="observation-controls"><label>관찰 학습관 <select value={facility} onChange={e=>setFacility(e.target.value)}>{facilities.map(f=><option key={f.id} value={f.id}>{f.label}</option>)}</select></label><label>관찰 운영일 <input type="date" value={date} onChange={e=>setDate(e.target.value)}/></label></div>
    {facility&&facilities.some(f=>f.id===facility)&&date?<ObservationDay key={JSON.stringify(target)} source={source} target={target} evidencePort={evidencePort} evidenceCallerIdentity={evidenceCallerIdentity}/>:<p>학습관과 운영일을 선택해 주세요.</p>}
  </section>;
}
