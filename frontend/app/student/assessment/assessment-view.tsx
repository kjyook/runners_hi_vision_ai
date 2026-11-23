"use client";

import styles from "../nav.module.css";
import { Card, cx, EstimateNote } from "../ui";

/**
 * 학습 성향 진단(SPEC-017 WI-09). 문항·채점표가 아직 제공되지 않아(Q-04 "나중에 제공") 진단을 열지 않는다.
 * 임의 문항·가짜 결과를 보여 주지 않는다.
 */
export function AssessmentView() {
  return (
    <div className={styles.grid2}>
      <Card title="학습 성향 진단" extra={<span className={cx(styles.badge, styles["b-REVIEW"])}>준비 중</span>}>
        <p>진단 문항이 준비되면 여기에서 4지선다형 문항에 답하고 결과를 볼 수 있어요.</p>
        <ul className={cx(styles.small, styles.muted)} style={{ paddingLeft: 18, display: "grid", gap: 6 }}>
          <li>결과는 상위 성향 3가지(예: 문제 해결형·자기주도형·탐구형)를 비율로 보여 줘요.</li>
          <li>문항과 채점표에는 버전을 붙여 저장해, 나중에 문항이 바뀌어도 이전 결과를 그대로 볼 수 있어요.</li>
          <li>진단 결과는 나만 볼 수 있고 감독관에게 보이지 않아요.</li>
        </ul>
        <EstimateNote>문항·채점표 자료가 제공되면 활성화돼요. 지금은 임의 문항을 만들지 않았어요.</EstimateNote>
      </Card>
      <Card title="진단 결과">
        <p className={styles.placeholder}>아직 진단 결과가 없어요.</p>
      </Card>
    </div>
  );
}
