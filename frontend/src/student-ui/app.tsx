import type { ReactElement } from "react";
import type { AuthController } from "../auth/controller";
import type { StudyWorkspaceController } from "../study/controller";
import { Redirect, usePathname } from "../ui/router";
import { AssessmentView } from "./assessment-view";
import { DailyView } from "./daily-view";
import { HomeView } from "./home-view";
import { MonthlyView } from "./monthly-view";
import { PlanBoard } from "./plan-board";
import { SettingsView } from "./settings-view";
import { StudentShell } from "./shell";
import { StudyView } from "./study-view";
import { SubjectsView } from "./subjects-view";
import { WeeklyView } from "./weekly-view";

/** 학생 화면(SPEC-017 디자인, SPEC-018 데이터). 경로는 /student/** */
export function StudentApp({ auth, study, onLogout }: { auth: AuthController; study: StudyWorkspaceController; onLogout: () => void }) {
  const path = usePathname().replace(/\/+$/, "") || "/";
  const pages: Record<string, () => ReactElement> = {
    "/student": () => <HomeView />,
    "/student/study": () => <StudyView auth={auth} />,
    "/student/navigation": () => <PlanBoard />,
    "/student/reports/daily": () => <DailyView />,
    "/student/reports/weekly": () => <WeeklyView />,
    "/student/statistics": () => <MonthlyView />,
    "/student/assessment": () => <AssessmentView />,
    "/student/subjects": () => <SubjectsView />,
    "/student/settings": () => <SettingsView onLogout={onLogout} />,
  };
  const page = pages[path];
  if (!page) return <Redirect to="/student" />;
  return <StudentShell study={study} onLogout={onLogout}>{page()}</StudentShell>;
}
