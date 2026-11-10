"use client";

import type { ReactNode } from "react";
import { CATEGORY_ICON, CATEGORY_LABEL } from "../../lib/supervisor/labels";
import type { BoardGroupKey } from "../../lib/supervisor/store";
import styles from "./supervisor.module.css";

export function cx(...names: (string | false | null | undefined)[]): string {
  return names.filter(Boolean).join(" ");
}

export const GROUP_LABEL: Record<BoardGroupKey, string> = { ...CATEGORY_LABEL, INACTIVE: "세션 없음·휴식" };
export const GROUP_ICON: Record<BoardGroupKey, string> = { ...CATEGORY_ICON, INACTIVE: "○" };

/** 분류 표시: 색 + 기호 + 텍스트(색에만 의존하지 않음) */
export function StatusBadge({ status, size = "md" }: { status: BoardGroupKey; size?: "sm" | "md" }) {
  return (
    <span className={cx(styles.badge, styles[`badge-${status}`], size === "sm" && styles.badgeSm)}>
      <span aria-hidden="true">{GROUP_ICON[status]}</span>
      {GROUP_LABEL[status]}
    </span>
  );
}

export function Placeholder({ children, error = false }: { children: ReactNode; error?: boolean }) {
  return (
    <p className={cx(styles.placeholder, error && styles.placeholderError)} role={error ? "alert" : "status"}>
      {children}
    </p>
  );
}
