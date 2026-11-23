"use client";

import type { FocusFrameState } from "@runners-high/contracts";
import Link from "next/link";
import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { clamp01, STATE_TEXT } from "../../lib/student-nav/view";
import styles from "./nav.module.css";

// 학생 화면 공통 조각(SPEC-017): 불러오기 상태·빈 상태·SVG 차트. 차트는 라이브러리 없이 SVG 로 그린다(감독관 화면과 같은 방식).

export function cx(...names: (string | false | null | undefined)[]): string {
  return names.filter(Boolean).join(" ");
}

export type Load<T> =
  | { readonly kind: "loading" }
  | { readonly kind: "error"; readonly message: string }
  | { readonly kind: "ready"; readonly data: T };

/** 의존 값이 바뀌면 다시 불러오고, 늦게 도착한 이전 응답은 버린다. intervalMs 가 있으면 주기적으로 갱신 */
export function useLoad<T>(fetcher: () => Promise<T>, deps: readonly unknown[], intervalMs?: number): [Load<T>, () => void] {
  const [state, setState] = useState<Load<T>>({ kind: "loading" });
  const seq = useRef(0);
  const fetcherRef = useRef(fetcher);
  fetcherRef.current = fetcher;
  const run = useCallback((quiet: boolean) => {
    const id = ++seq.current;
    if (!quiet) setState({ kind: "loading" });
    fetcherRef.current()
      .then((data) => { if (id === seq.current) setState({ kind: "ready", data }); })
      .catch((e: unknown) => {
        if (id === seq.current) setState({ kind: "error", message: e instanceof Error ? e.message : "불러오지 못했습니다." });
      });
  }, []);
  useEffect(() => {
    run(false);
    if (!intervalMs) return;
    const t = setInterval(() => run(true), intervalMs);
    return () => clearInterval(t);
  }, [run, intervalMs, ...deps]);
  return [state, useCallback(() => run(true), [run])];
}

export function Placeholder({ children, error = false }: { children: ReactNode; error?: boolean }) {
  return <p className={cx(styles.placeholder, error && styles.error)} role={error ? "alert" : undefined}>{children}</p>;
}

export function LoadView<T>({ load, children, onRetry }: { load: Load<T>; children: (data: T) => ReactNode; onRetry?: () => void }) {
  if (load.kind === "loading") return <Placeholder>불러오는 중…</Placeholder>;
  if (load.kind === "error") {
    return (
      <div className={styles.placeholder}>
        <p className={styles.error} role="alert">{load.message}</p>
        {onRetry && <button type="button" className={styles.btn} onClick={onRetry}>다시 시도</button>}
      </div>
    );
  }
  return <>{children(load.data)}</>;
}

export function Card({ title, extra, children, className }: { title: ReactNode; extra?: ReactNode; children: ReactNode; className?: string }) {
  return (
    <section className={cx(styles.card, className)}>
      <div className={styles.cardHead}>
        <h2>{title}</h2>
        <span className={styles.spacer} />
        {extra}
      </div>
      {children}
    </section>
  );
}

/** 참고 지표 안내(추정치와 실제 기록 구분) */
export function EstimateNote({ children }: { children: ReactNode }) {
  return <p className={styles.notice}>ⓘ {children}</p>;
}

export function StateLegend({ states, extra }: { states: readonly FocusFrameState[]; extra?: { key: string; label: string }[] }) {
  return (
    <div className={styles.legend} aria-label="범례">
      {states.map((s) => <span key={s}><i className={styles[`c-${s}`]} />{STATE_TEXT[s]}</span>)}
      {(extra ?? []).map((e) => <span key={e.key}><i className={styles[`c-${e.key}`]} />{e.label}</span>)}
    </div>
  );
}

/** 진척률 링(0~1). value 가 null 이면 "-" */
export function Ring({ value, label, color = "#5b4fe0", size = 150 }: { value: number | null; label: string; color?: string; size?: number }) {
  const r = 58;
  const c = 2 * Math.PI * r;
  const v = clamp01(value);
  return (
    <svg className={styles.ring} style={{ width: size, height: size }} viewBox="0 0 150 150" role="img"
      aria-label={`${label} ${value === null ? "데이터 없음" : `${Math.round(v * 100)}%`}`}>
      <circle cx="75" cy="75" r={r} fill="none" stroke="#edf0f7" strokeWidth="14" />
      <circle cx="75" cy="75" r={r} fill="none" stroke={color} strokeWidth="14" strokeLinecap="round"
        strokeDasharray={`${c * v} ${c}`} transform="rotate(-90 75 75)" />
      <text x="75" y="80" textAnchor="middle" fontSize="30" fontWeight="800" fill="#1c2033">{value === null ? "-" : `${Math.round(v * 100)}%`}</text>
      <text x="75" y="104" textAnchor="middle" fontSize="12" fill="#6b7088">{label}</text>
    </svg>
  );
}

