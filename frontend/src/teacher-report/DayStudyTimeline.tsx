import type { ReportDaySegment } from "@runners-high/contracts";
import { useState } from "react";
import { RemotePhotoView } from "../photo-relay/RemotePhotoButton.tsx";
import type { StudentTarget } from "./contract.ts";

const labels = {
  normal: "학습 단서 확인",
  attention: "교사 확인 필요",
  inactive: "학습 전후·휴식",
  unknown: "판단 보류·자료 부족",
};
const reasons = {
  absence_observed: "자리비움",
  phone_interaction_observed: "휴대전화 사용",
  desk_resting_observed: "엎드린 모습",
};
const clock = new Intl.DateTimeFormat("ko-KR", {timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit", hourCycle: "h23"});
const selectedClock = new Intl.DateTimeFormat("ko-KR", {timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit",
  second: "2-digit", hourCycle: "h23"});

function koreaLocalTime(epoch: number) {
  return new Date(epoch + 9 * 60 * 60 * 1000).toISOString().slice(0, 19);
}

export function DayStudyTimeline({segments, target}: {segments: readonly ReportDaySegment[]; target?: StudentTarget}) {
  const [selection, select] = useState<{segment: ReportDaySegment; at: string}>();
  const [outsideHours, setOutsideHours] = useState(false);
  const first = Date.parse(segments[0]!.start), end = Date.parse(segments.at(-1)!.end), duration = end - first;
  const ticks = Array.from({length: 5}, (_, i) => first + (duration * i) / 4);
  function chooseTime(value: string) {
    if (!value) { setOutsideHours(false); select(undefined); return; }
    const at = Date.parse(value + "+09:00");
    const segment = segments.find(part => at >= Date.parse(part.start) && at < Date.parse(part.end));
    setOutsideHours(!segment);
    select(segment && {segment, at: new Date(at).toISOString()});
  }
  function segmentName(segment: ReportDaySegment) {
    const start = Date.parse(segment.start), end = Date.parse(segment.end);
    const format = end - start < 60_000 ? selectedClock : clock;
    return `${format.format(start)}–${format.format(end)} ${segment.reason ? reasons[segment.reason] : labels[segment.status]}`;
  }
  return <section aria-label="하루 학습 타임라인" className="study-day-timeline">
    <h4>하루 학습 타임라인</h4>
    <p className="study-day-hint">구간을 선택하면 관찰 내용과 근거 사진 열람 상태를 확인할 수 있습니다.</p>
    <ul className="study-day-legend">
      {Object.entries(labels).map(([status, label]) =>
        <li key={status}><span aria-hidden="true" className={`study-segment study-segment-${status}`}/>{label}</li>)}
    </ul>
    <div className="study-day-track" aria-label="시간대별 학습 관찰">
      {segments.map(segment => {
        const start = Date.parse(segment.start), length = Date.parse(segment.end) - start;
        return <button type="button" key={segment.index}
          className={`study-segment study-segment-${segment.status}`}
          style={{width: `${100 * length / duration}%`}}
          aria-label={segmentName(segment)} title={segmentName(segment)}
          aria-pressed={selection?.segment.index === segment.index}
          onClick={event => {
            const bounds = event.currentTarget.getBoundingClientRect();
            const offset = event.detail === 0 || !bounds.width ? 0.5 : (event.clientX - bounds.left) / bounds.width;
            const at = new Date(start + Math.min(length - 1, Math.max(0, Math.floor(length * offset)))).toISOString();
            setOutsideHours(false);
            select({segment, at});
          }}/>;
      })}
    </div>
    <div className="study-day-ruler" aria-hidden="true">{ticks.map(at => <span key={at}>{clock.format(at)}</span>)}</div>
    <label className="study-day-time">
      시각으로 찾기 (한국 시간) <input type="datetime-local" step="1"
        min={koreaLocalTime(first)} max={koreaLocalTime(end - 1)}
        onChange={event => chooseTime(event.target.value)}/>
    </label>
    {outsideHours && <p role="status">이 시각은 보고서의 운영 시간 밖입니다.</p>}
    {selection && <div className="study-day-selection">
      <p><strong>{segmentName(selection.segment)}</strong> · 선택 시각 <time dateTime={selection.at}>
        {selectedClock.format(Date.parse(selection.at))}
      </time></p>
      {target && (!selection.segment.photo
        ? <p>이 구간에 요청할 촬영 기록이 없습니다.</p>
        : Date.parse(selection.segment.end) + 7 * 86_400_000 <= Date.now()
          ? <p>사진 보관 기간이 지났습니다.</p>
          : <RemotePhotoView selection={{...target, kind: "timeline", segment: selection.segment.index, at: selection.at}}/>)}
    </div>}
  </section>;
}
