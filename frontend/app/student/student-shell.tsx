"use client";

import type { StudentMe } from "@runners-high/contracts";
import Link from "next/link";
import { usePathname } from "next/navigation";
import { createContext, useCallback, useContext, useEffect, useMemo, useState, type FormEvent, type ReactNode } from "react";
import { createStudentNavApi, StudentNavError, type StudentNavApi } from "../../lib/student-nav/api";
import { formatDateLabel, todayKst } from "../../lib/student-nav/view";
import { supervisorApiBaseUrl } from "../../lib/supervisor/api";
import styles from "./nav.module.css";

// 학생 화면 공통 틀(SPEC-016): 토큰 확인 · 사이드바 · 상단바 · API 공유. 카메라 테스트 화면(/student/capture)은 틀 없이 그대로 보여 준다.

const TOKEN_KEY = "runners-high.student.token";

function readToken(): string | null {
  try { return window.sessionStorage.getItem(TOKEN_KEY); } catch { return null; }
}
function writeToken(value: string | null) {
  try {
    if (value) window.sessionStorage.setItem(TOKEN_KEY, value);
    else window.sessionStorage.removeItem(TOKEN_KEY);
  } catch {
    // 저장 불가 환경: 메모리로만 유지
  }
}

export interface StudentContextValue {
  readonly api: StudentNavApi;
  readonly me: StudentMe;
  /** 화면 시계(30초마다 갱신) */
  readonly now: Date;
  /** 서울 기준 오늘 */
  readonly today: string;
  readonly token: string;
}

const StudentContext = createContext<StudentContextValue | null>(null);

export function useStudent(): StudentContextValue {
  const ctx = useContext(StudentContext);
  if (!ctx) throw new Error("useStudent 는 StudentShell 안에서만 쓸 수 있습니다.");
  return ctx;
}

export const NAV = [
  { href: "/student", label: "홈", icon: "⌂", title: "학습 내비게이션", sub: "오늘의 진행률과 학습 경로를 확인해요." },
  { href: "/student/study", label: "학습하기", icon: "▶", title: "학습하기", sub: "학습 세션을 시작하고 진도를 기록해요." },
  { href: "/student/navigation", label: "계획·루틴", icon: "☰", title: "학습 계획·루틴", sub: "오늘 할 일과 시간 배치를 정리해요." },
  { href: "/student/reports/daily", label: "일간 레포트", icon: "▦", title: "일간 레포트", sub: "하루의 학습을 돌아봐요." },
  { href: "/student/reports/weekly", label: "주간 레포트", icon: "▤", title: "주간 레포트", sub: "한 주의 흐름과 습관을 살펴봐요." },
  { href: "/student/statistics", label: "학습 통계", icon: "▥", title: "학습 통계", sub: "한 달 동안의 과목별 학습을 정리해요." },
  { href: "/student/assessment", label: "학습 성향 진단", icon: "◎", title: "학습 성향 진단", sub: "나의 학습 성향을 알아봐요." },
  { href: "/student/subjects", label: "선택 과목 추천", icon: "✦", title: "선택 과목 추천", sub: "학습 데이터와 희망 진로로 참고 지표를 보여 드려요." },
  { href: "/student/settings", label: "설정", icon: "⚙", title: "설정", sub: "공부 가능 시간과 계정을 관리해요." },
] as const;

export default function StudentShell({ children }: { children: ReactNode }) {
  const pathname = usePathname();
  if (pathname === "/student/capture") return <>{children}</>;
  return <Signed>{children}</Signed>;
}