/** 반원 게이지(주간 순공률) */
export function Gauge({ value, label }: { value: number | null; label: string }) {
  const v = clamp01(value);
  const r = 90;
  const len = Math.PI * r;
  return (
    <svg className={styles.chart} viewBox="0 0 220 130" role="img" aria-label={`${label} ${value === null ? "데이터 없음" : `${Math.round(v * 100)}%`}`}>
      <path d="M 20 115 A 90 90 0 0 1 200 115" fill="none" stroke="#edf0f7" strokeWidth="18" strokeLinecap="round" />
      <path d="M 20 115 A 90 90 0 0 1 200 115" fill="none" stroke="#1fae8c" strokeWidth="18" strokeLinecap="round"
        strokeDasharray={`${len * v} ${len}`} />
      <text x="110" y="100" textAnchor="middle" fontSize="34" fontWeight="800" fill="#1c2033">{value === null ? "-" : `${Math.round(v * 100)}%`}</text>
    </svg>
  );
}

export interface BarSeries {
  readonly key: string;
  readonly label: string;
  readonly color: string;
  readonly values: readonly (number | null)[];
}

/** 묶은 막대(시간: 초 단위 값 → 시간 축). labels 와 values 길이가 같아야 한다 */
export function BarChart({ labels, series, height = 220, unit = "h", line, width = 420 }: {
  labels: readonly string[];
  /** SVG 기준 너비(좁은 카드는 작게 해야 글자가 읽힌다) */
  width?: number;
  series: readonly BarSeries[];
  height?: number;
  unit?: "h" | "%";
  /** 0~1 꺾은선(예: 몰입률) */
  line?: { label: string; color: string; values: readonly (number | null)[] };
}) {
  const W = width;
  const H = height;
  const L = 36;
  const R = line ? 36 : 10;
  const T = 14;
  const B = 28;
  const n = Math.max(1, labels.length);
  const max = Math.max(1, ...series.flatMap((s) => s.values.map((v) => v ?? 0)));
  const maxH = Math.max(1, Math.ceil(max / 3600));
  const step = [1, 2, 3, 5, 10, 20, 50, 100].find((v) => maxH / v <= 5) ?? 200;
  const scaleMax = unit === "h" ? Math.ceil(maxH / step) * step * 3600 : 1;
  const ticks = unit === "h" ? scaleMax / (step * 3600) : 4;
  const groupW = (W - L - R) / n;
  const barW = Math.max(3, Math.min(18, (groupW - 6) / Math.max(1, series.length)));
  const y = (v: number) => T + (1 - v / scaleMax) * (H - T - B);
  const ly = (v: number) => T + (1 - v) * (H - T - B);
  const points = line ? line.values.map((v, i) => (v === null ? null : [L + groupW * i + groupW / 2, ly(v)] as const)) : [];
  const path: string[] = [];
  let seg = "";
  points.forEach((p) => {
    if (!p) { if (seg) path.push(seg); seg = ""; return; }
    seg += `${seg ? "L" : "M"}${p[0]} ${p[1]}`;
  });
  if (seg) path.push(seg);
  return (
    <svg className={styles.chart} viewBox={`0 0 ${W} ${H}`} role="img"
      aria-label={series.map((s) => s.label).join("·") + (line ? `·${line.label}` : "")}>
      {Array.from({ length: ticks + 1 }, (_, i) => {
        const v = (scaleMax / ticks) * i;
        return (
          <g key={i}>
            <line x1={L} x2={W - R} y1={y(v)} y2={y(v)} stroke="#eceef5" />
            <text x={L - 6} y={y(v) + 4} textAnchor="end" fontSize="11" fill="#6b7088">
              {unit === "h" ? `${Math.round(v / 3600)}h` : `${Math.round(v * 100)}%`}
            </text>
          </g>
        );
      })}
      {line && [0, 0.5, 1].map((v) => (
        <text key={v} x={W - R + 6} y={ly(v) + 4} fontSize="11" fill={line.color}>{Math.round(v * 100)}%</text>
      ))}
      {labels.map((lab, i) => (
        <g key={lab + i}>
          {series.map((s, si) => {
            const v = s.values[i];
            if (v === null || v === undefined || v <= 0) return null;
            const x = L + groupW * i + (groupW - barW * series.length) / 2 + barW * si;
            return (
              <rect key={s.key} x={x} y={y(v)} width={barW - 1} height={Math.max(0, H - B - y(v))} rx="3" fill={s.color}>
                <title>{`${lab} ${s.label} ${unit === "h" ? `${Math.round(v / 60)}분` : `${Math.round(v * 100)}%`}`}</title>
              </rect>
            );
          })}
          {(n <= 16 || i % 2 === 0) && (
            <text x={L + groupW * i + groupW / 2} y={H - 8} textAnchor="middle" fontSize="11" fill="#6b7088">{lab}</text>
          )}
        </g>
      ))}
      {path.map((d, i) => <path key={i} d={d} fill="none" stroke={line?.color} strokeWidth="2" />)}
      {points.map((p, i) => p && <circle key={i} cx={p[0]} cy={p[1]} r="3.5" fill="#fff" stroke={line?.color} strokeWidth="2" />)}
    </svg>
  );
}

