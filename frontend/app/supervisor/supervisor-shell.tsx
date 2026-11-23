"use client";

import type { ClassroomOverview, ClassroomSummary, SupervisorAlert, SupervisorMe } from "@runners-high/contracts";
import Link from "next/link";
import { usePathname, useRouter } from "next/navigation";
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type FormEvent, type ReactNode } from "react";
import { ApiRequestError, createSupervisorApi, supervisorApiBaseUrl, supervisorWsUrl, type SupervisorApi } from "../../lib/supervisor/api";
import { openAlertCount } from "../../lib/supervisor/store";
import { alertTitle, formatHm, formatTopDate, formatTopTime } from "../../lib/supervisor/view";
import styles from "./supervisor.module.css";
import { cx, Placeholder } from "./ui";
import { useSupervisorLive, type LiveState } from "./use-supervisor-live";

// 감독관 화면 공통 틀(SPEC-015): 로그인 확인 · 사이드바 · 상단바(날짜·시간·반 선택·알림·계정) · 실시간 연결 · 반 현황 공유.

const TOKEN_KEY = "runners-high.supervisor.token";
const CLASSROOM_KEY = "runners-high.supervisor.classroom";
const OVERVIEW_INTERVAL_MS = 30_000;
const LIVE_REFRESH_DEBOUNCE_MS = 2_000;

function readSession(key: string): string | null {
  try { return window.sessionStorage.getItem(key); } catch { return null; }
}
function writeSession(key: string, value: string | null) {
  try {
    if (value) window.sessionStorage.setItem(key, value);
    else window.sessionStorage.removeItem(key);
  } catch {
    // 저장 불가 환경: 메모리로만 유지
  }
}

export interface SupervisorContextValue {
  readonly api: SupervisorApi;
  readonly me: SupervisorMe;
  readonly live: LiveState;
  readonly classrooms: readonly ClassroomSummary[];
  readonly classroomId: number | null;
  readonly overview: ClassroomOverview | null;
  readonly overviewError: string | null;
  readonly now: Date;
  /** 다른 화면에서 이상행동 기록으로 넘길 학생 */
  readonly focusStudentId: number | null;
  setFocusStudentId(id: number | null): void;
  refreshOverview(): Promise<void>;
}

const SupervisorContext = createContext<SupervisorContextValue | null>(null);

export function useSupervisor(): SupervisorContextValue {
  const ctx = useContext(SupervisorContext);
  if (!ctx) throw new Error("useSupervisor 는 SupervisorShell 안에서만 쓸 수 있습니다.");
  return ctx;
}

export default function SupervisorShell({ children }: { children: ReactNode }) {
  const [token, setToken] = useState<string | null>(null);
  const [me, setMe] = useState<SupervisorMe | null>(null);
  const [checking, setChecking] = useState(true);
  const [loginError, setLoginError] = useState<string | null>(null);
  const baseUrl = supervisorApiBaseUrl();
  const api = useMemo(() => (token ? createSupervisorApi(baseUrl, token) : null), [baseUrl, token]);

  useEffect(() => {
    setToken(readSession(TOKEN_KEY));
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
        writeSession(TOKEN_KEY, null);
        setToken(null);
      });
    return () => { cancelled = true; };
  }, [api]);

  const logout = useCallback(() => {
    writeSession(TOKEN_KEY, null);
    setToken(null);
    setMe(null);
  }, []);

  function login(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const value = String(new FormData(e.currentTarget).get("token") ?? "").trim();
    if (!value) return;
    setLoginError(null);
    writeSession(TOKEN_KEY, value);
    setToken(value);
  }

  if (checking) return <div className={styles.root}><Placeholder>불러오는 중…</Placeholder></div>;
  if (!token || !api) {
    return (
      <div className={styles.root} style={{ display: "block" }}>
        <section className={cx(styles.card, styles.login)} aria-labelledby="login-title">
          <h2 id="login-title" style={{ margin: 0 }}>AI 감독관 · 감독관 확인</h2>
          <p className={styles.muted}>소속 기관의 학생만 볼 수 있습니다.</p>
          <form onSubmit={login}>
            <label htmlFor="token">감독관 접근 토큰</label>
            <input id="token" name="token" type="password" autoComplete="off" required />
            <button type="submit" className={cx(styles.btn, styles.btnPrimary)}>시작</button>
          </form>
          {loginError && <Placeholder error>{loginError}</Placeholder>}
          <p className={cx(styles.muted, styles.small)}>개발 환경 토큰은 supervisor-api/README.md 를 확인하세요.</p>
        </section>
      </div>
    );
  }
  if (!me) return <div className={styles.root}><Placeholder>감독관 정보를 확인하는 중…</Placeholder></div>;
  return <Signed api={api} token={token} me={me} wsUrl={supervisorWsUrl(baseUrl)} onLogout={logout}>{children}</Signed>;
}

