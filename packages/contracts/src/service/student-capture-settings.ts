import {
  hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord, type ServiceValidation,
} from "./identity.js";

/** Explicit technical configuration; wire validity does not authorize a camera or adopt an operating policy. */
export interface StudentCaptureSettingsQuery {
  readonly schemaVersion: 1;
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
}
export interface StudentCaptureSamplingSettings {
  readonly version: string;
  readonly analysisScheduleVersion: string;
  readonly cadenceMs: number;
  readonly maxLatenessMs: number;
  readonly frameTimeoutMs: number;
  readonly processingTimeoutMs: number;
  readonly mimeType: "image/jpeg" | "image/png" | "image/webp";
  readonly targetScope: "assigned_study_place" | "unresolved";
}
export interface StudentCaptureStorageSettings {
  readonly version: string;
  readonly retentionDays: 7;
  readonly maxLocalImageBytes: number;
  /** Zero explicitly disables the reserve check; browser quota is not selected-folder free disk space. */
  readonly minFreeBytes: number;
  readonly maxTransferGraceMs: number;
}
export interface StudentCaptureCameraSettings {
  readonly width: number;
  readonly height: number;
  readonly jpegQuality: number;
}
export interface StudentCaptureClockSettings {
  readonly maxWallJumpMs: number;
  readonly frameTimingBudgetMs: number;
  readonly maxUncertaintyMs: number;
}
export interface StudentCaptureDeliverySettings {
  readonly maxRecords: number;
  readonly maxPayloadBytes: number;
  readonly maxAttempts: number;
  readonly retryDelayMs: number;
  readonly entryTtlMs: number;
  readonly ackRetentionMs: number;
  readonly leaseMs: number;
  readonly pollMs: number;
}
export interface StudentCaptureFacilitySettings {
  readonly facilityId: string;
  readonly capture: StudentCaptureSamplingSettings;
  readonly storage: StudentCaptureStorageSettings;
  readonly camera: StudentCaptureCameraSettings;
  readonly delivery: StudentCaptureDeliverySettings;
  readonly maintenanceIntervalMs: number;
}
export interface StudentCaptureSettings extends StudentCaptureFacilitySettings, StudentCaptureSettingsQuery {
  readonly policyVersion: string;
  readonly clock: StudentCaptureClockSettings;
}
export type StudentCaptureSettingsResult =
  | { readonly status: "ready"; readonly settings: StudentCaptureSettings; readonly observedAt: string }
  | { readonly status: "unavailable"; readonly reason: "settings_not_configured" }
  | { readonly status: "rejected"; readonly reason: "invalid_payload" | "unauthorized" | "device_denied" }
  | { readonly status: "retryable_error"; readonly reason: "dependency_failure" };

const MAX = Number.MAX_SAFE_INTEGER, TIMER_MAX = 2147483647;
const integer = (value: unknown, minimum: number, maximum = MAX): value is number =>
  typeof value === "number" && Number.isSafeInteger(value) && value >= minimum && value <= maximum;
const finite = (value: unknown, minimum: number, maximum = MAX): value is number =>
  typeof value === "number" && Number.isFinite(value) && value >= minimum && value <= maximum;
const version = (value: unknown): value is string => typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value) && !/[^A-Za-z0-9._:-]/.test(value);
const id = (value: unknown): value is string => isServiceId(value) && !/[^A-Za-z0-9_-]/.test(value);
const member = (value: unknown, choices: readonly string[]): value is string => typeof value === "string" && choices.includes(value);
const exact = (value: unknown, keys: readonly string[]): value is Record<string, unknown> =>
  isServiceRecord(value) && hasServiceKeys(value, keys) && Reflect.ownKeys(value).length === keys.length;
