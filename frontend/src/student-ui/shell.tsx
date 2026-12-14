import type { StudentMe } from "@runners-high/contracts";
import { createContext, useContext, useEffect, useMemo, useState, type ReactNode } from "react";
import type { StudyWorkspaceController } from "../study/controller";
import { Link, useNow, usePathname } from "../ui/router";
import { createStudentNavApi, type StudentNavApi } from "./api";
import styles from "./nav.module.css";
import { formatDateLabel, todayKst } from "./view";

// 학생 화면 공통 틀(SPEC-017 디자인): 사이드바 · 상단바 · API·팀 학습 세션 공유. 로그인은 팀 계정 세션(ADR-0007).

export interface StudentContextValue {
  readonly api: StudentNavApi;
  readonly me: StudentMe;
  readonly now: Date;
  readonly today: string;
  /** 팀 학습 세션·기기 연결(시작·일시정지·재개·종료) */
  readonly study: StudyWorkspaceController;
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

export function StudentShell({ study, onLogout, children }: { study: StudyWorkspaceController; onLogout: () => void; children: ReactNode }) {
  const api = useMemo(() => createStudentNavApi(), []);
  const now = useNow(30_000);
  const [me, setMe] = useState<StudentMe | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    let cancelled = false;
    api.me().then((m) => { if (!cancelled) { setMe(m); setError(null); } })
      .catch((e: unknown) => { if (!cancelled) setError(e instanceof Error ? e.message : "학생 정보를 확인하지 못했습니다."); });
    return () => { cancelled = true; };
  }, [api]);
  if (!me) {
    return (
      <div className={styles.loginWrap}>
        <div className={styles.card} style={{ maxWidth: 420, width: "100%", background: "#fff" }}>
          <h2 style={{ marginTop: 0 }}>학습 내비게이션</h2>
          {error
            ? <><p className={styles.error} role="alert">{error}</p><button type="button" className={styles.btn} onClick={onLogout}>로그아웃</button></>
            : <p className={styles.muted}>학생 정보를 확인하고 있어요…</p>}
        </div>
      </div>
    );
  }
  const ctx: StudentContextValue = { api, me, now, today: todayKst(now), study };
  return (
    <StudentContext.Provider value={ctx}>
      <div className={styles.root}>
        <Sidebar />
        <div className={styles.content}>
          <TopBar me={me} today={ctx.today} onLogout={onLogout} />
          <main className={styles.main}>{children}</main>
        </div>
      </div>
    </StudentContext.Provider>
  );
}

function Sidebar() {
  const pathname = usePathname();
  return (
    <aside className={styles.sidebar} aria-label="학생 메뉴">
      <div className={styles.brand}>
        <span aria-hidden="true">✓</span>
        <div><strong>학습 내비게이션</strong></div>
      </div>
      <nav className={styles.nav}>
        {NAV.map((n) => {
          const active = n.href === "/student" ? pathname === "/student" : pathname.startsWith(n.href);
          return (
            <Link key={n.href} href={n.href} className={`${styles.navItem} ${active ? styles.navActive : ""}`} aria-current={active ? "page" : undefined}>
              <span aria-hidden="true">{n.icon}</span><span>{n.label}</span>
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
        {me.facilityName && <span className={styles.muted}>{me.facilityName}</span>}
        <strong className={styles.muted} style={{ fontVariantNumeric: "tabular-nums" }}>{formatDateLabel(today)}</strong>
        <button type="button" className={styles.account} onClick={onLogout} title="로그아웃">{me.name} · 로그아웃</button>
      </div>
    </header>
  );
}
