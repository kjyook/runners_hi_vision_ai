import { VISION_AXES, type VisionAxis } from "@runners-high/contracts";
import type { EvaluationRatio, VisionEvaluationSummary } from "../../lib/vision/evaluation";
import styles from "./vision-lab.module.css";

const AXIS_LABELS: Record<VisionAxis, string> = { person_visible: "사람 보임", head_down: "머리 숙임", phone_interaction: "휴대전화 상호작용", reading_or_writing: "읽기·필기" };
const QUALITY_LABELS = { complete: "참고 축 집계 가능", incomplete: "실행 미완료", not_evaluated: "미평가", excluded: "평가 제외", invalid: "조건 확인 필요" };
function ratioText(ratio: EvaluationRatio): string {
  return ratio.value === null ? `N/A · ${ratio.reason}` : `${(ratio.value * 100).toFixed(1)}% (${ratio.numerator}/${ratio.denominator})`;
}
function latencyText(value: number | null): string { return value === null ? "미측정" : `${value.toFixed(1)} ms`; }

export default function VisionComparison({ summary }: { summary: VisionEvaluationSummary }) {
  return <section className={styles.panel} aria-labelledby="comparison-heading">
    <div className={styles.sectionHeading}><h2 id="comparison-heading">4. 비교 요약</h2><span>고유 사진 {summary.dataset.sampleN}장 · 학생 서비스 품질 미측정</span></div>
    <p className={styles.small}>반복 실행은 같은 사진의 재실행입니다. 지연은 워밍업을 제외한 실제 성공 측정만 사용하며 실패·미시작 수를 함께 표시합니다. 정답이 없는 축은 점수를 만들지 않습니다.</p>
    <p className={styles.batch}>제공된 축 정답 {summary.dataset.labelMetadata.availableLabelN}/{summary.dataset.labelMetadata.totalLabelSlots} · 출력 전 사람의 네 축 검토 기록 {summary.dataset.labelMetadata.fullHumanBeforeOutputN}장{summary.dataset.splitLeakage && " · 그룹/사진 분할 충돌"}</p>
    <div className={styles.tableWrap}><table data-testid="vision-comparison-table"><thead><tr><th>후보 / 구간</th><th>프로파일</th><th>고유 사진 / 회차</th><th>예정 / 시도 / 미시작</th><th>성공 / 실패</th><th>추론 성공 N</th><th>추론 p50 / p95</th><th>품질 상태</th></tr></thead><tbody>
      {summary.batches.flatMap((batch) => batch.latencyByCondition.map((group, index) => <tr key={`${batch.batchId}-${index}`}><td>{batch.adapterId}<small>{batch.source} · {batch.phase}</small></td><td>{group.condition.profileVersion ?? "미기록"}<small>{group.condition.runtime?.device ?? "미기록"} · {group.condition.runtime?.dtype ?? "미기록"}</small></td><td>{batch.sampleN}장 / {group.repetitionIndices.join(", ")}회차</td><td>{group.plannedRunN ?? "조건 혼합"} / {group.attemptN} / {group.notAttemptedN ?? "미확정"}</td><td>{group.statusCounts.ok} / {group.failureN}<small>취소 {group.cancelledN} · 시간 초과 {group.timeoutN}</small></td><td>{group.timings.inferenceMs.n}</td><td>{latencyText(group.timings.inferenceMs.p50)} / {latencyText(group.timings.inferenceMs.p95)}<small>{group.timings.inferenceMs.reason}</small></td><td>{QUALITY_LABELS[batch.rounds[0]?.quality.status ?? "not_evaluated"]}<small>{batch.rounds[0]?.quality.reason ?? ""}</small></td></tr>))}
    </tbody></table></div>
    {!summary.batches.length && <p className={styles.empty}>실행 묶음이 아직 없습니다. 준비 실패 기록도 모델 준비 결과에 남습니다.</p>}
    {summary.batches.map((batch) => <details key={batch.batchId}><summary>{batch.adapterId} · {batch.source}/{batch.phase} · 회차별 정답·보류·오류 근거</summary>
      <p className={styles.small}>출력 전 사람의 네 축 검토 기록 {batch.labelMetadata.fullHumanBeforeOutputN}/{batch.sampleN}장. 부분 출처 정답은 학생 서비스 정확도를 입증하지 않습니다.</p>
      <div className={styles.tableWrap}><table><thead><tr><th>회차 / 상태</th><th>관찰 축</th><th>정답 yes/no/unknown / 없음</th><th>답변 coverage</th><th>전체 일치 / 조건부 일치</th><th>precision / recall / F1</th><th>보류 / 미지원 / 오류</th></tr></thead><tbody>{batch.rounds.flatMap((round) => VISION_AXES.map((axis) => { const result = round.quality.axes[axis]; return <tr key={`${round.repetitionIndex}-${axis}`}><td>{round.repetitionIndex}회차 · {round.role}<small>{QUALITY_LABELS[round.quality.status]} · {round.quality.reason}</small></td><td>{AXIS_LABELS[axis]}</td><td>{result.truthN.yes}/{result.truthN.no}/{result.truthN.unknown} / {result.missingLabelN}</td><td>{ratioText(result.coverage)}</td><td>{ratioText(result.overallAgreement)}<small>{ratioText(result.conditionalAgreement)}</small></td><td>{ratioText(result.precision)}<small>{ratioText(result.recall)} / {ratioText(result.f1)}</small></td><td>{result.unknownAttemptN} / {result.unsupportedAttemptN} / {result.errorAttemptN}</td></tr>; }))}</tbody></table></div>
      <pre>{JSON.stringify({ conditions: batch.conditions, repeatability: batch.repeatability, rounds: batch.rounds.map((round) => ({ repetitionIndex: round.repetitionIndex, executionComplete: round.executionComplete, notAttemptedN: round.notAttemptedN, statusCounts: round.statusCounts, confusion: Object.fromEntries(VISION_AXES.map((axis) => [axis, round.quality.axes[axis].confusion])) })) }, null, 2)}</pre>
    </details>)}
    <p className={styles.small}>p50/p95는 (N−1)×p 선형 보간입니다. 작은 N의 지연은 참고값입니다. 태블릿·총 RAM·GPU 메모리·장시간 배터리·발열은 별도 측정이 필요합니다.</p>
  </section>;
}