function Signed({ api, token, me, wsUrl, onLogout, children }: {
  api: SupervisorApi; token: string; me: SupervisorMe; wsUrl: string; onLogout: () => void; children: ReactNode;
}) {
  const live = useSupervisorLive(api, wsUrl, token, me, onLogout);
  const [classrooms, setClassrooms] = useState<ClassroomSummary[]>([]);
  const [classroomId, setClassroomIdState] = useState<number | null>(null);
  const [overview, setOverview] = useState<ClassroomOverview | null>(null);
  const [overviewError, setOverviewError] = useState<string | null>(null);
  const [focusStudentId, setFocusStudentId] = useState<number | null>(null);
  const [now, setNow] = useState(() => new Date());
  const requestSeq = useRef(0);

  useEffect(() => {
    const timer = setInterval(() => setNow(new Date()), 15_000);
    return () => clearInterval(timer);
  }, []);

  // 반 목록: 처음 한 번 + 1분마다. 저장해 둔 반이 없으면 첫 반을 고른다.
  useEffect(() => {
    let cancelled = false;
    const load = () => api.classrooms().then((list) => {
      if (cancelled) return;
      setClassrooms(list);
      setClassroomIdState((prev) => {
        if (prev !== null && list.some((c) => c.classroomId === prev)) return prev;
        const saved = Number(readSession(CLASSROOM_KEY));
        return list.find((c) => c.classroomId === saved)?.classroomId ?? list[0]?.classroomId ?? null;
      });
    }).catch(() => { if (!cancelled) setOverviewError("반 목록을 불러오지 못했습니다."); });
    void load();
    const timer = setInterval(load, 60_000);
    return () => { cancelled = true; clearInterval(timer); };
  }, [api]);

  const refreshOverview = useCallback(async () => {
    if (classroomId === null) return;
    const seq = ++requestSeq.current;
    try {
      const o = await api.overview(classroomId);
      if (seq !== requestSeq.current) return; // 반이 바뀐 뒤 늦게 온 응답은 버린다
      setOverview(o);
      setOverviewError(null);
    } catch (e) {
      if (seq !== requestSeq.current) return;
      if (e instanceof ApiRequestError && e.status === 401) { onLogout(); return; }
      setOverviewError(e instanceof Error ? e.message : "반 현황을 불러오지 못했습니다.");
    }
  }, [api, classroomId, onLogout]);

  useEffect(() => {
    setOverview(null);
    void refreshOverview();
    const timer = setInterval(() => void refreshOverview(), OVERVIEW_INTERVAL_MS);
    return () => clearInterval(timer);
  }, [refreshOverview]);

  // 실시간 학생 상태 메시지가 오면 잠시 모아 반 현황을 다시 받는다(집계는 서버가 한다).
  const firstTable = useRef(true);
  useEffect(() => {
    if (firstTable.current) { firstTable.current = false; return; }
    const timer = setTimeout(() => void refreshOverview(), LIVE_REFRESH_DEBOUNCE_MS);
    return () => clearTimeout(timer);
  }, [live.table, refreshOverview]);

  const setClassroomId = useCallback((id: number) => {
    writeSession(CLASSROOM_KEY, String(id));
    setClassroomIdState(id);
  }, []);

  const value: SupervisorContextValue = {
    api, me, live, classrooms, classroomId, overview, overviewError, now, focusStudentId, setFocusStudentId, refreshOverview,
  };

  return (
    <SupervisorContext.Provider value={value}>
      <div className={styles.root}>
        <Sidebar connection={live.connection} classroomName={overview?.classroom.name ?? null} active={overview?.summary.activeStudents ?? null} />
        <div className={styles.content}>
          <TopBar classrooms={classrooms} classroomId={classroomId} onClassroom={setClassroomId} onLogout={onLogout} />
          <main className={styles.main}>
            {live.syncError && <p className={styles.error} role="alert">{live.syncError}</p>}
            {children}
          </main>
        </div>
        <Toasts />
      </div>
    </SupervisorContext.Provider>
  );
}

