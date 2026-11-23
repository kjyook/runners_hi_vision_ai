import { LocalPhotoReferences } from "./LocalPhotoReferences.tsx";
import { legacyLocalPhotoReferences } from "./local-photo-references.ts";
import { useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import type { ReactNode } from "react";
import type {
  DayReport, DayTarget, EvidenceAvailability, ReadFailure, StudentTarget, TeacherReportSource, TeacherStudentReport,
} from "./contract.ts";
import { TeacherReportController } from "./controller.ts";
import type { ConfirmationAssignment } from "./confirmation-access.ts";
import { EvidenceImage } from "./EvidenceImage.tsx";
import "./teacher-report.css";

type Props = {
  source: TeacherReportSource;
  facilities: readonly { id: string; label: string }[];
  initialServiceDate: string;
  access: { generation: string | number; canRead: boolean };
  createAssignmentCheck: (facilityId: string) => ConfirmationAssignment;
  revalidateAccess?: boolean;
  embedded?: boolean;
  initialRevision?: number;
  initialFacilityReportId?: string;
  onOpenDay?: (target: DayTarget & { revision?: number; facilityReportId?: string }) => void;
  renderEvidence?: (target: StudentTarget, evidence: EvidenceAvailability) => ReactNode;
};

const failureText: Record<ReadFailure, string> = {
  forbidden: "이 보고서를 열거나 확인할 권한이 없습니다.",
  not_found: "해당 발행본을 찾을 수 없습니다.",
  roster_unavailable: "학습관 명부를 확인할 수 없어 아직 일일 보고를 발행하지 못했습니다.",
  retryable_error: "보고서를 불러오지 못했습니다. 다시 시도해 주세요.",
  invalid_request: "학습관과 운영일을 확인해 주세요.",
};
const reasonText = {
  absence_observed: "자리비움",
  phone_interaction_observed: "휴대전화 상호작용",
  desk_resting_observed: "엎드린 모습",
};
const publicationText = { first: "최초 발행", delayed_first: "지연 최초 발행", supplement: "보완 발행" };
const timelineText = {
  study_start: "학습 시작", study_pause: "학습 일시정지", study_resume: "학습 재개", study_end: "학습 종료",
  capture_start: "촬영 시작", capture_stop: "촬영 중지", capture_cancelled: "촬영 취소",
  capture_end_unknown: "촬영 종료 기록 확인 안 됨", scheduled_capture_missing: "예정 구간 내 촬영 확인 안 됨",
  observation: "사진 관찰", empty_seat: "빈자리 판독", analysis_failed: "판독 실패",
  analysis_withheld: "판독 보류", analysis_not_received: "판독 결과 수신 확인 안 됨",
};
const sessionText = {
  no_study_start_record: "학습 시작 기록을 확인할 수 없습니다.",
  session_record_unavailable: "학습 기록을 불러올 수 없습니다.",
  session_end_unknown: "학습 종료 기록을 확인할 수 없습니다.",
  recorded: "저장된 학습 기록을 표시합니다.",
};
const factorText = {
  person_visible: "재석", phone_interaction: "휴대전화 상호작용", head_down: "머리 숙임",
  reading_or_writing: "읽기·필기", desk_resting: "엎드린 모습",
};
const factorValue = { yes: "관찰됨", no: "관찰되지 않음", unknown: "판독 불가" };
const evidenceText = { pending: "사진 준비 중", unavailable: "사진 열람 불가", available: "사진 열람 가능" };
const dateTime = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", year: "numeric", month: "2-digit", day: "2-digit",
  hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23",
});
const time = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23",
});

function Timestamp({ value, full = false }: { value: string; full?: boolean }) {
  return <time dateTime={value}>{(full ? dateTime : time).format(new Date(value))}</time>;
}

function studentLabel(report: DayReport, studentId: string) {
  const labels = report.studentLabels;
  const name = labels && Object.hasOwn(labels, studentId) ? labels[studentId] : undefined;
  return typeof name === "string" && name.trim() !== "" ? name : studentId;
}

function DaySummary({ report }: { report: DayReport }) {
  const { counts } = report;
  return <>
    <p>{publicationText[report.publicationKind]} · 발행본 {report.revision} · {report.scope === "assigned_students" ? "담당 학생 범위" : "학습관 전체"}</p>
    <p>발행 <Timestamp value={report.publishedAt} full /> · 자료 기준 <Timestamp value={report.dataCutoff} full /></p>
    {report.publicationState === "limited" && <p role="status">자료가 부족하거나 처리가 끝나지 않은 학생이 있습니다.</p>}
    <dl className="teacher-report-counts">
      <div><dt>명부</dt><dd>{counts.rosterStudents}명</dd></div>
      <div><dt>관리 대상</dt><dd>{counts.managementStudents}명</dd></div>
      <div><dt>자료 부족</dt><dd>{counts.limitedStudents}명</dd></div>
      <div><dt>처리 실패</dt><dd>{counts.processingFailedStudents}명</dd></div>
    </dl>
    <p>사유별 인원 (한 학생이 여러 사유에 포함될 수 있음)</p>
    <ul>{Object.entries(counts.byReason).map(([reason, count]) =>
      <li key={reason}>{reasonText[reason as keyof typeof reasonText]} {count}명</li>)}</ul>
  </>;
}

