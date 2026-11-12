"use client";

import { CATEGORY_KEYS } from "@runners-high/contracts";
import type { BehaviorProgress, LatestObservation, StudentDetailResponse, StudentStatus } from "@runners-high/contracts";
import { useCallback, useEffect, useState } from "react";
import type { SupervisorApi } from "../../lib/supervisor/api";
import { formatConfidence, formatDuration, formatKstDateTime, formatKstTime, formatScore } from "../../lib/supervisor/format";
import { CATEGORY_KEY_LABEL, CATEGORY_LABEL, OBSERVATION_LABEL, REASON_LABEL, SESSION_LABEL, STATUS_CATEGORY } from "../../lib/supervisor/labels";
import { groupKey } from "../../lib/supervisor/store";
import { AuthImage, EvidenceImage } from "./evidence-image";
import styles from "./supervisor.module.css";
import { cx, Placeholder, StatusBadge } from "./ui";

const DETAIL_REFRESH_MS = 20_000;

/** 결론 문장: 서버가 준 분류·사유·지속 시간을 문장으로 옮긴다(규칙을 다시 계산하지 않음). */
function conclusion(s: StudentStatus): string {
  if (s.sessionState !== "ACTIVE" || !s.category) return `${SESSION_LABEL[s.sessionState]} — 분류·판정하지 않습니다.`;
  const reason = s.reason ? REASON_LABEL[s.reason] : "추적 행동";
  switch (s.category) {
    case "NON_FOCUSED":
      return `${reason} 상태가 ${formatDuration(s.durationSeconds)} 지속되어 비몰입으로 추정됩니다. 확인이 필요합니다.`;
    case "CHECK_NEEDED":
      return s.checkReason === "CAMERA_OR_CONNECTION"
        ? "카메라 분석 불가 또는 수신 끊김으로 판정을 보류했습니다. 카메라·연결 상태를 확인하세요."
        : `${reason} 상태가 ${formatDuration(s.durationSeconds)} 이어지고 있습니다(의심). 아직 알림은 없습니다.`;
    case "FOCUSED":
      return "기준 시간을 넘긴 행동이 없습니다. 실제 몰입을 확정하는 의미는 아닙니다.";
  }
}