const NAV = [
  { href: "/supervisor", label: "대시보드", icon: "⌂" },
  { href: "/supervisor/monitoring", label: "카메라 모니터링", icon: "▣" },
  { href: "/supervisor/analysis", label: "학습 현황 분석", icon: "▥" },
  { href: "/supervisor/alerts", label: "이상행동 기록", icon: "△" },
  { href: "/supervisor/settings", label: "설정", icon: "⚙" },
] as const;

export const PAGE_TITLE: Record<string, string> = Object.fromEntries(NAV.map((n) => [n.href, n.label === "대시보드" ? "감독관 대시보드" : n.label]));

function Sidebar({ connection, classroomName, active }: { connection: string; classroomName: string | null; active: number | null }) {
  const pathname = usePathname();
  return (
    <aside className={styles.sidebar} aria-label="감독관 메뉴">
      <div className={styles.brand}>
        <span className={styles.brandMark} aria-hidden="true">AI</span>
        <div><strong>AI 감독관</strong><span>학습 관리 시스템</span></div>
      </div>
      <nav className={styles.nav}>
        {NAV.map((n) => {
          const current = n.href === "/supervisor" ? pathname === n.href : pathname?.startsWith(n.href);
          return (
            <Link key={n.href} href={n.href} className={cx(styles.navItem, current && styles.navActive)} aria-current={current ? "page" : undefined}>
              <span className={styles.navIcon} aria-hidden="true">{n.icon}</span>
              <span>{n.label}</span>
            </Link>
          );
        })}
      </nav>
      <div className={styles.sideFoot} role="status">
        <span className={styles.liveDot} data-state={connection} aria-hidden="true" />
        {connection === "connected" ? "실시간 모니터링 중" : connection === "closed" ? "실시간 연결 종료" : "실시간 재연결 중"}
        {classroomName && <strong>{classroomName}{active !== null ? ` · ${active}명` : ""}</strong>}
      </div>
    </aside>
  );
}

function TopBar({ classrooms, classroomId, onClassroom, onLogout }: {
  classrooms: readonly ClassroomSummary[]; classroomId: number | null; onClassroom: (id: number) => void; onLogout: () => void;
}) {
  const { me, now } = useSupervisor();
  const pathname = usePathname();
  const title = PAGE_TITLE[pathname ?? ""] ?? "감독관 대시보드";
  return (
    <header className={styles.topbar}>
      <h1 className={styles.pageTitle}>{title}</h1>
      {classrooms.length > 0 && (
        <select className={styles.select} aria-label="반 선택" value={classroomId ?? ""} onChange={(e) => onClassroom(Number(e.target.value))}>
          {classrooms.map((c) => <option key={c.classroomId} value={c.classroomId}>{c.name}</option>)}
        </select>
      )}
      {me.dataSource === "LOCAL_TEST" && <span className={styles.testBadge}>로컬 테스트 데이터</span>}
      <div className={styles.topRight}>
        <span className={styles.clock}>{formatTopDate(now)} {formatTopTime(now)}</span>
        <NotificationBell />
        <button type="button" className={styles.account} onClick={onLogout} title="나가기">
          <span aria-hidden="true">●</span>{me.supervisorName ?? "감독관"} 감독관 · 나가기
        </button>
      </div>
    </header>
  );
}

