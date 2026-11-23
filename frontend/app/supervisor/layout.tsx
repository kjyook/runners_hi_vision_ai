import type { Metadata } from "next";
import type { ReactNode } from "react";
import SupervisorShell from "./supervisor-shell";

export const metadata: Metadata = {
  title: "감독관 모니터링 · 러너스 하이",
  description: "기관별 학생 학습 상태와 비몰입 추정 알림을 확인하는 감독관 화면",
};

export default function SupervisorLayout({ children }: { children: ReactNode }) {
  return <SupervisorShell>{children}</SupervisorShell>;
}
