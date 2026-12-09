import { DayStudyTimeline } from "./DayStudyTimeline.tsx";
import type { StudentTarget } from "./contract.ts";
import type { BoundedReportDetail, BoundedIntervalTimeline, BoundedRenderedReport, BoundedLimitedFacts,
  MergedStudyIntervals, RenderedStudentReport, DayFacts, StudentReportTimeline, StudyIntervalSummary } from "@runners-high/contracts";
export function ReportAt({at}:{at:string|null}){return at===null?<>확인된 시각 없음</>:<time dateTime={at}>{new Date(at).toLocaleString("ko-KR",{timeZone:"Asia/Seoul",hour12:false})}</time>;}
const factors={person_visible:"재석",phone_interaction:"휴대전화 상호작용",head_down:"머리 숙임",reading_or_writing:"읽기·필기",desk_resting:"엎드린 모습"};
const limitationLabels:Record<string,string>={no_observations:"수신 판독 자료 없음",mixed_source_unsupported:"입력 자료 연결 미확인",quality_unverified:"관찰 품질 미검증",attention_quality_unverified:"관리 사유 품질 미검증",attention_policy_unconfigured:"관리 규칙 미설정",absence_continuity_unknown:"자리비움 연속성 미확인",absence_policy_unconfigured:"자리비움 연속성 정책 미설정",interval_gap:"수신 구간 사이 공백",insufficient_capture_coverage:"예정 범위 촬영 수신 부족",insufficient_presence_coverage:"재석 판독 범위 부족",insufficient_presence_observations:"재석 판독 수 부족",insufficient_period_distribution:"시간대별 관찰 부족",session_unresolved:"학습 구간 미확정",session_end_unknown:"학습 종료 미확인",learning_not_started:"학습 시작 기록 없음",unknown_capture_coverage:"예정 촬영 분모 미확정",unknown_presence_coverage:"예정 범위 재석 판독 분모 미확정",mixed_sampling_policy:"촬영 정책 혼재",mixed_interval_policy:"구간 정책 혼재"};
const limitText=(code:string)=>code==="final_interval_unavailable"?"마지막 촬영 구간 미반영":limitationLabels[code]??`추가 자료 제한: ${code}`;
const kinds={repeated_across_periods:"여러 시간대 반복",single_prolonged:"한 번의 긴 관찰",limited_observation:"자료 부족",stable_study_observation:"관찰 기준 충족"};
function Ratios({metrics}:{metrics:DayFacts["metrics"]}){return <dl className="bounded-report-metrics">{Object.entries(factors).map(([key,label])=>{const r=metrics[key as keyof typeof factors];return <div key={key}><dt>{label}</dt><dd>{r.numerator}/{r.denominator}회{r.denominator===0?" · 판독 가능한 자료 없음":" · 관찰 수/유효 분모"}</dd></div>;})}</dl>;}
function Summary({summary}:{summary:StudyIntervalSummary}){const c=summary.counts;return <><p>촬영 수신 {c.capturesReceived} · 판독 수신 {c.observationsReceived} · 빈자리 판독 {c.absent} · 재석 판독 불가 {c.unknownPresence}</p>
  <p>예정 미수신 {c.missingExpected} · 실패 {c.failed} · 처리 대기 {c.pending} · 건너뜀 {c.skipped} · 제외 {c.excluded} · 불일치 {c.inconsistent}</p><Ratios metrics={summary.metrics}/>
  <p>예정 범위 촬영 수신 {summary.captureCoverage===null?"예정 분모 미확정":`${summary.captureCoverage.numerator}/${summary.captureCoverage.denominator}`} · 재석 판독 {summary.presenceCoverage===null?"예정 분모 미확정":`${summary.presenceCoverage.numerator}/${summary.presenceCoverage.denominator}`}</p>
  <p>{Object.entries(factors).map(([key,label])=>`${label} 판독 불가 ${summary.factorUnknownCounts[key as keyof typeof factors]}회`).join(" · ")}</p></>;}
