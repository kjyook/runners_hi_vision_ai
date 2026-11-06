"use client";

import type { SupervisorAlert, SupervisorMe } from "@runners-high/contracts";
import { useCallback, useEffect, useMemo, useState, type FormEvent, type ReactNode } from "react";
import { ApiRequestError, createSupervisorApi, supervisorApiBaseUrl, supervisorWsUrl, type SupervisorApi } from "../../lib/supervisor/api";
import { openAlertCount } from "../../lib/supervisor/store";
import { AlertsView, AlertToasts } from "./alerts-view";
import { StatusSummary, StudentBoard, type BoardFilter } from "./monitoring-board";
import { StudentDetail } from "./student-detail";
import styles from "./supervisor.module.css";
import { cx, Placeholder } from "./ui";
import { useSupervisorLive } from "./use-supervisor-live";

// 임시 인증: 기존 감독관 로그인 체계가 확인되기 전까지 접근 토큰을 탭 세션에만 보관한다.
const TOKEN_KEY = "runners-high.supervisor.token";

function readToken(): string | null {
  try {
    return window.sessionStorage.getItem(TOKEN_KEY);
  } catch {
    return null;
  }
}

function writeToken(token: string | null) {
  try {
    if (token) window.sessionStorage.setItem(TOKEN_KEY, token);
    else window.sessionStorage.removeItem(TOKEN_KEY);
  } catch {
    // 저장 불가(사생활 보호 모드 등): 메모리로만 유지
  }
}

export default function SupervisorApp() {
  const [token, setToken] = useState<string | null>(null);
  const [me, setMe] = useState<SupervisorMe | null>(null);
  const [checking, setChecking] = useState(true);
  const [loginError, setLoginError] = useState<string | null>(null);
  const baseUrl = supervisorApiBaseUrl();
  const api = useMemo(() => (token ? createSupervisorApi(baseUrl, token) : null), [baseUrl, token]);

  useEffect(() => {
    setToken(readToken());
    setChecking(false);
  }, []);

  useEffect(() => {
    if (!api) return;
    let cancelled = false;
    api.me()
      .then((m) => { if (!cancelled) setMe(m); })
      .catch((e: unknown) => {
        if (cancelled) return;
        setLoginError(e instanceof ApiRequestError && (e.status === 401 || e.status === 403)
          ? "토큰이 올바르지 않거나 감독관 권한이 없습니다."
          : "감독관 API 서버에 연결하지 못했습니다. 서버 실행 여부를 확인하세요.");
        writeToken(null);
        setToken(null);
      });
    return () => { cancelled = true; };
  }, [api]);

  const logout = useCallback(() => {
    writeToken(null);
    setToken(null);
    setMe(null);
  }, []);

  function login(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const value = String(new FormData(e.currentTarget).get("token") ?? "").trim();
    if (!value) return;
    setLoginError(null);
    writeToken(value);
    setToken(value);
  }

  if (checking) return <div className={styles.root}><Placeholder>불러오는 중…</Placeholder></div>;

  if (!token || !api) {
    return (
      <div className={styles.root}>
        <Header />
        <main className={styles.main}>
          <section className={cx(styles.panel, styles.login)} aria-labelledby="login-title">
            <h2 id="login-title">감독관 확인</h2>
            <p className={styles.muted}>소속 기관의 학생만 볼 수 있습니다.</p>
            <form onSubmit={login}>
              <label htmlFor="token">감독관 접근 토큰</label>
              <input id="token" name="token" type="password" autoComplete="off" required />
              <button type="submit" className={cx(styles.btn, styles.btnPrimary)}>시작</button>
            </form>
            {loginError && <Placeholder error>{loginError}</Placeholder>}
            <p className={styles.notice}>개발 환경 토큰은 supervisor-api/README.md 를 확인하세요. 기존 로그인 체계와 연동되면 이 화면을 교체합니다.</p>
          </section>
        </main>
      </div>
    );
  }

  if (!me) return <div className={styles.root}><Header /><Placeholder>감독관 정보를 확인하는 중…</Placeholder></div>;

  return <Monitoring api={api} token={token} me={me} wsUrl={supervisorWsUrl(baseUrl)} onLogout={logout} />;
}

function Header({ children }: { children?: ReactNode }) {
  return (
    <header className={styles.header}>
      <div className={styles.title}>
        <span className={styles.logo} aria-hidden="true">◎</span>
        <h1>학습 감독</h1>
        <span className={styles.tag}>AI 추정 · 감독관 확인용</span>
      </div>
      {children}
    </header>
  );
}

