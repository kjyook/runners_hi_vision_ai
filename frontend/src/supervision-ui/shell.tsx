import type { SupervisionAlert, SupervisionClassroomItem, SupervisionOverview } from "@runners-high/contracts";
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { ApiRequestError } from "../ui/http";
import { Link, useNow, usePathname, useRouter } from "../ui/router";
import { createSupervisionApi, type SupervisionApi } from "./api";
import styles from "./supervisor.module.css";
import { cx, Placeholder } from "./ui";
import { alertMessage, alertTitle, formatHm, formatTopDate, formatTopTime, mergeAlerts, newOpenAlerts } from "./view";

// 감독관 화면 공통 틀(SPEC-015 디자인): 사이드바 · 상단바(날짜·시간·반 선택·알림·계정) · 15초 조회(ADR-0011 결정 14).

const POLL_MS = 15_000;
const CLASSROOM_KEY = "runners-high.supervision.classroom";

function readSaved(): string | null {
  try { return window.sessionStorage.getItem(CLASSROOM_KEY); } catch { return null; }
}
function save(id: string) {
  try { window.sessionStorage.setItem(CLASSROOM_KEY, id); } catch { /* 메모리로만 */ }
}

export interface SupervisionContextValue {
  readonly api: SupervisionApi;
  readonly facilityId: string;
  readonly facilityName: string;
  readonly role: "facility_admin" | "teacher";
  readonly loginId: string;
  readonly classrooms: readonly SupervisionClassroomItem[];
  readonly classroomId: string | null;
  readonly overview: SupervisionOverview | null;
  readonly overviewError: string | null;
  readonly alerts: readonly SupervisionAlert[];
  readonly lastSyncAt: number | null;
  readonly now: Date;
  readonly focusStudentId: string | null;
  setFocusStudentId(id: string | null): void;
  refresh(): Promise<void>;
  reloadClassrooms(): Promise<void>;
  acknowledge(alertId: string): Promise<void>;
}

const Ctx = createContext<SupervisionContextValue | null>(null);

export function useSupervision(): SupervisionContextValue {
  const v = useContext(Ctx);
  if (!v) throw new Error("useSupervision 은 SupervisionShell 안에서만 쓸 수 있습니다.");
  return v;
}

export function SupervisionShell({ facilityId, facilityName, role, loginId, onLogout, onUnauthorized, children }: {
  facilityId: string; facilityName: string; role: "facility_admin" | "teacher"; loginId: string;
  onLogout: () => void; onUnauthorized: () => void; children: ReactNode;
}) {
  const api = useMemo(() => createSupervisionApi(facilityId), [facilityId]);
  const now = useNow(15_000);
  const [classrooms, setClassrooms] = useState<readonly SupervisionClassroomItem[]>([]);
  const [classroomId, setClassroomIdState] = useState<string | null>(null);
  const [overview, setOverview] = useState<SupervisionOverview | null>(null);
  const [overviewError, setOverviewError] = useState<string | null>(null);
  const [alerts, setAlerts] = useState<readonly SupervisionAlert[]>([]);
  const [toasts, setToasts] = useState<readonly SupervisionAlert[]>([]);
  const [lastSyncAt, setLastSyncAt] = useState<number | null>(null);
  const [focusStudentId, setFocusStudentId] = useState<string | null>(null);
  const seq = useRef(0);
  const knownAlerts = useRef<readonly SupervisionAlert[] | null>(null);
  const unauthorized = useRef(onUnauthorized);
  unauthorized.current = onUnauthorized;

  const fail = useCallback((e: unknown, fallback: string) => {
    if (e instanceof ApiRequestError && e.status === 401) { unauthorized.current(); return null; }
    return e instanceof Error ? e.message : fallback;
  }, []);

  const reloadClassrooms = useCallback(async () => {
    try {
      const list = await api.classrooms();
      setClassrooms(list.classrooms);
      setClassroomIdState((prev) => {
        if (prev !== null && list.classrooms.some((c) => c.classroomId === prev)) return prev;
        const saved = readSaved();
        return list.classrooms.find((c) => c.classroomId === saved)?.classroomId ?? list.classrooms[0]?.classroomId ?? null;
      });
    } catch (e) {
      const m = fail(e, "반 목록을 불러오지 못했습니다.");
      if (m) setOverviewError(m);
    }
  }, [api, fail]);

  const refresh = useCallback(async () => {
    const mine = ++seq.current;
    try {
      const [o, list] = await Promise.all([classroomId ? api.overview(classroomId) : Promise.resolve(null), api.alerts("all")]);
      if (mine !== seq.current) return; // 반을 바꾼 뒤 늦게 온 응답은 버린다
      setOverview(o);
      setOverviewError(null);
      setAlerts((prev) => mergeAlerts(prev, list));
      const fresh = newOpenAlerts(knownAlerts.current, list);
      knownAlerts.current = list;
      if (fresh.length) setToasts((t) => [...t.filter((x) => !fresh.some((f) => f.alertId === x.alertId)), ...fresh].slice(-4));
      setLastSyncAt(Date.now());
    } catch (e) {
      if (mine !== seq.current) return;
      const m = fail(e, "현황을 불러오지 못했습니다.");
      if (m) setOverviewError(m);
    }
  }, [api, classroomId, fail]);

  useEffect(() => {
    void reloadClassrooms();
    const t = setInterval(() => void reloadClassrooms(), 60_000);
    return () => clearInterval(t);
  }, [reloadClassrooms]);

  useEffect(() => {
    setOverview(null);
    void refresh();
    const t = setInterval(() => void refresh(), POLL_MS);
    return () => clearInterval(t);
  }, [refresh]);

  const acknowledge = useCallback(async (alertId: string) => {
    const updated = await api.acknowledge(alertId);
    setAlerts((prev) => mergeAlerts(prev, [updated]));
    setToasts((t) => t.filter((a) => a.alertId !== alertId));
  }, [api]);

  const setClassroomId = useCallback((id: string) => { save(id); setClassroomIdState(id); }, []);

  const value: SupervisionContextValue = {
    api, facilityId, facilityName, role, loginId, classrooms, classroomId, overview, overviewError, alerts, lastSyncAt, now,
    focusStudentId, setFocusStudentId, refresh, reloadClassrooms, acknowledge,
  };

  return (
    <Ctx.Provider value={value}>
      <div className={styles.root}>
        <Sidebar />
        <div className={styles.content}>
          <TopBar onClassroom={setClassroomId} onLogout={onLogout} />
          <main className={styles.main}>{children}</main>
        </div>
        <Toasts toasts={toasts} dismiss={(id) => setToasts((t) => t.filter((a) => a.alertId !== id))} />
      </div>
    </Ctx.Provider>
  );
}

