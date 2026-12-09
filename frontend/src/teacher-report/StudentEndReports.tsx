import { useEffect, useMemo, useRef, useState } from "react";
import type { EndReportDetail, EndReportIndex, EndReportItem } from "@runners-high/contracts";
import { BoundedReportContent, ReportAt } from "./BoundedReportContent.tsx";
import { LocalPhotoReferences } from "./LocalPhotoReferences.tsx";
import { reportLocalPhotoReferences } from "./local-photo-references.ts";
import type { EndReportSource } from "./bounded-transport.ts";
import type { ConfirmationAssignment } from "./confirmation-access.ts";
import type { ConfirmationResponse, DayReport, DayTarget, StudentTarget, TeacherReportSource } from "./contract.ts";
import "./teacher-report.css";

const stateLabel = {processing: "마지막 자료 처리 중", limited: "자료 부족", ready: "발행 완료"};
const reasonLabel = {absence_observed: "자리비움", phone_interaction_observed: "휴대전화 상호작용", desk_resting_observed: "엎드린 모습"};

interface Props {
  source: EndReportSource;
  confirmations: TeacherReportSource;
  facilities: readonly {id: string; label: string}[];
  initialDate: string;
  scope: (facilityId: string) => DayReport["scope"];
  assignment: (facilityId: string) => ConfirmationAssignment;
}

function StudentRevision({props, target, item, version, directoryVersion, open}: {
  props: Props; target: StudentTarget; item: EndReportItem; version: number | null; directoryVersion: string;
  open: (target: StudentTarget) => void;
}) {
  const [detail, setDetail] = useState<EndReportDetail>();
  const [error, setError] = useState(false);
  const [confirmation, setConfirmation] = useState<ConfirmationResponse>();
  const [canConfirm, setCanConfirm] = useState(false);
  const [saving, setSaving] = useState(false);
  const assignment = useMemo(() => props.assignment(target.facilityId), [props.assignment, target.facilityId]);
  const confirmationRequest = useRef<AbortController | null>(null);

  useEffect(() => {
    const request = new AbortController();
    void props.source.detail(target, request.signal).then(result => {
      if (request.signal.aborted) return;
      if (result.status === "available" && result.directoryVersion === directoryVersion) {
        setDetail(result.value);
      } else setError(true);
    });
    return () => request.abort();
  }, [props.source, target, directoryVersion]);

  useEffect(() => {
    const request = new AbortController();
    void props.confirmations.readConfirmation(target, request.signal)
      .then(value => { if (!request.signal.aborted) setConfirmation(value); })
      .catch(() => { if (!request.signal.aborted) setConfirmation({status: "retryable_error"}); });
    void assignment.check(target, {scope: props.scope(target.facilityId), fresh: false}, request.signal)
      .then(value => { if (!request.signal.aborted) setCanConfirm(value); }).catch(() => {});
    return () => { request.abort(); assignment.cancel(); };
  }, [props.confirmations, props.scope, target, assignment]);
  useEffect(() => () => confirmationRequest.current?.abort(), []);

  async function confirm() {
    const abort = new AbortController();
    confirmationRequest.current?.abort();
    confirmationRequest.current = abort;
    setSaving(true);
    try {
      const allowed = await assignment.check(target, {scope: props.scope(target.facilityId), fresh: true}, abort.signal);
      if (abort.signal.aborted) return;
      if (!allowed) { setCanConfirm(false); return; }
      const result = await props.confirmations.confirm(target, abort.signal);
      if (!abort.signal.aborted) setConfirmation(result);
    } catch {
      if (!abort.signal.aborted) setConfirmation({status: "retryable_error"});
    } finally {
      if (!abort.signal.aborted) setSaving(false);
    }
  }

  if (error) return <p role="alert">선택한 발행본을 불러오지 못했습니다. 학생을 다시 선택해 주세요.</p>;
  if (!detail) return <p role="status">학생 발행본을 불러오는 중입니다.</p>;
  const relay = props.scope(target.facilityId) === "facility" && detail.document.sourceKind === "interval-v1";
  const legacyPhotos = reportLocalPhotoReferences(detail);
  return <article>
    <h3>{item.displayName} · 학생 발행본 {target.revision}</h3>
    <p>발행 <ReportAt at={detail.header.publishedAt}/></p>
    {version !== null && version > target.revision && <button type="button" onClick={() => open({...target, revision: version})}>최신 발행본 {version} 보기</button>}
    {detail.revisions.length > 1 && <label>발행 이력 <select aria-label="발행 이력" value={target.revision}
      onChange={event => open({...target, revision: Number(event.target.value)})}>
      {!detail.revisions.some(entry => entry.revision === target.revision) && <option value={target.revision}>발행본 {target.revision}</option>}
      {detail.revisions.map(entry => <option value={entry.revision} key={entry.revision}>발행본 {entry.revision}</option>)}
    </select></label>}
    <BoundedReportContent document={detail.document} photoTarget={relay ? target : undefined}/>
    {detail.document.timelineStatus !== "expired" && legacyPhotos.length > 0 && <details open={!detail.document.dayTimeline}>
      <summary>선정 근거 사진</summary>
      <LocalPhotoReferences references={legacyPhotos} source={relay ? {
        kind: "report", facilityId: target.facilityId, serviceDate: target.serviceDate, studentId: target.studentId,
        reportId: target.reportId, revision: target.revision,
      } : undefined}/>
    </details>}
    <h4>보고 확인</h4>
    <div role="status">{confirmation?.status === "confirmed" ? <>내 확인 완료 · <ReportAt at={confirmation.confirmation.confirmedAt}/></>
      : confirmation?.status === "unconfirmed" ? (canConfirm ? "미확인" : "담당 교사 확인 대기")
      : confirmation ? "확인 상태를 불러오지 못했습니다." : "확인 상태를 불러오는 중입니다."}</div>
    {canConfirm && (confirmation?.status === "unconfirmed" || confirmation?.status === "retryable_error") &&
      <button type="button" disabled={saving} onClick={() => void confirm()}>{saving ? "확인 기록 중…" : "이 발행본 확인"}</button>}
  </article>;
}