type Tab = "board" | "alerts";

function Monitoring({ api, token, me, wsUrl, onLogout }: {
  api: SupervisorApi;
  token: string;
  me: SupervisorMe;
  wsUrl: string;
  onLogout: () => void;
}) {
  const live = useSupervisorLive(api, wsUrl, token, me, onLogout);
  const [tab, setTab] = useState<Tab>("board");
  const [filter, setFilter] = useState<BoardFilter>("ALL");
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const openCount = openAlertCount(live.alerts);
  const openAlertStudents = useMemo(
    () => new Set(live.alerts.filter((a) => !a.acknowledged).map((a) => a.studentId)),
    [live.alerts],
  );
  const selected = selectedId === null ? null : live.table.get(selectedId) ?? null;

  const openStudent = useCallback((studentId: number) => {
    setSelectedId(studentId);
    setFilter("ALL");
    setTab("board");
  }, []);
  const openFromToast = useCallback((a: SupervisorAlert) => openStudent(a.studentId), [openStudent]);

  return (
    <div className={styles.root}>
      <Header>
        <nav className={styles.tabs} aria-label="화면">
          <button type="button" className={cx(styles.tab, tab === "board" && styles.tabActive)} aria-current={tab === "board" ? "page" : undefined} onClick={() => setTab("board")}>
            실시간 현황판
          </button>
          <button type="button" className={cx(styles.tab, tab === "alerts" && styles.tabActive)} aria-current={tab === "alerts" ? "page" : undefined} onClick={() => setTab("alerts")}>
            알림
            {openCount > 0 && <span className={styles.tabCount} aria-label={`확인 안 한 알림 ${openCount}건`}>{openCount}</span>}
          </button>
        </nav>
      </Header>

      <div className={styles.statusBar}>
        <div className={styles.statusBarGroup}>
          <strong>{me.institutionName ?? `기관 ${me.institutionId}`}</strong>
          <span className={styles.muted}>{me.supervisorName ?? "감독관"}</span>
        </div>
        <div className={styles.statusBarGroup}>
          <span className={styles.conn} role="status">
            <span className={styles.connDot} data-state={live.connection} aria-hidden="true" />
            {live.connection === "connected" ? "실시간 연결됨" : live.connection === "closed" ? "연결 종료" : "실시간 재연결 중"}
          </span>
        </div>
        <div className={cx(styles.statusBarGroup, styles.statusBarRight)}>
          <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void live.resync()}>새로고침</button>
          <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={onLogout}>나가기</button>
        </div>
        {live.syncError && <p className={styles.errorText} role="alert">{live.syncError}</p>}
      </div>

      <main className={styles.main}>
        {tab === "alerts" ? (
          <AlertsView alerts={live.alerts} onAcknowledge={live.acknowledge} onOpenStudent={openStudent} />
        ) : live.loading ? (
          <Placeholder>학생 상태를 불러오는 중…</Placeholder>
        ) : live.table.size === 0 ? (
          <Placeholder error={Boolean(live.syncError)}>{live.syncError ? "학생 목록을 불러오지 못했습니다." : "기관에 등록된 학생이 없습니다."}</Placeholder>
        ) : (
          <div className={cx(styles.dashboard, selected && styles.dashboardWithPanel)}>
            <section className={styles.panel} aria-labelledby="board-title">
              <div className={styles.panelHead}>
                <h2 id="board-title">학생 실시간 현황</h2>
                <p className={styles.muted}>카드를 누르면 판정 근거와 이미지를 볼 수 있습니다.</p>
              </div>
              <StatusSummary table={live.table} filter={filter} onFilter={setFilter} />
              <StudentBoard
                table={live.table}
                filter={filter}
                selectedId={selectedId}
                openAlertStudents={openAlertStudents}
                onSelect={(id) => setSelectedId((prev) => (prev === id ? null : id))}
              />
            </section>
            {selected && (
              <StudentDetail
                key={selected.student.studentId}
                api={api}
                student={selected.student}
                revision={selected.asOf}
                onClose={() => setSelectedId(null)}
              />
            )}
          </div>
        )}
      </main>

      <AlertToasts alerts={live.newAlerts} onDismiss={live.dismissNewAlert} onOpen={openFromToast} />
    </div>
  );
}
