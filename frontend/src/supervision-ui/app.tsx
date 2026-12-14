import type { LoginSessionView } from "@runners-high/contracts";
import { Redirect, usePathname } from "../ui/router";
import { AlertsPage } from "./alerts";
import { ClassroomsPage } from "./classrooms";
import { Dashboard } from "./dashboard";
import { MonitoringPage } from "./monitoring";
import { AnalysisPage, DailyReportPage, SettingsPage } from "./pages";
import { SupervisionShell } from "./shell";

/** 감독관(teacher·facility_admin) 화면. 학습관은 세션의 감독 권한 소속 중 첫 번째(여러 곳이면 선택 메뉴는 추후) */
export function SupervisionApp({ session, facilityId, facilityName, role, onLogout }: {
  session: LoginSessionView; facilityId: string; facilityName: string; role: "facility_admin" | "teacher"; onLogout: () => void;
}) {
  const path = usePathname();
  let page;
  switch (path) {
    case "/supervisor": page = <Dashboard />; break;
    case "/supervisor/monitoring": page = <MonitoringPage />; break;
    case "/supervisor/analysis": page = <AnalysisPage />; break;
    case "/supervisor/alerts": page = <AlertsPage />; break;
    case "/supervisor/daily-report": page = <DailyReportPage session={session} />; break;
    case "/supervisor/classrooms": page = <ClassroomsPage />; break;
    case "/supervisor/settings": page = <SettingsPage session={session} onRelogin={onLogout} />; break;
    default: return <Redirect to="/supervisor" />;
  }
  return (
    <SupervisionShell key={facilityId} facilityId={facilityId} facilityName={facilityName} role={role} loginId={session.loginId}
      onLogout={onLogout} onUnauthorized={onLogout}>
      {page}
    </SupervisionShell>
  );
}