function EndReportPage({props, day}: {props: Props; day: DayTarget}) {
  const [after, setAfter] = useState<string | null>(null);
  const [index, setIndex] = useState<EndReportIndex>();
  const [version, setVersion] = useState("");
  const [error, setError] = useState("");
  const [target, open] = useState<StudentTarget>();
  const [selection, setSelection] = useState(0);
  const openVersion = (student: StudentTarget) => { open(student); setSelection(value => value + 1); };
  function page(cursor: string | null) { setIndex(undefined); open(undefined); setAfter(cursor); }

  useEffect(() => {
    let running: AbortController | undefined;
    let active = true;
    const update = async () => {
      if (running || !active) return;
      const request = new AbortController();
      running = request;
      try {
        const result = await props.source.index(day, after, request.signal);
        if (!active) return;
        if (result.status === "available") {
          setError(""); setIndex(result.value); setVersion(result.directoryVersion);
        } else {
          setIndex(undefined); open(undefined);
          setError(result.status === "forbidden" ? "현재 권한으로 보고를 조회할 수 없습니다."
            : result.status === "not_found" ? "해당 운영일의 학생 종료 보고가 없습니다."
            : "보고 목록을 불러오지 못했습니다.");
        }
      } finally { if (running === request) running = undefined; }
    };
    void update();
    const timer = window.setInterval(() => void update(), 5000);
    window.addEventListener("focus", update);
    return () => { active = false; running?.abort(); window.clearInterval(timer); window.removeEventListener("focus", update); };
  }, [props.source, day, after]);

  if (error) return <p role="status">{error}</p>;
  if (!index) return <p role="status">학생 종료 보고를 불러오는 중입니다.</p>;
  const selected = index.items.find(item => item.studentId === target?.studentId);
  return <div className="teacher-report-layout">
    <section aria-label="학생별 발행 상태">
      <h3>학생별 발행 상태</h3>
      {index.items.length === 0 ? <p>학습 종료가 확인된 학생이 없습니다.</p> : <ul>{index.items.map(item => <li key={item.studentId}>
        <strong>{item.displayName}</strong> · {stateLabel[item.status]} · <ReportAt at={item.endedAt}/>
        {item.findingReasons.length > 0 && <span> · {item.findingReasons.map(reason => reasonLabel[reason]).join(", ")}</span>}
        {item.reportId !== null && <button type="button" onClick={() => {
          if (item.reportId !== null) openVersion({...day, reportId: item.reportId, revision: item.revision, studentId: item.studentId});
        }}>발행본 {item.revision} 보기</button>}
      </li>)}</ul>}
      {after && <button type="button" onClick={() => page(null)}>첫 학생 목록</button>}
      {index.nextStudentId && <button type="button" onClick={() => page(index.nextStudentId)}>다음 학생 목록</button>}
    </section>
    <section aria-label="학생 보고">
      {target && selected && <StudentRevision key={JSON.stringify([version, selection, target])}
        props={props} target={target} item={selected} version={selected.revision} directoryVersion={version} open={openVersion}/>}
    </section>
  </div>;
}

export function StudentEndReports(props: Props) {
  const [facility, setFacility] = useState(props.facilities[0]?.id ?? "");
  const [date, setDate] = useState(props.initialDate);
  const [selection, setSelection] = useState<DayTarget>(() => ({facilityId: facility, serviceDate: date}));
  return <section className="teacher-report" aria-label="교사 일일 보고">
    <header><h2>일일 학습 보고</h2><p>학생이 학습을 끝내면 해당 운영일의 완료 구간을 모아 발행합니다.</p></header>
    <form onSubmit={event => {event.preventDefault(); setSelection({facilityId: facility, serviceDate: date});}}>
      <label>학습관 <select value={facility} onChange={event => setFacility(event.target.value)} required>
        {props.facilities.map(entry => <option key={entry.id} value={entry.id}>{entry.label}</option>)}
      </select></label>
      <label>운영일 <input type="date" value={date} onChange={event => setDate(event.target.value)} required/></label>
      <button type="submit" disabled={!facility || !date}>보고 조회</button>
    </form>
    {selection.facilityId && <EndReportPage key={JSON.stringify(selection)} props={props} day={selection}/>}
  </section>;
}
