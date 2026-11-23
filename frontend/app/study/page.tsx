import styles from "./study.module.css";

/** Actual login/device provider mounts StudentStudyPanel after authoritative identity is resolved. */
export default function StudyPage() {
  return (
    <main className={styles.shell}>
      <a href="/" className={styles.brand}>러너스 하이</a>
      <header className={styles.header}>
        <p className={styles.eyebrow}>나의 학습</p>
        <h1>학습을 시작할 준비</h1>
      </header>
      <section className={styles.panel} aria-labelledby="study-connect-title">
        <span className={styles.badge}>로그인 필요</span>
        <h2 id="study-connect-title">로그인 후 학습을 시작할 수 있습니다.</h2>
        <p>학생 계정과 기기 연결이 준비되면 학습 시작·일시정지·재개·종료를 이용할 수 있습니다.</p>
        <p className={styles.lastConfirmed}>현재 접속 기능을 준비하고 있습니다.</p>
      </section>
    </main>
  );
}