export function StudentDetail({ api, student, revision, onClose }: {
  api: SupervisorApi;
  student: StudentStatus;
  /** 목록의 이 학생 데이터가 바뀌면 바뀌는 값 → 상세를 다시 받는다 */
  revision: number;
  onClose: () => void;
}) {
  const [detail, setDetail] = useState<StudentDetailResponse | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      setDetail(await api.student(student.studentId));
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : "상세 정보를 불러오지 못했습니다.");
    }
  }, [api, student.studentId]);

  useEffect(() => {
    void load();
    const t = setInterval(() => void load(), DETAIL_REFRESH_MS);
    return () => clearInterval(t);
  }, [load, revision]);

  const current = detail?.student ?? student;
  const key = groupKey(current);

  return (
    <aside className={cx(styles.panel, styles.detail)} aria-label={`${current.name} 상세`}>
      <div className={styles.detailHead}>
        <div>
          <h2>
            {current.name}
            {current.seatLabel && <span className={styles.seat}>{current.seatLabel}</span>}
            <StatusBadge status={key} />
          </h2>
          <p className={styles.muted}>
            {current.statusChangedAt && key !== "INACTIVE"
              ? `${formatKstTime(current.statusChangedAt)}부터 ${CATEGORY_LABEL[key]}`
              : SESSION_LABEL[current.sessionState]}
          </p>
        </div>
        <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={onClose} aria-label="상세 닫기">닫기</button>
      </div>

      <section className={cx(styles.conclusion, styles[`conclusion-${key}`])}>
        <h3 className={styles.srOnly}>결론</h3>
        <StatusBadge status={key} />
        <p>{conclusion(current)}</p>
      </section>

      <section className={styles.section}>
        <h3>1. 현재 정보</h3>
        <dl className={styles.facts}>
          <div><dt>주된 사유</dt><dd>{current.reason ? REASON_LABEL[current.reason] : "-"}</dd></div>
          <div><dt>지속 시간</dt><dd>{formatDuration(current.durationSeconds)}</dd></div>
          <div><dt>세션</dt><dd>{SESSION_LABEL[current.sessionState]}</dd></div>
          <div><dt>비몰입도 점수</dt><dd>{formatScore(current.nonFocusScore)}</dd></div>
        </dl>
      </section>

      {error && <Placeholder error>{error}</Placeholder>}
      {!detail && !error && <Placeholder>상세 정보를 불러오는 중…</Placeholder>}

      {detail && (
        <>
          <section className={styles.section}>
            <h3>2. 마지막 저장 이미지</h3>
            <p className={styles.muted}>평소(행동이 감지되지 않은) 프레임은 이미지 없이 분석 결과만 받습니다. 아래 사진은 행동이 감지되었을 때 저장된 마지막 이미지입니다.</p>
            {detail.latestImage ? (
              <div className={styles.liveImage}>
                <AuthImage
                  api={api}
                  url={detail.latestImage.url}
                  alt={`${current.name} 마지막 저장 이미지`}
                  caption={`${formatKstTime(detail.latestImage.capturedAt)} 캡처`}
                />
              </div>
            ) : (
              <p className={styles.muted}>이 학습 세션에서 저장된 이미지가 없습니다(행동이 감지된 프레임이 없음).</p>
            )}
            <ObservationTable observation={detail.latestObservation} />
          </section>

          <section className={styles.section}>
            <h3>3. 행동별 진행</h3>
            {detail.behaviors.length === 0 ? (
              <p className={styles.muted}>추적 중인 행동이 없습니다.</p>
            ) : (
              <ul className={styles.progressList}>
                {detail.behaviors.map((b) => <ProgressRow key={b.behavior} progress={b} />)}
              </ul>
            )}
          </section>

          <section className={styles.section}>
            <h3>4. 비몰입 이력과 근거 이미지</h3>
            {detail.recentEvents.length === 0 ? (
              <p className={styles.muted}>비몰입 이력이 없습니다.</p>
            ) : (
              <ul className={styles.events}>
                {detail.recentEvents.map((e, index) => (
                  <li key={e.eventId} className={styles.event}>
                    <div className={styles.eventHead}>
                      <span className={styles.reasonChip}>{REASON_LABEL[e.reason]}</span>
                      <span>{formatKstDateTime(e.confirmedAt)} 확정</span>
                      <span className={styles.muted}>
                        {e.endedAt ? `${formatKstTime(e.endedAt)} 해제` : "진행 중"}
                        {e.alertId !== null && (e.acknowledged ? " · 알림 확인됨" : " · 알림 미확인")}
                      </span>
                    </div>
                    {e.images.length === 0 ? (
                      <p className={cx(styles.muted, styles.small)}>연결된 이미지 참조가 없습니다.</p>
                    ) : index < 3 ? (
                      <div className={styles.images}>
                        {e.images.map((img) => <EvidenceImage key={img.selectionType} api={api} image={img} studentName={current.name} />)}
                      </div>
                    ) : (
                      <p className={cx(styles.muted, styles.small)}>근거 이미지 {e.images.length}장</p>
                    )}
                  </li>
                ))}
              </ul>
            )}
          </section>

          <section className={styles.section}>
            <h3>5. 판정 기준(제안값)</h3>
            <table className={cx(styles.table, styles.tableCompact)}>
              <thead><tr><th scope="col">행동</th><th scope="col">확인 필요(의심)</th><th scope="col">비몰입</th></tr></thead>
              <tbody>
                {detail.thresholds.map((t) => (
                  <tr key={t.behavior}>
                    <td>{REASON_LABEL[t.behavior]}</td>
                    <td>{t.suspectAfterSeconds === null ? "전환 없음" : `${formatDuration(t.suspectAfterSeconds)} 지속`}</td>
                    <td>{t.nonFocusAfterSeconds === null ? "단독 전환 없음" : `${formatDuration(t.nonFocusAfterSeconds)} 지속`}</td>
                  </tr>
                ))}
              </tbody>
            </table>
            <p className={styles.notice}>
              지속 시간은 캡처 시각 기준이며 정상 프레임 1장은 일시 미검출로 보고 2장 연속이면 구간을 끝냅니다.
              카메라 분석 불가·수신 끊김도 확인 필요로 분류하지만 비몰입으로 보지 않습니다.
              자리·엎드림·휴대폰·고개 숙임·손 보임 5개 관찰만으로 모든 상황을 판별할 수 없으며, 결과는 감독관 확인을 돕는 AI 추정이고 자동 제재에 쓰지 않습니다.
            </p>
          </section>
        </>
      )}
    </aside>
  );
}