const scopeKeys = ["schemaVersion", "facilityId", "studentId", "deviceId"];
const facilityKeys = ["facilityId", "capture", "storage", "camera", "delivery", "maintenanceIntervalMs"];
function query(input: unknown): boolean {
  return exact(input, scopeKeys) && input.schemaVersion === 1 && [input.facilityId, input.studentId, input.deviceId].every(id);
}
function sampling(input: unknown): boolean {
  return exact(input, ["version", "analysisScheduleVersion", "cadenceMs", "maxLatenessMs", "frameTimeoutMs", "processingTimeoutMs", "mimeType", "targetScope"])
    && version(input.version) && version(input.analysisScheduleVersion)
    && integer(input.cadenceMs, 1, TIMER_MAX) && integer(input.maxLatenessMs, 0, input.cadenceMs - 1)
    && integer(input.frameTimeoutMs, 1, TIMER_MAX) && integer(input.processingTimeoutMs, 1, TIMER_MAX)
    && member(input.mimeType, ["image/jpeg", "image/png", "image/webp"])
    && member(input.targetScope, ["assigned_study_place", "unresolved"]);
}
function storage(input: unknown): boolean {
  return exact(input, ["version", "retentionDays", "maxLocalImageBytes", "minFreeBytes", "maxTransferGraceMs"])
    && version(input.version) && input.retentionDays === 7 && integer(input.maxLocalImageBytes, 1)
    && integer(input.minFreeBytes, 0) && integer(input.maxTransferGraceMs, 0, TIMER_MAX);
}
function camera(input: unknown): boolean {
  return exact(input, ["width", "height", "jpegQuality"]) && integer(input.width, 1, 8192)
    && integer(input.height, 1, 8192) && finite(input.jpegQuality, 0, 1);
}
function clock(input: unknown): boolean {
  return exact(input, ["maxWallJumpMs", "frameTimingBudgetMs", "maxUncertaintyMs"])
    && finite(input.maxWallJumpMs, 0) && finite(input.frameTimingBudgetMs, 0)
    && finite(input.maxUncertaintyMs, 0) && input.maxUncertaintyMs > 0;
}
function delivery(input: unknown): boolean {
  const keys = ["maxRecords", "maxPayloadBytes", "maxAttempts", "retryDelayMs", "entryTtlMs", "ackRetentionMs", "leaseMs", "pollMs"];
  return exact(input, keys) && keys.every(key => integer(input[key], key === "ackRetentionMs" ? 0 : 1, key === "pollMs" ? TIMER_MAX : MAX));
}
function configuration(input: Record<string, unknown>): boolean {
  return id(input.facilityId) && sampling(input.capture) && storage(input.storage) && camera(input.camera)
    && delivery(input.delivery) && integer(input.maintenanceIntervalMs, 1, TIMER_MAX);
}
function facility(input: unknown): boolean { return exact(input, facilityKeys) && configuration(input); }
function settings(input: unknown): boolean {
  return exact(input, ["schemaVersion", "policyVersion", ...facilityKeys, "studentId", "deviceId", "clock"])
    && input.schemaVersion === 1 && version(input.policyVersion) && id(input.studentId) && id(input.deviceId)
    && configuration(input) && clock(input.clock);
}
function result(input: unknown): boolean {
  if (exact(input, ["status", "settings", "observedAt"])) return input.status === "ready" && settings(input.settings) && isServiceInstant(input.observedAt);
  if (!exact(input, ["status", "reason"])) return false;
  return input.status === "unavailable" && input.reason === "settings_not_configured"
    || input.status === "rejected" && member(input.reason, ["invalid_payload", "unauthorized", "device_denied"])
    || input.status === "retryable_error" && input.reason === "dependency_failure";
}

/** Read data descriptors only: private, accessor and JS-only fields cannot disappear during serialization. */
function snapshot(input: unknown, ancestors = new Set<object>(), depth = 0): unknown {
  if (input === null || typeof input === "string" || typeof input === "boolean") return input;
  if (typeof input === "number") { if (!Number.isFinite(input)) throw new Error("invalid_capture_settings"); return input; }
  if (typeof input !== "object" || depth > 64 || ancestors.has(input)) throw new Error("invalid_capture_settings");
  const prototype = Object.getPrototypeOf(input);
  if (Array.isArray(input) ? prototype !== Array.prototype : prototype !== Object.prototype && prototype !== null) throw new Error("invalid_capture_settings");
  ancestors.add(input);
  try {
    const keys = Reflect.ownKeys(input);
    if (Array.isArray(input)) {
      if (keys.length !== input.length + 1 || keys.some(key => key !== "length" && (typeof key !== "string" || !/^(0|[1-9][0-9]*)$/.test(key)))) throw new Error("invalid_capture_settings");
      const values: unknown[] = [];
      for (let index = 0; index < input.length; index++) {
        const descriptor = Object.getOwnPropertyDescriptor(input, String(index));
        if (!descriptor?.enumerable || !("value" in descriptor)) throw new Error("invalid_capture_settings");
        values.push(snapshot(descriptor.value, ancestors, depth + 1));
      }
      return Object.freeze(values);
    }
    const value: Record<string, unknown> = {};
    for (const key of keys) {
      if (typeof key !== "string") throw new Error("invalid_capture_settings");
      const descriptor = Object.getOwnPropertyDescriptor(input, key);
      if (!descriptor?.enumerable || !("value" in descriptor)) throw new Error("invalid_capture_settings");
      Object.defineProperty(value, key, { enumerable: true, value: snapshot(descriptor.value, ancestors, depth + 1) });
    }
    return Object.freeze(value);
  } finally { ancestors.delete(input); }
}
function boundary<T>(input: unknown, valid: (value: unknown) => boolean): ServiceValidation<T> {
  try { const value = snapshot(input); if (valid(value)) return { ok: true, value: value as T }; } catch { /* Return a fixed, non-sensitive issue. */ }
  return { ok: false, issues: [{ code: "invalid_shape", path: "captureSettings" }] };
}
export function validateStudentCaptureSettingsQuery(input: unknown): ServiceValidation<StudentCaptureSettingsQuery> { return boundary(input, query); }
export function validateStudentCaptureSamplingSettings(input: unknown): ServiceValidation<StudentCaptureSamplingSettings> { return boundary(input, sampling); }
export function validateStudentCaptureSettings(input: unknown): ServiceValidation<StudentCaptureSettings> { return boundary(input, settings); }
export function validateStudentCaptureFacilitySettings(input: unknown): ServiceValidation<StudentCaptureFacilitySettings> { return boundary(input, facility); }
export function validateStudentCaptureSettingsResult(input: unknown): ServiceValidation<StudentCaptureSettingsResult> { return boundary(input, result); }
