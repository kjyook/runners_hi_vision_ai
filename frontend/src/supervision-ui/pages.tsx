import type { LoginSessionView } from "@runners-high/contracts";
import { TeacherReportWorkspace } from "../teacher-report/workspace";
import { RosterWorkspace } from "../roster/workspace";
import styles from "./supervisor.module.css";
import { cx, Placeholder } from "./ui";
import { useSupervision } from "./shell";

/** 학생별 종료 보고와 이전 학습관 발행본을 감독관 화면에서 조회한다. */
export function DailyReportPage({ session }: { session: LoginSessionView }) {
  return (
    <section className={styles.card} aria-labelledby="daily-title">
      <div className={styles.cardHead}><h2 id="daily-title">일일 보고</h2></div>
      <p className={cx(styles.muted, styles.small)}>학습 보고와 관리 후보는 15분 단위 관찰을 기준으로 집계합니다.</p>
      <TeacherReportWorkspace session={session} />
    </section>
  );
}

export function AnalysisPage() {
  return <section className={styles.card}><Placeholder>학습 현황 분석은 준비 중입니다. 학생별 리포트는 대시보드의 '학생 리포트' 탭에서 볼 수 있습니다.</Placeholder></section>;
}

/** 설정: 실시간 판정 기준 안내와 (관리자) 계정 관리 */
export function SettingsPage({ session, onRelogin }: { session: LoginSessionView; onRelogin: () => void }) {
  const { role } = useSupervision();
  return (
    <>
      <section className={styles.card}>
        <div className={styles.cardHead}><h2>판정 기준</h2></div>
        <table className={styles.facts}>
          <tbody>
            <tr><td>실시간 상태·알림</td><td>행동 지속 시간: 이탈 2분 의심·5분 비몰입, 엎드림·폰 1분 의심·3분 비몰입, 같은 알림 10분 쿨다운</td></tr>
            <tr><td>하루 보고·관리 후보</td><td>15분 구간 기준(팀 일일 보고)</td></tr>
            <tr><td>수치 이름</td><td>몰입 관찰 비율(AI 추정) — 측정 비율이 낮으면 "-"</td></tr>
            <tr><td>갱신</td><td>학생 기기 1분 보고, 화면 15초 조회</td></tr>
          </tbody>
        </table>
      </section>
      {role === "facility_admin" && (
        <section className={styles.card} style={{ marginTop: 16 }}>
          <div className={styles.cardHead}><h2>계정·명부 관리</h2></div>
          <RosterWorkspace key={session.accountId} session={session} onRelogin={onRelogin} />
        </section>
      )}
    </>
  );
}
