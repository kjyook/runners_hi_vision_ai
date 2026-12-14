import { useEffect, useRef, type ReactElement } from "react";
import type { AuthController } from "../auth/controller";
import type { PhotoRetentionController } from "../capture/retention-controller";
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
export function StudentApp({ auth, study, retention, onLogout }: { auth: AuthController; study: StudyWorkspaceController; retention: PhotoRetentionController; onLogout: () => void }) {
  const path = usePathname().replace(/\/+$/, "") || "/";
  // Route changes inside the SPA do not emit browser visibility or page transition events.
  const wasOnStudy = useRef(path === "/student/study");
  const leftStudy = useRef(false);
  useEffect(() => {
    const onStudy = path === "/student/study";
    if (wasOnStudy.current && !onStudy) leftStudy.current = true;
    if (onStudy && leftStudy.current) {
      leftStudy.current = false;
      void retention.resume();
    }
    wasOnStudy.current = onStudy;
  }, [path, retention]);
  const pages: Record<string, () => ReactElement> = {
    "/student": () => <HomeView />,
    "/student/study": () => <StudyView auth={auth} retention={retention} />,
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