function ProgressRow({ progress: p }: { progress: BehaviorProgress }) {
  const level = STATUS_CATEGORY[p.level];
  const max = Math.max(p.nonFocusAfterSeconds ?? p.suspectAfterSeconds ?? p.durationSeconds, p.durationSeconds, 1);
  const pct = (v: number) => `${Math.min(100, (v / max) * 100)}%`;
  return (
    <li className={styles.progressRow}>
      <span className={styles.progressLabel}>{REASON_LABEL[p.behavior]}</span>
      <StatusBadge status={level} size="sm" />
      <span
        className={styles.progressTrack}
        role="meter"
        aria-label={`${REASON_LABEL[p.behavior]} 지속 시간`}
        aria-valuemin={0}
        aria-valuemax={max}
        aria-valuenow={p.durationSeconds}
        aria-valuetext={formatDuration(p.durationSeconds)}
      >
        <span className={cx(styles.progressFill, styles[`fill-${level}`])} style={{ width: pct(p.durationSeconds) }} />
        {p.suspectAfterSeconds !== null && <span className={styles.progressMark} style={{ left: pct(p.suspectAfterSeconds) }} />}
        {p.nonFocusAfterSeconds !== null && <span className={styles.progressMark} style={{ left: `calc(${pct(p.nonFocusAfterSeconds)} - 2px)` }} />}
      </span>
      <span className={styles.progressNote}>
        {formatDuration(p.durationSeconds)} 지속 ({formatKstTime(p.startedAt)} 최초 감지)
        {" · "}기준: 확인 필요 {p.suspectAfterSeconds === null ? "없음" : formatDuration(p.suspectAfterSeconds)}
        {" / "}비몰입 {p.nonFocusAfterSeconds === null ? "없음" : formatDuration(p.nonFocusAfterSeconds)}
        {p.inGrace && " · 1장 미검출(구간 유지 중)"}
      </span>
    </li>
  );
}

/** 가장 최근 프레임의 AI 분석값과 신뢰값(SPEC-003 v2). 신뢰값은 판정에 쓰지 않고 참고로만 보여 준다. */
function ObservationTable({ observation }: { observation: LatestObservation | null | undefined }) {
  if (!observation) return null;
  if (!observation.categories) {
    return <p className={styles.muted}>최근 프레임은 분석할 수 없었습니다(카메라·분석 오류).</p>;
  }
  const categories = observation.categories;
  return (
    <div className={styles.tableWrap}>
      <table className={cx(styles.table, styles.tableCompact)}>
        <caption className={styles.muted}>{formatKstTime(observation.capturedAt)} 캡처의 AI 분석값 · 신뢰값은 판정에 쓰지 않습니다</caption>
        <thead>
          <tr><th scope="col">항목</th><th scope="col">값</th><th scope="col">신뢰값</th></tr>
        </thead>
        <tbody>
          {CATEGORY_KEYS.map((key) => (
            <tr key={key}>
              <td>{CATEGORY_KEY_LABEL[key]}</td>
              <td>{OBSERVATION_LABEL[categories[key].value]}</td>
              <td>{formatConfidence(categories[key].confidence)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
