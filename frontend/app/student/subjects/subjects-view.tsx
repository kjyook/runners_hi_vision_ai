"use client";

import { formatDuration, formatPercent, monthOf } from "../../../lib/student-nav/view";
import styles from "../nav.module.css";
import { useStudent } from "../student-shell";
import { Card, cx, EstimateNote, LoadView, Placeholder, useLoad } from "../ui";

/**
 * 고교 선택과목 추천(SPEC-017 WI-10). 학교 개설 과목·진로↔과목 연계표가 아직 제공되지 않아(Q-05) 추천은 비활성이다.
 * 지금 있는 실제 데이터(과목별 학습 행동 지표)만 보조 지표로 보여 준다. 과목명·추천 결과를 임의로 만들지 않는다.
 */
export function SubjectsView() {
  const { api, today } = useStudent();
  const [load, reload] = useLoad(() => api.monthly(monthOf(today)), [api, today]);
  return (
    <>
      <EstimateNote>선택과목 추천은 현재의 학습 데이터와 희망 진로를 바탕으로 한 참고 지표예요. 과목 선택을 강제하지 않으며, 최종 선택은 학생·보호자·학교가 함께 정해요.</EstimateNote>
      <div className={styles.grid3}>
        <Card title="과목별 학습 행동" className={styles.span2} extra={<span className={cx(styles.small, styles.muted)}>이번 달 · 보조 지표</span>}>
          <LoadView load={load} onRetry={reload}>
            {(r) => r.subjects.length === 0 ? <Placeholder>과목을 지정한 학습 기록이 없어요.</Placeholder> : (
              <div className={styles.tableWrap}>
                <table className={styles.table}>
                  <thead><tr><th>과목</th><th className={styles.num}>순공시간</th><th className={styles.num}>비율</th><th>몰입률(AI 추정)</th><th>흥미(자기보고)</th><th>성취</th></tr></thead>
                  <tbody>
                    {r.subjects.map((s) => (
                      <tr key={s.subjectId ?? "none"}>
                        <td>{s.name ?? "과목 미지정"}</td>
                        <td className={styles.num}>{formatDuration(s.netStudySeconds)}</td>
                        <td className={styles.num}>{formatPercent(s.share)}</td>
                        <td>
                          <div className={styles.row} style={{ flexWrap: "nowrap" }}>
                            <span className={styles.bar} style={{ flex: 1, minWidth: 60 }}><span style={{ width: `${(s.focusRate ?? 0) * 100}%`, background: "#3e7bfa" }} /></span>
                            <span className={styles.num}>{formatPercent(s.focusRate)}</span>
                          </div>
                        </td>
                        <td className={styles.muted}>입력 전</td>
                        <td className={styles.muted}>입력 전</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </LoadView>
          <p className={cx(styles.small, styles.muted)}>몰입률은 난이도·컨디션의 영향을 받는 보조 지표예요. 흥미는 웹캠으로 판단하지 않고 직접 입력한 값만 써요.</p>
        </Card>
        <Card title="진로 기반 추천" extra={<span className={cx(styles.badge, styles["b-REVIEW"])}>준비 중</span>}>
          <p>학교 개설 과목과 진로별 과목 연계 자료가 제공되면 추천 과목 2~3개와 과목 조합 경로를 보여 드려요.</p>
          <ul className={cx(styles.small, styles.muted)} style={{ paddingLeft: 18, display: "grid", gap: 6 }}>
            <li>진로 연계 · 흥미(자기보고) · 성취 · 학습 몰입(보조)을 따로 보여 줘요.</li>
            <li>후보가 부족하면 억지로 채우지 않아요.</li>
            <li>점수는 "적합 점수(참고)"로 표시하고 확률처럼 표현하지 않아요.</li>
          </ul>
        </Card>
      </div>
    </>
  );
}