function Timeline({ timeline }: { timeline: TeacherStudentReport["timeline"] }) {
  if (timeline?.status === "expired") return <p>상세 타임라인의 30일 보관 기간이 지났습니다.</p>;
  if (!timeline || timeline.status === "not_stored") return <p>이 발행본에 저장된 타임라인이 없습니다.</p>;
  return <>
    <p>{sessionText[timeline.sessionStatus]}</p>
    {timeline.entries.length === 0 ? <p>표시할 타임라인 항목이 없습니다.</p> :
      <ol className="teacher-report-timeline">
        {timeline.entries.map((entry, index) => <li key={index}>
          <Timestamp value={entry.at} full /> <strong>{timelineText[entry.kind]}</strong>
          {entry.kind === "observation" && <ul>{Object.entries(entry.factors).map(([factor, value]) =>
            <li key={factor}>{factorText[factor as keyof typeof factorText]} {factorValue[value]}</li>)}</ul>}
        </li>)}
      </ol>}
  </>;
}

function StudentObservations({ document, evidence, target, renderEvidence, readEvidence, deny }: {
  document: TeacherStudentReport;
  evidence: readonly EvidenceAvailability[] | undefined;
  target: StudentTarget;
  renderEvidence: Props["renderEvidence"];
  readEvidence: TeacherReportSource["readEvidence"];
  deny: (target: StudentTarget) => void;
}) {
  const [preview, setPreview] = useState<EvidenceAvailability>();
  const currentPhoto = preview && evidence?.find((photo) => photo.evidenceId === preview.evidenceId
    && photo.contentHash === preview.contentHash && photo.status === "available");
  const photos = useRef<Array<HTMLLIElement | null>>([]);
  const supporting = document.content.supportingFacts;
  const findings = document.content.findings;
  const highlighted = document.content.highlightedFindingIds.map((id) => findings.find((finding) => finding.findingId === id))
    .filter((finding) => finding !== undefined);
  const orderedFindings = [...highlighted, ...findings.filter((finding) =>
    !document.content.highlightedFindingIds.includes(finding.findingId))];
  const actions = [...new Set((document.content.sentences ?? [])
    .filter((sentence) => sentence.kind === "action").map((sentence) => sentence.text))];
  const evidenceLinks = (refs: TeacherStudentReport["evidenceRefs"]) => (readEvidence || renderEvidence) && evidence?.map((photo, index) =>
    refs.some((ref) => ref.evidenceId === photo.evidenceId && ref.contentHash === photo.contentHash)
      && <button key={`${photo.evidenceId}:${photo.contentHash}`} type="button" onClick={() => photos.current[index]?.focus()}>
        근거 {index + 1}로 이동
      </button>);

  return <>
    <p>{document.content.summary}</p>
    {document.facts.quality !== "sufficient" && <p role="status">보고에 사용할 수 있는 관찰 자료가 부족합니다.</p>}
    {supporting.counts.capturesReceived === 0 && <p>수신된 학생 사진이 없습니다.</p>}
    <p>수신 사진 {supporting.counts.capturesReceived}회 · 수신 판독 {supporting.counts.observationsReceived}회 ·
      집계 제외 {supporting.counts.excluded}회</p>
    <h4>하루 타임라인</h4>
    <Timeline timeline={document.timeline} />
    <h4>시간대별 관찰</h4>
    {supporting.periodMetrics.length === 0 ? <p>시간대별 관찰 자료가 없습니다.</p> :
      <ul>{supporting.periodMetrics.map(({ periodKey, start, end, metrics }) => <li key={periodKey}>
        <Timestamp value={start} full /> ~ <Timestamp value={end} full />
        <ul>{Object.entries(metrics).map(([factor, ratio]) => <li key={factor}>
          {factorText[factor as keyof typeof factorText]} {ratio.denominator === 0 ? "판독 자료 없음" :
            `${ratio.numerator}/${ratio.denominator}회`}
        </li>)}</ul>
        {evidenceLinks(supporting.findings.filter((finding) => finding.periodKeys.includes(periodKey))
          .flatMap((finding) => finding.evidenceRefs))}
      </li>)}</ul>}
    <h4>관찰 사유</h4>
    {orderedFindings.length > 0 && <ul>{orderedFindings.map((finding) => <li key={finding.findingId}>{finding.text}</li>)}</ul>}
    {document.facts.episodes.length === 0 ? <p>기록된 관찰 사유 구간이 없습니다.</p> :
      <ul>{document.facts.episodes.map((episode) => <li key={episode.episodeId}>
        {reasonText[episode.reason]} · <Timestamp value={episode.firstObservedAt} full /> ~{" "}
        <Timestamp value={episode.lastObservedAt} full /> · {episode.captureIds.length}개 촬영 시점
        {evidenceLinks(episode.evidenceRefs)}
      </li>)}</ul>}
    {actions.length > 0 && <section aria-label="확인 안내">
      <h4>확인 안내</h4>
      <ul>{actions.map((action) => <li key={action}>{action}</li>)}</ul>
    </section>}
    <h4>선정 근거 사진</h4>
    {!readEvidence && !renderEvidence ? <LocalPhotoReferences references={legacyLocalPhotoReferences(document.evidenceRefs)}/>
      : evidence === undefined ? <p>이 발행본의 선정 근거 상태를 확인할 수 없습니다.</p>
      : evidence.length === 0 ? <p>이 발행본에 표시할 선정 근거가 없습니다.</p>
        : <ol>{evidence.map((photo, index) => <li key={`${photo.evidenceId}:${photo.contentHash}`} tabIndex={-1}
          ref={(node) => { photos.current[index] = node; }}>
          근거 {index + 1} · {evidenceText[photo.status]}
          {photo.status === "available" && (readEvidence || renderEvidence) && <button type="button"
            onClick={() => setPreview(photo)}>근거 {index + 1} 보기</button>}
        </li>)}</ol>}
    {preview && <section aria-label="선정 근거 열람">
      <button type="button" onClick={() => setPreview(undefined)}>사진 닫기</button>
      {currentPhoto ? (readEvidence
        ? <EvidenceImage key={JSON.stringify([preview.evidenceId, preview.contentHash])} target={target}
          photo={preview} readEvidence={readEvidence} deny={deny} />
        : renderEvidence?.(target, preview))
        : <p role="status">선정 사진이 만료됐거나 열람할 수 없습니다.</p>}
    </section>}
  </>;
}