function Signed({ children }: { children: ReactNode }) {
  const [token, setToken] = useState<string | null>(null);
  const [me, setMe] = useState<StudentMe | null>(null);
  const [checking, setChecking] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [now, setNow] = useState(() => new Date());

  const api = useMemo(() => (token ? createStudentNavApi(supervisorApiBaseUrl(), token) : null), [token]);

  useEffect(() => {
    setToken(readToken());
    const t = setInterval(() => setNow(new Date()), 30_000);
    return () => clearInterval(t);
  }, []);

  useEffect(() => {
    if (!api) { setChecking(false); return; }
    let cancelled = false;
    setChecking(true);
    api.me().then((m) => { if (!cancelled) { setMe(m); setError(null); } })
      .catch((e: unknown) => {
        if (cancelled) return;
        setMe(null);
        if (e instanceof StudentNavError && (e.status === 401 || e.status === 403)) {
          writeToken(null);
          setToken(null);
        }
        setError(e instanceof Error ? e.message : "로그인 확인에 실패했습니다.");
      })
      .finally(() => { if (!cancelled) setChecking(false); });
    return () => { cancelled = true; };
  }, [api]);

  const logout = useCallback(() => { writeToken(null); setToken(null); setMe(null); }, []);

  if (checking) return <div className={styles.loginWrap}><p style={{ color: "#fff" }}>확인 중…</p></div>;
  if (!api || !me || !token) {
    return <Login error={error} onSubmit={(value) => { writeToken(value); setError(null); setToken(value); }} />;
  }
  const ctx: StudentContextValue = { api, me, now, today: todayKst(now), token };
  return (
    <StudentContext.Provider value={ctx}>
      <div className={styles.root}>
        <Sidebar />
        <div className={styles.content}>
          <TopBar me={me} today={ctx.today} onLogout={logout} />
          <main className={styles.main}>{children}</main>
        </div>
      </div>
    </StudentContext.Provider>
  );
}

function Login({ error, onSubmit }: { error: string | null; onSubmit: (token: string) => void }) {
  const [value, setValue] = useState("");
  function submit(e: FormEvent) {
    e.preventDefault();
    if (value.trim()) onSubmit(value.trim());
  }
  return (
    <div className={styles.loginWrap}>
      <form className={styles.login} onSubmit={submit}>
        <h1>학습 내비게이션</h1>
        <p className={styles.muted}>학생 토큰을 입력하세요. (개발용 임시 인증 — 실제 로그인은 공용 계정 체계 확인 후 연결합니다.)</p>
        <label className={styles.field}>학생 토큰
          <input className={styles.input} type="password" autoComplete="off" value={value} onChange={(e) => setValue(e.target.value)} placeholder="dev-student-101" />
        </label>
        {error && <p className={styles.error} role="alert">{error}</p>}
        <button type="submit" className={`${styles.btn} ${styles.btnPrimary}`}>시작하기</button>
      </form>
    </div>
  );
}

function Sidebar() {
  const pathname = usePathname();
  return (
    <aside className={styles.sidebar} aria-label="학생 메뉴">
      <div className={styles.brand}>
        <span className={styles.brandMark} aria-hidden="true">✓</span>
        <div><strong>학습 내비게이션</strong><span>러너스 하이</span></div>
      </div>
      <nav className={styles.nav}>
        {NAV.map((n) => {
          const active = n.href === "/student" ? pathname === "/student" : pathname.startsWith(n.href);
          return (
            <Link key={n.href} href={n.href} className={`${styles.navItem} ${active ? styles.navActive : ""}`} aria-current={active ? "page" : undefined}>
              <span className={styles.navIcon} aria-hidden="true">{n.icon}</span><span>{n.label}</span>
            </Link>
          );
        })}
      </nav>
      <div className={styles.sideFoot}>
        <strong>지금의 작은 집중이 더 큰 나를 만들어요.</strong>
        AI 지표는 참고용 추정치예요. 선택은 언제나 여러분의 몫입니다.
      </div>
    </aside>
  );
}

function TopBar({ me, today, onLogout }: { me: StudentMe; today: string; onLogout: () => void }) {
  const pathname = usePathname();
  const page = [...NAV].sort((a, b) => b.href.length - a.href.length).find((n) => pathname === n.href || pathname.startsWith(`${n.href}/`)) ?? NAV[0];
  return (
    <header className={styles.topbar}>
      <div>
        <h1 className={styles.pageTitle}>{page.title}</h1>
        <p className={styles.pageSub}>{page.sub}</p>
      </div>
      <div className={styles.topRight}>
        {me.dataSource === "LOCAL_TEST" && <span className={styles.testBadge}>로컬 테스트 데이터</span>}
        <strong className={styles.muted} style={{ fontVariantNumeric: "tabular-nums" }}>{formatDateLabel(today)}</strong>
        <button type="button" className={styles.account} onClick={onLogout} title="로그아웃">
          <span aria-hidden="true">●</span> {me.name} · 나가기
        </button>
      </div>
    </header>
  );
}