function NotificationBell() {
  const { live, setFocusStudentId } = useSupervisor();
  const router = useRouter();
  const [open, setOpen] = useState(false);
  const count = openAlertCount(live.alerts);
  const items = [...live.alerts].sort((a, b) => Number(a.acknowledged) - Number(b.acknowledged) || b.occurredAt.localeCompare(a.occurredAt)).slice(0, 20);
  function go(a: SupervisorAlert) {
    setFocusStudentId(a.studentId);
    setOpen(false);
    router.push("/supervisor/alerts");
  }
  return (
    <div style={{ position: "relative" }}>
      <button type="button" className={styles.iconBtn} aria-label={`알림 ${count}건`} aria-expanded={open} onClick={() => setOpen((v) => !v)}>
        🔔{count > 0 && <span className={styles.badgeCount}>{count}</span>}
      </button>
      {open && (
        <div className={styles.popover} role="dialog" aria-label="알림 목록">
          {items.length === 0 ? <p className={styles.placeholder}>알림이 없습니다.</p> : items.map((a) => (
            <div key={a.alertId} className={cx(styles.notice, !a.acknowledged && styles.noticeOpen)}>
              <button type="button" onClick={() => go(a)} style={{ all: "unset", cursor: "pointer" }}>
                <div className={styles.noticeTitle}>{alertTitle(a)} · {a.studentName ?? `학생 ${a.studentId}`}</div>
                <div className={cx(styles.muted, styles.small)}>{formatHm(a.occurredAt)} · {a.message}</div>
              </button>
              {!a.acknowledged && (
                <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void live.acknowledge(a.alertId)}>확인</button>
              )}
            </div>
          ))}
          <div style={{ padding: 8, textAlign: "center" }}>
            <Link href="/supervisor/alerts" onClick={() => setOpen(false)} className={styles.small}>이상행동 기록 전체 보기</Link>
          </div>
        </div>
      )}
    </div>
  );
}

function Toasts() {
  const { live, setFocusStudentId } = useSupervisor();
  const router = useRouter();
  return (
    <div className={styles.toasts} aria-live="polite">
      {live.newAlerts.map((a) => <Toast key={a.alertId} alert={a} onDismiss={live.dismissNewAlert}
        onOpen={() => { setFocusStudentId(a.studentId); router.push("/supervisor/alerts"); live.dismissNewAlert(a.alertId); }} />)}
    </div>
  );
}

function Toast({ alert, onDismiss, onOpen }: { alert: SupervisorAlert; onDismiss: (id: number) => void; onOpen: () => void }) {
  useEffect(() => {
    const timer = setTimeout(() => onDismiss(alert.alertId), 12_000);
    return () => clearTimeout(timer);
  }, [alert.alertId, onDismiss]);
  return (
    <div className={styles.toast} role="status">
      <strong>{alertTitle(alert)} · {alert.studentName ?? `학생 ${alert.studentId}`}</strong>
      <p>{alert.message}</p>
      <div style={{ display: "flex", gap: 8 }}>
        <button type="button" className={cx(styles.btn, styles.btnSm, styles.btnPrimary)} onClick={onOpen}>기록 보기</button>
        <button type="button" className={cx(styles.btn, styles.btnSm, styles.btnGhost)} onClick={() => onDismiss(alert.alertId)}>닫기</button>
      </div>
    </div>
  );
}
