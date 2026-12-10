import { useEffect, useRef, useState, useSyncExternalStore, type FormEvent } from "react";
import { AuthController, type AuthSnapshot } from "./auth/controller";
import { createAuthTransport } from "./auth/transport";
import { RosterWorkspace } from "./roster/workspace";
import { TeacherReportWorkspace } from "./teacher-report/workspace";
import { TeacherObservationsWorkspace } from "./teacher-observations/workspace";
import { StudyWorkspaceController } from "./study/controller";
import { StudentStudyWorkspace } from "./study/workspace";
import { PhotoRetentionController } from "./capture/retention-controller";
import { StudentCaptureWorkspace } from "./capture/workspace";
import type { ResumeCaptureAfterRejectedEnd } from "./capture/workspace-controller";
import type { LoginSessionView, ServiceRole } from "@runners-high/contracts";
import { SupervisionApp } from "./supervision-ui/app";
import { StudentApp } from "./student-ui/app";
import { navigate } from "./ui/router";
import { resetCsrf } from "./ui/http";

const roleNames: Record<ServiceRole, string> = { student: "학생", teacher: "선생님", facility_admin: "학습관 관리자" };
const messages: Record<string, string> = {
  invalid_input: "발급받은 아이디와 비밀번호를 입력해 주세요.",
  invalid_credentials: "아이디 또는 비밀번호를 확인해 주세요.",
  unauthenticated: "로그인 상태를 확인할 수 없습니다. 다시 로그인해 주세요.",
  csrf_rejected: "로그인 요청을 확인하지 못했습니다. 다시 시도해 주세요.",
  too_many_attempts: "로그인 시도가 많습니다. 잠시 후 다시 시도해 주세요.",
  temporarily_unavailable: "지금은 서비스에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.",
  invalid_response: "로그인 정보를 확인하지 못했습니다. 다시 시도해 주세요.",
  network_error: "연결이 원활하지 않습니다. 인터넷 연결을 확인해 주세요.",
  timeout: "응답이 늦어지고 있습니다. 잠시 후 다시 시도해 주세요.",
  aborted: "요청이 중단됐습니다. 다시 시도해 주세요.",
  session_expired: "로그인 시간이 지나 다시 로그인이 필요합니다.",
};

const initialSnapshot: AuthSnapshot = Object.freeze({ phase: "checking", session: null, issue: null, retryAfterSeconds: null });
const initialState = () => initialSnapshot;
const initialSubscribe = () => () => undefined;

