import type { ReportDaySegment } from "@runners-high/contracts";
import { observationTracks } from "./report-tracks.ts";
import { useState } from "react";
import { RemotePhotoPreview, useRemotePhoto } from "../photo-relay/RemotePhotoButton.tsx";
import type { StudentTarget } from "./contract.ts";

const labels = {
  normal: "학습 단서 확인",
  observed: "행동 관찰",
  attention: "교사 확인 필요",
  inactive: "학습 전후·휴식",
  unknown: "판단 보류·자료 부족",
};
export const reasons = {
  absence_observed: "자리비움",
  phone_interaction_observed: "휴대전화 사용",
  desk_resting_observed: "엎드림",
};
const clock = new Intl.DateTimeFormat("ko-KR", {timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit", hourCycle: "h23"});
const selectedClock = new Intl.DateTimeFormat("ko-KR", {timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit",
  second: "2-digit", hourCycle: "h23"});

function koreaLocalTime(epoch: number) {
  return new Date(epoch + 9 * 60 * 60 * 1000).toISOString().slice(0, 19);
}

export function DayStudyTimeline({segments, photoTarget}: {segments: readonly ReportDaySegment[]; photoTarget?: StudentTarget}) {
  const [selection, select] = useState<{segment: ReportDaySegment; at: string}>();
  const [outsideHours, setOutsideHours] = useState(false);
  const photo = useRemotePhoto();
  const observedSegments = segments.filter(segment => segment.observations?.length);

  function requestPhoto(segment: ReportDaySegment, at: string) {
    if (!photoTarget || !segment.photo || !segment.observations?.length) return;
    const {facilityId, studentId, serviceDate, reportId, revision} = photoTarget;
    void photo.open({kind: "observation", facilityId, studentId, serviceDate, reportId, revision, segment: segment.index, at});
  }

  function selectSegment(segment: ReportDaySegment, at: string) {
    setOutsideHours(false);
    select({segment, at});
    if (photoTarget && segment.photo && segment.observations?.length) requestPhoto(segment, at);
    else photo.close();
  }
  const [wholeDay, setWholeDay] = useState(false);
  if (!segments.length) return <p>이날은 표시할 시간대별 관찰이 없습니다.</p>;
  const first = Date.parse(segments[0]!.start), end = Date.parse(segments.at(-1)!.end);
  const tracks = observationTracks(segments);
  const canExpand = tracks.length > 0 && (tracks.length > 1 || tracks[0]!.length !== segments.length);
  const expanded = wholeDay || !canExpand;
  const rows = expanded ? [segments] : tracks;
  function chooseTime(value: string) {
    photo.close();
    if (!value) { setOutsideHours(false); select(undefined); return; }
    const at = Date.parse(value + "+09:00");
    const segment = segments.find(part => at >= Date.parse(part.start) && at < Date.parse(part.end));
    setOutsideHours(!segment);
    if (segment && !rows.some(row => row.includes(segment))) setWholeDay(true);
    select(segment && {segment, at: new Date(at).toISOString()});
  }
  function segmentName(segment: ReportDaySegment) {
    const start = Date.parse(segment.start), end = Date.parse(segment.end);
    const format = end - start < 60_000 ? selectedClock : clock;
    const actions = segment.observations?.map(reason => reasons[reason]).join(" · ");
    const description = actions ? `${actions} 관찰${segment.status === "attention" ? " · 교사 확인 필요" : ""}`
      : segment.reason ? reasons[segment.reason] : labels[segment.status];
    return `${format.format(start)}–${format.format(end)} ${description}`;
  }
  return <section aria-label="하루 학습 타임라인" className="study-day-timeline">
    <div className="report-timeline-head">
      <h4>하루 학습 타임라인</h4>
      {canExpand && <button type="button" className="report-toggle"
        onClick={() => setWholeDay(!wholeDay)}>{wholeDay ? "학습 구간만 보기" : "운영일 전체 보기"}</button>}
    </div>
    {rows.map((row, index) => {
      const from = Date.parse(row[0]!.start), to = Date.parse(row.at(-1)!.end);
      const duration = to - from;
      const shown = new Set(row.flatMap(part => part.observations ?? []));
      const tickFormat = duration < 5 * 60_000 ? selectedClock : clock;
      return <div key={row[0]!.index} className="study-day-row">
        <div className="study-track-heading">
          <b>{expanded ? "운영일 전체" : `학습 ${index + 1}`}</b>
          {shown.size > 0 && <span>{[...shown].map(reason => reasons[reason]).join(" · ")} 관찰</span>}
        </div>
        <div className="study-day-track" role="group" aria-label={`${selectedClock.format(from)}부터 시간대별 학습 관찰`}>
          {row.map(segment => {
            const start = Date.parse(segment.start), length = Date.parse(segment.end) - start;
            const color = segment.observations?.length && segment.status !== "attention" ? "observed" : segment.status;
            return <button type="button" key={segment.index}
              className={`study-segment study-segment-${color}`}
              style={{width: `${100 * length / duration}%`}}
              aria-label={segmentName(segment)} title={segmentName(segment)}
              aria-pressed={selection?.segment.index === segment.index}
              onClick={event => {
                const bounds = event.currentTarget.getBoundingClientRect();
                const offset = event.detail === 0 || !bounds.width ? 0.5 : (event.clientX - bounds.left) / bounds.width;
                const at = new Date(start + Math.min(length - 1, Math.max(0, Math.floor(length * offset)))).toISOString();
                selectSegment(segment, at);
              }}/>;
          })}
        </div>
        <div className="study-day-ruler">
          <span>{selectedClock.format(from)}</span>
          <span>{tickFormat.format(from + duration / 2)}</span>
          <span>{selectedClock.format(to)}</span>
        </div>
      </div>;
    })}
    <ul className="study-day-legend">
      {Object.entries(labels).map(([status, label]) =>
        <li key={status}><span aria-hidden="true" className={`study-segment study-segment-${status}`}/>{label}</li>)}
    </ul>
    {outsideHours && <p role="status">이 시각은 보고서의 운영 시간 밖입니다.</p>}
    {selection && <div className="study-day-selection" onLoadCapture={event => {
      if (event.target instanceof HTMLImageElement) event.target.scrollIntoView({block: "nearest"});
    }}>
      <p><strong>{segmentName(selection.segment)}</strong> · 선택 시각 <time dateTime={selection.at}>
        {selectedClock.format(Date.parse(selection.at))}
      </time></p>
      {photoTarget && selection.segment.observations?.length ? selection.segment.photo ?
        <RemotePhotoPreview state={photo.state} close={photo.close} open={() => requestPhoto(selection.segment, selection.at)}/>
        : <p>이 구간에 연결된 촬영 기록이 없습니다.</p> : null}
    </div>}
    <p className="study-day-hint">
      {photoTarget && observedSegments.some(part => part.photo) && "행동이 관찰된 구간을 누르면 해당 시각과 가장 가까운 사진 한 장을 볼 수 있어요. "}
      사진 사이에 행동이 계속됐는지는 알 수 없어요.
    </p>
    <details className="report-time-picker">
      <summary>시각으로 찾기</summary>
      <label className="study-day-time">
        시각으로 찾기 (한국 시간) <input type="datetime-local" step="1"
          min={koreaLocalTime(first)} max={koreaLocalTime(end - 1)}
          onChange={event => chooseTime(event.target.value)}/>
      </label>
    </details>
    {observedSegments.length > 0 && <details className="study-day-observations">
      <summary>행동 관찰 구간 {observedSegments.length}개</summary>
      <ul>{observedSegments.map(segment =>
        <li key={segment.index}><button type="button" onClick={() => selectSegment(segment, segment.start)}
          aria-pressed={selection?.segment.index === segment.index}>
          <time>{selectedClock.format(Date.parse(segment.start))}–{selectedClock.format(Date.parse(segment.end))}</time>
          <span>{segment.observations?.map(reason => reasons[reason]).join(" · ")} 관찰{segment.status === "attention" && " · 교사 확인 필요"}</span>
          {photoTarget && segment.photo && <span className="report-open-photo">사진 보기</span>}
        </button></li>)}</ul>
    </details>}
  </section>;
}
