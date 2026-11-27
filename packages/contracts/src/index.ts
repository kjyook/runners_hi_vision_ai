export interface HealthResponse {
  readonly status: "ok";
  readonly service: "runners-high-backend";
}

export function isHealthResponse(value: unknown): value is HealthResponse {
  return (
    typeof value === "object" &&
    value !== null &&
    "status" in value &&
    value.status === "ok" &&
    "service" in value &&
    value.service === "runners-high-backend"
  );
}

export * from "./vision.js";

export * from "./service/identity.js";
export * from "./service/access.js";
export * from "./service/roster.js";
export * from "./service/fixtures.js";
export * from "./service/auth-session.js";
export * from "./service/roster-management.js";
export * from "./service/observation.js";
export * from "./service/study-session.js";
export * from "./service/study-read-models.js";
export * from "./service/study-fixtures.js";

export * from "./service/device-registration.js";

export * from "./service/study-commands.js";
export * from "./service/capture-provenance.js";
export * from "./service/capture-clock.js";

export * from "./service/observation-intake.js";

export * from "./service/evidence.js";

export * from "./service/student-capture-settings.js";
export * from "./service/capture-plan-policy.js";
export * from "./service/capture-plan-event.js";
export * from "./service/report-content.js";
export * from "./service/report-confirmation.js";
export * from "./service/study-interval.js";
export * from "./service/study-interval-merge.js";
export * from "./service/study-sync.js";
export * from "./service/bounded-report.js";
export * from "./service/interval-evidence.js";
export * from "./service/teacher-interval-evidence.js";
export * from "./service/report-interval-evidence.js";
export * from "./service/teacher-observations.js";

export * from "./supervisor.js";
export * from "./student.js";
export * from "./supervision.js";
export * from "./local-photo-relay.js";
