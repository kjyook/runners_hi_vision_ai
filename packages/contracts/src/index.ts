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
export * from "./supervisor.js";
export * from "./student.js";