/** 0~1 비율을 같은 색의 농도로(히트맵). null = 미측정 */
export function heatColor(rate: number | null): string | undefined {
  if (rate === null) return undefined;
  const a = 0.12 + clamp01(rate) * 0.78;
  return `rgba(31, 174, 140, ${a.toFixed(2)})`;
}

/** 시간대별 몰입도 3분류 범례 */
export function GroupLegend() {
  return (
    <div className={styles.legend} aria-label="범례">
      <span><i className={styles["g-FOCUS"]} />몰입</span>
      <span><i className={styles["g-SUSPECT"]} />의심(판단 불가)</span>
      <span><i className={styles["g-NONFOCUS"]} />비몰입(엎드림·폰·이석)</span>
      <span><i className={styles["g-EMPTY"]} />측정 없음</span>
    </div>
  );
}

/** 일간·주간·월간 탭(레퍼런스 상단 탭) */
export function ReportTabs({ active, children }: { active: "daily" | "weekly" | "monthly"; children?: ReactNode }) {
  const tabs = [
    { key: "daily", href: "/student/reports/daily", label: "일간 레포트" },
    { key: "weekly", href: "/student/reports/weekly", label: "주간 레포트" },
    { key: "monthly", href: "/student/statistics", label: "월간 통계" },
  ] as const;
  return (
    <div className={styles.reportBar}>
      {children}
      <nav className={styles.tabs} aria-label="리포트 종류" style={{ marginLeft: "auto" }}>
        {tabs.map((t) => (
          <Link key={t.key} href={t.href} className={cx(styles.tab, active === t.key && styles.tabActive)} aria-current={active === t.key ? "page" : undefined}>{t.label}</Link>
        ))}
      </nav>
    </div>
  );
}

/** 0~1 값의 영역 꺾은선(현재 집중도). null 은 건너뛴다 */
export function Sparkline({ values, color = "#7c6cf0" }: { values: readonly (number | null)[]; color?: string }) {
  const pts = values.map((v, i) => (v === null ? null : [values.length <= 1 ? 0 : (i / (values.length - 1)) * 300, 80 - clamp01(v) * 70] as const))
    .filter((p): p is readonly [number, number] => p !== null);
  if (pts.length < 2) return null;
  const line = pts.map((p, i) => `${i ? "L" : "M"}${p[0].toFixed(1)} ${p[1].toFixed(1)}`).join(" ");
  const first = pts[0];
  const last = pts[pts.length - 1];
  if (!first || !last) return null;
  const area = `${line} L${last[0]} 90 L${first[0]} 90 Z`;
  return (
    <svg className={styles.spark} viewBox="0 0 300 90" preserveAspectRatio="none" role="img" aria-label="시간대별 몰입률 추이">
      <path d={area} fill={color} opacity="0.15" />
      <path d={line} fill="none" stroke={color} strokeWidth="2.5" vectorEffect="non-scaling-stroke" />
    </svg>
  );
}