export function TeacherDailyReport(props: Props) {
  const [selected, setSelected] = useState(props.facilities[0]?.id ?? "");
  const facilityId = props.facilities.find(({ id }) => id === selected)?.id ?? props.facilities[0]?.id ?? "";
  if (!props.access.canRead) return <section className="teacher-report" aria-label="교사 일일 보고">
    <h2>일일 학습 보고</h2>
    <p role="alert">{failureText.forbidden}</p>
  </section>;
  return <ReportScope key={JSON.stringify([props.access.generation, facilityId])}
    {...props} facilityId={facilityId} onFacilityChange={setSelected} />;
}

function ReportScope({ source, facilities, facilityId, onFacilityChange, initialServiceDate,
  renderEvidence, revalidateAccess, createAssignmentCheck, embedded, initialRevision, initialFacilityReportId, onOpenDay }: Props & {
  facilityId: string;
  onFacilityChange: (id: string) => void;
}) {
  const assignment = useMemo(() => createAssignmentCheck(facilityId), [createAssignmentCheck, facilityId]);
  const controller = useMemo(() => new TeacherReportController(source, assignment), [source, assignment]);
  const { day, detail } = useSyncExternalStore(controller.subscribe, controller.snapshot, controller.snapshot);
  const [serviceDate, setServiceDate] = useState(initialServiceDate);
  useLayoutEffect(() => controller.reset, [controller]);
  useLayoutEffect(() => {
    if (embedded) void controller.openDay({ facilityId, serviceDate: initialServiceDate, revision: initialRevision, facilityReportId: initialFacilityReportId });
  }, [controller, embedded, facilityId, initialServiceDate, initialRevision, initialFacilityReportId]);
  const openDay = onOpenDay ?? ((target: DayTarget & { revision?: number; facilityReportId?: string }) => { void controller.openDay(target); });
  useLayoutEffect(() => {
    if (!revalidateAccess || day.status !== "ready") return;
    const timer = window.setInterval(() => void controller.revalidate(), 5_000);
    return () => window.clearInterval(timer);
  }, [controller, day, revalidateAccess]);
  const dayTarget: DayTarget = { facilityId, serviceDate };
  const confirmation = detail.status === "ready" ? detail.value.confirmation : undefined;

  return <section className={embedded ? "teacher-report-embedded" : "teacher-report"} aria-label={embedded ? "기존 발행 보고" : "교사 일일 보고"}>
    {!embedded && <><header><h2>일일 학습 보고</h2><p>학습관과 운영일을 선택해 발행된 보고를 조회합니다. 시각은 한국 시간으로 표시합니다.</p></header>
    <form onSubmit={(event) => { event.preventDefault(); openDay(dayTarget); }}>
      <label>학습관 <select value={facilityId} onChange={(event) => {
        controller.reset();
        onFacilityChange(event.target.value);
      }} required>
        {facilities.map((facility) => <option key={facility.id} value={facility.id}>{facility.label}</option>)}
      </select></label>
      <label>운영일 <input type="date" value={serviceDate} onChange={(event) => {
        controller.reset();
        setServiceDate(event.target.value);
      }} required /></label>
      <button type="submit" disabled={!facilityId || !serviceDate}>보고 조회</button>
    </form></>}
    {day.status === "idle" && <p>조회할 학습관과 운영일을 선택해 주세요.</p>}
    {day.status === "loading" && <p role="status">보고서를 불러오는 중입니다.</p>}
    {day.status !== "idle" && day.status !== "loading" && day.status !== "ready" && <p role="alert">{failureText[day.status]}</p>}
    {day.status === "ready" && <div className="teacher-report-layout">
      <section aria-label="학습관 보고">
        <h3>{facilities.find((facility) => facility.id === day.value.facilityId)?.label ?? day.value.facilityId} · {day.value.serviceDate}</h3>
        <DaySummary report={day.value} />
        <div>
          <button type="button" onClick={() => openDay({ facilityId: day.value.facilityId, serviceDate: day.value.serviceDate })}>최신 발행본 조회</button>
          {day.value.supersedes && <button type="button" onClick={() => {
            const { facilityId, serviceDate, supersedes } = day.value;
            if (supersedes) openDay({ facilityId, serviceDate, ...supersedes });
          }}>이전 발행본 보기</button>}
        </div>
        <h4>학생 목록</h4>
        {day.value.students.length === 0 ? <p>표시할 학생이 없습니다.</p> :
          <ul>{day.value.students.map((student) => {
            const label = studentLabel(day.value, student.studentId);
            return <li key={student.studentId}>{student.status === "available" ?
              <button type="button" aria-pressed={detail.status === "ready" && detail.value.target.studentId === student.studentId}
                onClick={() => void controller.openStudent(student)}>{label} · 발행본 {student.revision}</button>
              : <span>{label} · 보고 처리 실패</span>}</li>;
          })}</ul>}
      </section>
      <section aria-label="학생 보고">
        {detail.status === "idle" && <p>목록에서 학생 보고를 선택해 주세요.</p>}
        {detail.status === "loading" && <p role="status">학생 보고를 불러오는 중입니다.</p>}
        {detail.status !== "idle" && detail.status !== "loading" && detail.status !== "ready" && <p role="alert">{failureText[detail.status]}</p>}
        {detail.status === "ready" && <>
          <h3>{studentLabel(day.value, detail.value.target.studentId)} · 발행본 {detail.value.target.revision}</h3>
          <p>발행 <Timestamp value={detail.value.document.publishedAt} full /></p>
          <StudentObservations {...detail.value} renderEvidence={renderEvidence}
            readEvidence={source.readEvidence} deny={controller.denyStudent} />
          <h4>보고 확인</h4>
          <div aria-live="polite">
            {confirmation?.status === "loading" && <p>확인 상태를 불러오는 중입니다.</p>}
            {confirmation?.status === "confirmed" && <p>확인 완료 · <Timestamp value={confirmation.confirmation.confirmedAt} full /></p>}
            {confirmation?.status === "unconfirmed" && <p>이 발행본은 미확인입니다.</p>}
            {confirmation?.status === "unconfirmed" && detail.value.confirmationAccess === "read_only"
              && <p>담당 교사만 이 발행본을 확인할 수 있습니다.</p>}
            {confirmation?.status === "unconfirmed" && detail.value.confirmationAccess === "denied"
              && <p>확인 권한을 확인할 수 없습니다. 발행본을 다시 열어 주세요.</p>}
            {confirmation?.status === "saving" && <p>확인을 기록하는 중입니다.</p>}
            {confirmation?.status === "read_failed" && <p>확인 상태를 불러오지 못했습니다.</p>}
            {confirmation?.status === "save_failed" && <p>확인 기록 응답을 받지 못했습니다.</p>}
          </div>
          {confirmation?.status === "read_failed" && <button type="button"
            onClick={() => void controller.retryConfirmation()}>확인 상태 다시 조회</button>}
          {detail.value.confirmationAccess === "allowed"
            && (confirmation?.status === "unconfirmed" || confirmation?.status === "saving" || confirmation?.status === "save_failed")
            && <button type="button" disabled={confirmation.status === "saving"} onClick={() => void controller.confirm()}>
              {confirmation.status === "save_failed" ? "보고 확인 다시 시도" : "이 발행본 확인"}
            </button>}
        </>}
      </section>
    </div>}
  </section>;
}
