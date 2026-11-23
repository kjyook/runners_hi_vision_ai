"use client";

import type { ReactNode } from "react";
import { LABEL_TEXT, type LabelKey } from "../../lib/supervisor/view";
import styles from "./supervisor.module.css";

export function cx(...names: (string | false | null | undefined)[]): string {
  return names.filter(Boolean).join(" ");
}

/** 상태 배지: 색 + 텍스트(색에만 의존하지 않음) */
export function LabelBadge({ label }: { label: LabelKey }) {
  return <span className={cx(styles.badge, styles[`s-${label}`])}>{LABEL_TEXT[label]}</span>;
}

export function Placeholder({ children, error = false }: { children: ReactNode; error?: boolean }) {
  return <p className={cx(styles.placeholder, error && styles.error)} role={error ? "alert" : "status"}>{children}</p>;
}
