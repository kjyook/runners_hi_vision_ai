import type { Metadata } from "next";
import type { ReactNode } from "react";
import StudentShell from "./student-shell";

export const metadata: Metadata = {
  title: "학습 내비게이션 · 러너스 하이",
  description: "학습 계획·진도·리포트와 학습 경로 참고 지표를 보여 주는 학생 화면",
};

export default function StudentLayout({ children }: { children: ReactNode }) {
  return <StudentShell>{children}</StudentShell>;
}
