import type {
  SupervisionAlert, SupervisionClassroomList, SupervisionClassroomMembers, SupervisionOverview, SupervisionStudentDetail,
  SupervisionStudentReport,
} from "@runners-high/contracts";
import { request } from "../ui/http";

// 감독관 실시간 API 클라이언트(SPEC-018-WI-03·05). 세션 쿠키·CSRF 는 공통 http 가 처리한다.

export type AlertFilter = "open" | "acknowledged" | "all";

export interface SupervisionApi {
  classrooms(): Promise<SupervisionClassroomList>;
  overview(classroomId: string): Promise<SupervisionOverview>;
  student(studentId: string): Promise<SupervisionStudentDetail>;
  report(studentId: string, minutes?: number): Promise<SupervisionStudentReport>;
  alerts(filter?: AlertFilter): Promise<readonly SupervisionAlert[]>;
  acknowledge(alertId: string): Promise<SupervisionAlert>;
  // 반 관리(학습관 관리자)
  createClassroom(displayName: string): Promise<SupervisionClassroomMembers>;
  updateClassroom(classroomId: string, change: { displayName?: string; status?: "active" | "archived" }): Promise<SupervisionClassroomMembers>;
  members(classroomId: string): Promise<SupervisionClassroomMembers>;
  setStudents(classroomId: string, studentIds: readonly string[]): Promise<SupervisionClassroomMembers>;
  setTeachers(classroomId: string, teacherAccountIds: readonly string[]): Promise<SupervisionClassroomMembers>;
}

export function createSupervisionApi(facilityId: string, fetcher?: typeof fetch): SupervisionApi {
  const base = `/api/supervision/${encodeURIComponent(facilityId)}`;
  const id = (v: string) => encodeURIComponent(v);
  return {
    classrooms: () => request(`${base}/classrooms`, {}, fetcher),
    overview: (c) => request(`${base}/classrooms/${id(c)}`, {}, fetcher),
    student: (s) => request(`${base}/students/${id(s)}`, {}, fetcher),
    report: (s, minutes = 60) => request(`${base}/students/${id(s)}/report?minutes=${minutes}`, {}, fetcher),
    alerts: async (filter = "all") => (await request<{ alerts: readonly SupervisionAlert[] }>(`${base}/alerts?status=${filter}&limit=200`, {}, fetcher)).alerts,
    acknowledge: async (a) => (await request<{ alert: SupervisionAlert }>(`${base}/alerts/${id(a)}/acknowledge`, { method: "POST", body: {} }, fetcher)).alert,
    createClassroom: (displayName) => request(`${base}/classrooms`, { method: "POST", body: { displayName } }, fetcher),
    updateClassroom: (c, change) => request(`${base}/classrooms/${id(c)}`, { method: "POST", body: change }, fetcher),
    members: (c) => request(`${base}/classrooms/${id(c)}/members`, {}, fetcher),
    setStudents: (c, studentIds) => request(`${base}/classrooms/${id(c)}/students`, { method: "PUT", body: { studentIds } }, fetcher),
    setTeachers: (c, teacherAccountIds) => request(`${base}/classrooms/${id(c)}/teachers`, { method: "PUT", body: { teacherAccountIds } }, fetcher),
  };
}