export function App() {
  const [controller, setController] = useState<AuthController | null>(null);
  const [study, setStudy] = useState<StudyWorkspaceController | null>(null);
  const [retention, setRetention] = useState<PhotoRetentionController | null>(null);
  const prepareLegacyStudy = useRef<(() => Promise<boolean>) | null>(null);
  const stopLegacyCapture = useRef<(() => Promise<ResumeCaptureAfterRejectedEnd | null>) | null>(null);
  const [legacyCaptureReady, setLegacyCaptureReady] = useState(false);
  const [revalidatingSession, setRevalidatingSession] = useState<LoginSessionView | null>(null);
  const auth = useSyncExternalStore(controller?.subscribe ?? initialSubscribe, controller?.getSnapshot ?? initialState, initialState);
  const [loginId, setLoginId] = useState("");
  const [password, setPassword] = useState("");
  useEffect(() => {
    // The effect owns its controller, including Strict Mode / hot-reload setup-cleanup cycles.
    const active = new AuthController(createAuthTransport(), undefined, () => {
      const state = activeStudy.getSnapshot().study.snapshot?.session?.state;
      return state === "active" || state === "paused";
    });
    // The study host observes auth synchronously and survives a same-login refresh.
    const activeStudy: StudyWorkspaceController = new StudyWorkspaceController({ auth: active });
    const activeRetention = new PhotoRetentionController({ auth: active, study: activeStudy });
    setRetention(activeRetention);
    setController(active);
    setStudy(activeStudy);
    const rememberForRefresh = active.subscribe(() => {
      const next = active.getSnapshot();
      if (next.phase !== "checking") setRevalidatingSession(next.session);
    });
    void active.refresh();
    const refresh = () => {
      if (document.visibilityState === "visible" && navigator.onLine) void active.refresh();
    };
    window.addEventListener("focus", refresh);
    // On return, revalidate the account and let the study controller restore its device connection.
    document.addEventListener("visibilitychange", refresh, true);
    window.addEventListener("online", refresh, true);
    return () => {
      window.removeEventListener("focus", refresh);
      document.removeEventListener("visibilitychange", refresh, true);
      window.removeEventListener("online", refresh, true);
      rememberForRefresh(); activeRetention.destroy(); activeStudy.destroy(); active.destroy();
    };
  }, []);
  const submit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault(); const submittedPassword = password; setPassword("");
    void controller?.login(loginId, submittedPassword);
  };
  const busy = ["checking", "signing_in", "signing_out"].includes(auth.phase);
  const issue = auth.issue ? messages[auth.issue] : null;
  const canLogin = auth.phase === "signed_out" || auth.phase === "signing_in";
  const session = auth.phase === "signed_in" ? auth.session : auth.phase === "checking" ? revalidatingSession : null;
  const membership = session?.memberships.length === 1 ? session.memberships[0] : null;
  const signOut = () => { resetCsrf(); void controller?.logout(); navigate("/", true); };
  if (auth.phase === "signed_in" && auth.session && membership && membership.role !== "student") {
    return <SupervisionApp session={auth.session} facilityId={membership.facilityId} facilityName={membership.facilityName}
      role={membership.role} onLogout={signOut} />;
  }
  if (session && membership?.role === "student" && controller && study && retention) {
    return <>
      {auth.phase === "checking" && <p role="status">로그인 상태를 확인하고 있습니다.</p>}
      <div hidden={auth.phase === "checking"}>
        <StudentApp key={JSON.stringify([session.accountId, membership.membershipId])} auth={controller} study={study} retention={retention} onLogout={signOut} />
      </div>
    </>;
  }
  return <div className="app-shell">
    <header className="site-header"><a className="wordmark" href="/" aria-label="러너스하이 학습관 홈"><span className="brand-mark" aria-hidden="true">r</span>러너스하이<span className="wordmark-detail">학습관</span></a></header>
    <main className={auth.phase === "signed_in" ? "auth-layout signed-in-layout" : "auth-layout"}>
      <div className="intro">
        <span className="eyebrow">함께 만드는 꾸준한 하루</span>
        <h1>오늘의 학습,<br />여기서 시작하세요.</h1>
        <p>학생과 선생님이 함께하는 학습 공간.<br />학습관에서 발급받은 계정으로 접속해 주세요.</p>
        <div className="intro-line" aria-hidden="true" /><span className="intro-caption">RUNNERS HIGH · STUDY SPACE</span>
      </div>
      <section className="auth-card" aria-labelledby="auth-title" aria-busy={busy}>
        {auth.phase === "signed_in" && auth.session ? <>
          <div className="card-heading"><span className="eyebrow">접속 완료</span><h2 id="auth-title">반갑습니다.</h2><p><strong>{auth.session.loginId}</strong> 계정으로 로그인했습니다.</p></div>
          <h3 className="section-label">내 학습관</h3>
          {auth.session.memberships.length ? <ul className="membership-list">
            {auth.session.memberships.map((membership) => <li key={membership.membershipId}>
              <span><strong>{membership.facilityName}</strong><small>{membership.studentId ? `학생 번호 ${membership.studentId}` : "현재 계정에 연결된 학습관"}</small></span>
              <span className="role-tag">{roleNames[membership.role]}</span>
            </li>)}
          </ul> : <div className="empty-membership" role="status"><strong>연결된 학습관 권한이 없습니다.</strong><p>학습관 선생님이나 관리자에게 계정 연결을 요청해 주세요.</p></div>}
          <p className="availability-note">내 권한에 맞는 학습관 기능을 이용할 수 있습니다.</p>
          <div className="button-row">{!auth.session.memberships.some(m => m.role === "student") && <button className="secondary-button" type="button" onClick={() => void controller?.refresh()}>권한 다시 확인</button>}<button className="text-button" type="button" onClick={() => void controller?.logout()}>로그아웃</button></div>
        </> : <>
          <div className="card-heading"><span className="eyebrow">학습관 서비스</span><h2 id="auth-title">로그인</h2><p>발급받은 아이디와 비밀번호를 입력해 주세요.</p></div>
          {canLogin ? <form onSubmit={submit}>
            <label htmlFor="login-id">아이디</label>
            <input id="login-id" name="username" autoComplete="username" autoCapitalize="none" spellCheck={false} value={loginId} maxLength={64} required disabled={busy} onChange={(event) => setLoginId(event.target.value)} placeholder="학습관에서 발급받은 아이디" aria-describedby={issue ? "auth-message" : undefined} />
            <label htmlFor="login-password">비밀번호</label>
            <input id="login-password" name="password" type="password" autoComplete="current-password" value={password} maxLength={1024} required disabled={busy} onChange={(event) => setPassword(event.target.value)} placeholder="비밀번호" aria-describedby={issue ? "auth-message" : undefined} />
            {issue && <div className="status-message error" id="auth-message" role="alert">{issue}{auth.retryAfterSeconds !== null && <span>약 {auth.retryAfterSeconds}초 뒤에 다시 시도해 주세요.</span>}</div>}
            <button className="primary-button" type="submit" disabled={busy}>{auth.phase === "signing_in" ? "로그인 확인 중…" : "로그인"}</button>
            {auth.phase === "signing_in" && <button className="text-button cancel-button" type="button" onClick={() => void controller?.logout()}>취소하고 로그아웃</button>}
          </form> : <div className="connection-state" role="status">
            {busy ? <><span className="loading-dot" aria-hidden="true" /><strong>{auth.phase === "signing_out" ? "안전하게 로그아웃하고 있습니다." : "로그인 상태를 확인하고 있습니다."}</strong><p>잠시만 기다려 주세요.</p></> : <>
              <strong>{auth.phase === "logout_failed" ? "로그아웃 완료를 확인하지 못했습니다." : "연결 상태를 확인해 주세요."}</strong>
              <p>{issue}</p>
              {auth.phase === "logout_failed" ? <button className="primary-button" type="button" onClick={() => void controller?.logout()}>로그아웃 다시 시도</button>
                : <div className="retry-actions"><button className="primary-button" type="button" onClick={() => void controller?.refresh()}>다시 연결</button><button className="text-button" type="button" onClick={() => void controller?.logout()}>로그아웃</button></div>}
            </>}
          </div>}
          <div className="account-help"><span aria-hidden="true">ⓘ</span><p>계정 정보가 기억나지 않나요?<br />학습관 선생님께 문의해 주세요.</p></div>
        </>}
      </section>
      {auth.phase === "signed_in" && auth.session && <RosterWorkspace key={auth.session.accountId} session={auth.session} onRelogin={() => void controller?.logout()} />}
      {auth.phase === "signed_in" && auth.session && <TeacherObservationsWorkspace session={auth.session} />}
      {auth.phase === "signed_in" && auth.session && <TeacherReportWorkspace session={auth.session} />}
      {study && <StudentStudyWorkspace controller={study} canStart={legacyCaptureReady}
        prepareStart={() => prepareLegacyStudy.current?.()} beforeEnd={() => stopLegacyCapture.current?.()} />}
      {controller && study && retention && <StudentCaptureWorkspace auth={controller} study={study} retention={retention}
        prepareStudyStart={prepareLegacyStudy} onStudyStartReady={setLegacyCaptureReady} stopBeforeEnd={stopLegacyCapture} />}
    </main>
    <footer className="site-footer">러너스하이 학습관</footer>
  </div>;
}