function IntervalTimeline({timeline}:{timeline:BoundedIntervalTimeline}){return <><p>interval-v1 · 15분 기본 구간 안의 모든 수신 부분 구간입니다. 촬영 사이의 실제 행동 지속 시간을 확정하지 않습니다.</p>
  {timeline.entries.length===0?<p>이 발행본에 수신된 구간 자료가 없습니다. 정상 학습이나 자리비움으로 판단하지 않습니다.</p>:<ol className="teacher-report-timeline bounded-interval-timeline">{timeline.entries.map(e=><li key={`${e.sourceRef.intervalId}:${e.sourceRef.revision}`}><details><summary><ReportAt at={e.window.start}/> ~ <ReportAt at={e.window.end}/> · 구간 revision {e.sourceRef.revision}</summary>
    <p>실제 촬영 관찰 범위: {e.observedRange?<><ReportAt at={e.observedRange.firstObservedAt}/> ~ <ReportAt at={e.observedRange.lastObservedAt}/></>:"촬영 관찰 시각 없음"}</p><Summary summary={e.summary}/>
  </details></li>)}</ol>}</>;}
const rawKinds:Record<string,string>={study_start:"학습 시작",study_pause:"학습 일시정지",study_resume:"학습 재개",study_end:"학습 종료",capture_start:"촬영 시작",capture_stop:"촬영 중지",capture_cancelled:"촬영 취소",capture_end_unknown:"촬영 종료 기록 미확인",scheduled_capture_missing:"예정 촬영 미수신",observation:"사진 관찰",empty_seat:"빈자리 판독",analysis_failed:"판독 실패",analysis_withheld:"판독 보류",analysis_not_received:"판독 미수신"};
function RawTimeline({timeline}:{timeline:StudentReportTimeline|null}){if(timeline?.status==="expired")return <ExpiredTimeline/>;return !timeline||timeline.status==="not_stored"?<p>이 발행본에 저장된 타임라인이 없습니다.</p>:<><p>원관찰 타임라인 · 서버에 저장된 실제 촬영/학습 기록입니다.</p><ol className="teacher-report-timeline">{timeline.entries.map((e,i)=><li key={i}><ReportAt at={e.at}/> · {rawKinds[e.kind]}{e.kind==="observation"||e.kind==="empty_seat"?<ul>{Object.entries(e.factors).map(([key,value])=><li key={key}>{factors[key as keyof typeof factors]} · {{yes:"관찰됨",no:"관찰되지 않음",unknown:"판독 불가"}[value]}</li>)}</ul>:null}</li>)}</ol></>;}
function ExpiredTimeline() { return <p>상세 타임라인의 30일 보관 기간이 지났습니다.</p>; }
export function BoundedReportContent({document, photoTarget}:{document:BoundedReportDetail["document"]; photoTarget?: StudentTarget}) {
  const raw=document.sourceKind==="raw-observations-v1";
  if(raw){const content=document.content as RenderedStudentReport;const facts=document.facts as DayFacts;const c=content.supportingFacts.counts;return <>
    <p>{content.summary}</p>{facts.quality!=="sufficient"&&<p role="status">보고 자료가 부족하여 하루 종합 판단을 제한합니다.</p>}<p>촬영 수신 {c.capturesReceived} · 판독 수신 {c.observationsReceived} · 판독 불가 {c.unknownPresence} · 예정 미수신 {c.missingExpected} · 실패 {c.failed} · 처리 대기 {c.pending} · 건너뜀 {c.skipped} · 제외 {c.excluded} · 불일치 {c.inconsistent}</p><Ratios metrics={facts.metrics}/>
    <h4>관찰 사유</h4><ul>{content.findings.map(f=><li key={f.findingId}><strong>{kinds[f.kind]}</strong> · {f.text}</li>)}</ul><details><summary>발행된 설명과 시간대별 관찰</summary><ul>{content.sentences.filter(s=>s.kind!=="summary"&&s.kind!=="focus").map((s,i)=><li key={i}>{s.text}</li>)}</ul><ul>{content.supportingFacts.periodMetrics.map(p=><li key={p.periodKey}><ReportAt at={p.start}/> ~ <ReportAt at={p.end}/><Ratios metrics={p.metrics}/></li>)}</ul><p>관찰 자료 제한: {facts.limitations.map(limitText).join(" · ")||"추가 제한 없음"}</p></details><h4>하루 타임라인</h4>{document.timelineStatus==="expired"?<ExpiredTimeline/>:<RawTimeline timeline={document.timeline as StudentReportTimeline|null}/>}
    <p>사진의 표본 관찰이며 실제 집중도·성적·행동 지속 시간을 측정하지 않습니다.</p>
  </>;}
  const facts=document.facts as MergedStudyIntervals|BoundedLimitedFacts;const content=document.content as BoundedRenderedReport;
  return <><p>{content.summary}</p><p className={`bounded-quality-${facts.quality}`}>자료 상태: {{sufficient:"관찰 기준 충족",limited:"자료 부족·판단 제한",no_data:"관찰 자료 없음"}[facts.quality]}</p>
    {document.dayTimeline && <DayStudyTimeline segments={document.dayTimeline} target={photoTarget}/>}
    {document.sourceKind==="interval-v1"?<Summary summary={(facts as MergedStudyIntervals).summary}/>:<p>{document.sourceKind==="mixed-unsupported-v1"?"서로 다른 입력 자료의 연결을 확인할 수 없습니다.":"서버에 판독 자료가 없습니다."} 자료 없는 구간을 정상 학습이나 자리비움으로 판정하지 않습니다.</p>}
    {document.sourceKind!=="interval-v1"&&<><p>예정 관찰 분모: {(facts as BoundedLimitedFacts).expectedObservations??"미확정"}</p>{(facts as BoundedLimitedFacts).observationCounts&&<dl>{Object.entries((facts as BoundedLimitedFacts).observationCounts!).map(([key,count])=><div key={key}><dt>{({capturesReceived:"촬영 수신",observationsReceived:"판독 수신",unknownPresence:"재석 판독 불가",missingExpected:"예정 미수신",failed:"실패",pending:"처리 대기",skipped:"건너뜀",excluded:"제외",inconsistent:"불일치"} as Record<string,string>)[key]??key}</dt><dd>{count}</dd></div>)}</dl>}</>}
    <h4>관찰 사유</h4>{content.findings.length===0?<p>확정된 관리 사유가 없습니다. 자료 상태를 함께 확인해 주세요.</p>:<ul>{content.findings.map(f=><li key={f.findingId} className={`bounded-finding-${f.kind}`}><strong>{kinds[f.kind]}</strong> · {f.text}</li>)}</ul>}
    <details><summary>보고에 사용한 설명</summary><ul>{content.sentences.filter(s=>s.kind!=="summary").map((s,i)=><li key={i}>{s.text}</li>)}</ul><p>관찰 자료 제한: {facts.limitations.map(limitText).join(" · ")||"추가 제한 없음"}</p></details>
    {document.dayTimeline && document.sourceKind === "interval-v1" && document.timeline && <>
      <details><summary>구간별 관찰 상세</summary><IntervalTimeline timeline={document.timeline as BoundedIntervalTimeline}/></details>
    </>}
    {!document.dayTimeline && <>
      <h4>하루 구간 타임라인</h4>
      {document.timelineStatus === "expired" ? <ExpiredTimeline/> : <IntervalTimeline timeline={document.timeline as BoundedIntervalTimeline}/>}
    </>}
    <p>숫자형 집중값은 제공하지 않습니다. 모든 대상 관찰을 반영하며 대표 사진 한 장으로 다른 자료를 대체하지 않습니다.</p>
  </>;
}