interface NavItem { readonly href: string; readonly label: string; readonly icon: string; readonly adminOnly?: boolean }
export const NAV: readonly NavItem[] = [
  { href: "/supervisor", label: "대시보드", icon: "⌂" },
  { href: "/supervisor/monitoring", label: "실시간 모니터링", icon: "▣" },
  { href: "/supervisor/analysis", label: "학습 현황 분석", icon: "▥" },
  { href: "/supervisor/alerts", label: "이상행동 기록", icon: "△" },
  { href: "/supervisor/daily-report", label: "일일 보고", icon: "▤" },
  { href: "/supervisor/classrooms", label: "반 관리", icon: "◫", adminOnly: true },
  { href: "/supervisor/settings", label: "설정", icon: "⚙" },
];

export function pageTitle(pathname: string): string {
  const item = NAV.find((n) => n.href === pathname);
  return !item || item.href === "/supervisor" ? "감독관 대시보드" : item.label;
}

function Sidebar() {
  const pathname = usePathname();
  const { role, overview, lastSyncAt, now } = useSupervision();
  const stale = lastSyncAt === null || now.getTime() - lastSyncAt > 45_000;
  return (
    <aside className={styles.sidebar} aria-label="감독관 메뉴">
      <div className={styles.brand}>
        <span className={styles.brandMark} aria-hidden="true">AI</span>
        <div><strong>AI 감독관</strong><span>학습 관리 시스템</span></div>
      </div>
      <nav className={styles.nav}>
        {NAV.filter((n) => !n.adminOnly || role === "facility_admin").map((n) => {
          const current = n.href === "/supervisor" ? pathname === n.href : pathname.startsWith(n.href);
          return (
            <Link key={n.href} href={n.href} className={cx(styles.navItem, current && styles.navActive)} aria-current={current ? "page" : undefined}>
              <span className={styles.navIcon} aria-hidden="true">{n.icon}</span><span>{n.label}</span>
            </Link>
          );
        })}
      </nav>
      <div className={styles.sideFoot} role="status">
        <span className={styles.liveDot} data-state={stale ? "connecting" : "connected"} aria-hidden="true" />
        {stale ? "현황 다시 불러오는 중" : `15초마다 갱신 · ${formatHm(new Date(lastSyncAt).toISOString())}`}
        {overview && <strong>{overview.classroom.displayName} · {overview.summary.studyingStudents}명</strong>}
      </div>
    </aside>
  );
}

function TopBar({ onClassroom, onLogout }: { onClassroom: (id: string) => void; onLogout: () => void }) {
  const { classrooms, classroomId, now, loginId, facilityName, role } = useSupervision();
  const pathname = usePathname();
  return (
    <header className={styles.topbar}>
      <h1 className={styles.pageTitle}>{pageTitle(pathname)}</h1>
      {classrooms.length > 0 && (
        <select className={styles.select} aria-label="반 선택" value={classroomId ?? ""} onChange={(e) => onClassroom(e.target.value)}>
          {classrooms.map((c) => <option key={c.classroomId} value={c.classroomId}>{c.displayName}</option>)}
        </select>
      )}
      <span className={cx(styles.muted, styles.small)}>{facilityName}</span>
      <div className={styles.topRight}>
        <span className={styles.clock}>{formatTopDate(now)} {formatTopTime(now)}</span>
        <NotificationBell />
        <button type="button" className={styles.account} onClick={onLogout} title="로그아웃">
          <span aria-hidden="true">●</span>{loginId} {role === "facility_admin" ? "관리자" : "선생님"} · 로그아웃
        </button>
      </div>
    </header>
  );
}

function NotificationBell() {
  const { alerts, acknowledge, setFocusStudentId, overview } = useSupervision();
  const router = useRouter();
  const [open, setOpen] = useState(false);
  const names = new Map((overview?.students ?? []).map((s) => [s.studentId, s.displayName]));
  const count = alerts.filter((a) => !a.acknowledged).length;
  const items = [...alerts].sort((a, b) => Number(a.acknowledged) - Number(b.acknowledged) || b.confirmedAt.localeCompare(a.confirmedAt)).slice(0, 20);
  function go(a: SupervisionAlert) { setFocusStudentId(a.studentId); setOpen(false); router.push("/supervisor/alerts"); }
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
                <div className={styles.noticeTitle}>{alertTitle(a)} · {a.studentName ?? names.get(a.studentId) ?? a.studentId}</div>
                <div className={cx(styles.muted, styles.small)}>{formatHm(a.confirmedAt)} · {alertMessage(a)}</div>
              </button>
              {!a.acknowledged && <button type="button" className={cx(styles.btn, styles.btnSm)} onClick={() => void acknowledge(a.alertId)}>확인</button>}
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

function Toasts({ toasts, dismiss }: { toasts: readonly SupervisionAlert[]; dismiss: (id: string) => void }) {
  const { setFocusStudentId, overview } = useSupervision();
  const router = useRouter();
  const names = new Map((overview?.students ?? []).map((s) => [s.studentId, s.displayName]));
  return (
    <div className={styles.toasts} aria-live="polite">
      {toasts.map((a) => <Toast key={a.alertId} alert={a} name={a.studentName ?? names.get(a.studentId) ?? a.studentId} onDismiss={dismiss}
        onOpen={() => { setFocusStudentId(a.studentId); router.push("/supervisor/alerts"); dismiss(a.alertId); }} />)}
    </div>
  );
}

function Toast({ alert, name, onDismiss, onOpen }: { alert: SupervisionAlert; name: string; onDismiss: (id: string) => void; onOpen: () => void }) {
  useEffect(() => {
    const t = setTimeout(() => onDismiss(alert.alertId), 12_000);
    return () => clearTimeout(t);
  }, [alert.alertId, onDismiss]);
  return (
    <div className={styles.toast} role="status">
      <strong>{alertTitle(alert)} · {name}</strong>
      <p>{alertMessage(alert)}</p>
      <div style={{ display: "flex", gap: 8 }}>
        <button type="button" className={cx(styles.btn, styles.btnSm, styles.btnPrimary)} onClick={onOpen}>기록 보기</button>
        <button type="button" className={cx(styles.btn, styles.btnSm, styles.btnGhost)} onClick={() => onDismiss(alert.alertId)}>닫기</button>
      </div>
    </div>
  );
}

export function NoClassroom() {
  const { role, overviewError } = useSupervision();
  if (overviewError) return <Placeholder error>{overviewError}</Placeholder>;
  return <Placeholder>{role === "facility_admin" ? "등록된 반이 없습니다. '반 관리'에서 반을 만들고 학생을 배정해 주세요." : "맡은 반이 없습니다. 학습관 관리자에게 반 배정을 요청해 주세요."}</Placeholder>;
}
