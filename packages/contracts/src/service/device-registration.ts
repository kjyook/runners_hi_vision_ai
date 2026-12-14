import { hasServiceKeys, isServiceId, isServiceInstant, isServiceRecord } from './identity.js';
import type { CaptureSubmission } from './observation.js';

export type DeviceOwnerScope = Pick<CaptureSubmission, 'facilityId' | 'studentId'>;
export interface RegisterStudentDeviceRequest extends DeviceOwnerScope { readonly requestId: string }
export interface DeviceRegistrationMutation extends RegisterStudentDeviceRequest { readonly expectedRegistrationRevision: number }
export interface ConnectStudentDeviceRequest extends DeviceRegistrationMutation {
  readonly renewalOfConnectionRevision?: number;
}
export interface DeviceConnectionMutation extends DeviceRegistrationMutation { readonly expectedConnectionRevision: number }
export interface DeviceRegistrationView extends DeviceOwnerScope {
  readonly schemaVersion: 1; readonly deviceId: string; readonly registrationRevision: number;
  readonly registeredAt: string; readonly expiresAt: string; readonly revokedAt: string | null;
  readonly checkedAt: string; readonly status: 'active' | 'revoked' | 'expired';
}
export interface DeviceConnectionView extends DeviceOwnerScope {
  readonly schemaVersion: 1; readonly deviceId: string; readonly registrationRevision: number;
  readonly connectionRevision: number; readonly connectedAt: string; readonly expiresAt: string;
  readonly disconnectedAt: string | null; readonly checkedAt: string;
  readonly status: 'connected' | 'disconnected' | 'expired';
}
export const deviceRegistrationLimits = Object.freeze({ jsonBytes: 8192, maxRevision: Number.MAX_SAFE_INTEGER });
const exact = (v: unknown, keys: readonly string[]): v is Record<string, unknown> => isServiceRecord(v) && hasServiceKeys(v, keys);
export const isDeviceRevision = (v: unknown): v is number => typeof v === 'number' && Number.isSafeInteger(v) && v >= 1;
const owner = (v: Record<string, unknown>) => isServiceId(v.facilityId) && isServiceId(v.studentId);
export function parseDeviceOwnerScope(v: unknown): DeviceOwnerScope | null {
  return exact(v, ['facilityId','studentId']) && owner(v) ? { facilityId: v.facilityId as string, studentId: v.studentId as string } : null;
}
export function parseRegisterStudentDeviceRequest(v: unknown): RegisterStudentDeviceRequest | null {
  return exact(v, ['facilityId','studentId','requestId']) && owner(v) && isServiceId(v.requestId)
    ? { facilityId: v.facilityId as string, studentId: v.studentId as string, requestId: v.requestId } : null;
}
export function parseDeviceRegistrationMutation(v: unknown): DeviceRegistrationMutation | null {
  if (!exact(v, ['facilityId','studentId','requestId','expectedRegistrationRevision']) || !owner(v) || !isServiceId(v.requestId) || !isDeviceRevision(v.expectedRegistrationRevision)) return null;
  return { facilityId: v.facilityId as string, studentId: v.studentId as string, requestId: v.requestId, expectedRegistrationRevision: v.expectedRegistrationRevision };
}
export function parseConnectStudentDeviceRequest(v: unknown): ConnectStudentDeviceRequest | null {
  const legacy = parseDeviceRegistrationMutation(v);
  if (legacy) return legacy;
  if (!exact(v, ['facilityId','studentId','requestId','expectedRegistrationRevision','renewalOfConnectionRevision'])
    || !isDeviceRevision(v.renewalOfConnectionRevision)) return null;
  const { renewalOfConnectionRevision, ...registration } = v;
  const request = parseDeviceRegistrationMutation(registration);
  return request ? { ...request, renewalOfConnectionRevision } : null;
}
export function parseDeviceConnectionMutation(v: unknown): DeviceConnectionMutation | null {
  if (!exact(v, ['facilityId','studentId','requestId','expectedRegistrationRevision','expectedConnectionRevision']) || !owner(v) || !isServiceId(v.requestId) || !isDeviceRevision(v.expectedRegistrationRevision) || !isDeviceRevision(v.expectedConnectionRevision)) return null;
  return { facilityId: v.facilityId as string, studentId: v.studentId as string, requestId: v.requestId, expectedRegistrationRevision: v.expectedRegistrationRevision, expectedConnectionRevision: v.expectedConnectionRevision };
}
const viewKeys = ['schemaVersion','deviceId','facilityId','studentId','registrationRevision','registeredAt','expiresAt','revokedAt','checkedAt','status'];
export function parseDeviceRegistrationView(v: unknown): DeviceRegistrationView | null {
  if (!exact(v, viewKeys) || v.schemaVersion !== 1 || !owner(v) || !isServiceId(v.deviceId) || !isDeviceRevision(v.registrationRevision)
    || !isServiceInstant(v.registeredAt) || !isServiceInstant(v.expiresAt) || !isServiceInstant(v.checkedAt)
    || v.registeredAt >= v.expiresAt || v.registeredAt > v.checkedAt
    || !(v.revokedAt === null || (isServiceInstant(v.revokedAt) && v.registeredAt <= v.revokedAt && v.revokedAt <= v.checkedAt))) return null;
  const status = v.revokedAt !== null ? 'revoked' : v.checkedAt >= v.expiresAt ? 'expired' : 'active';
  if (v.status !== status) return null;
  return { ...v } as unknown as DeviceRegistrationView;
}
export function parseDeviceConnectionView(v: unknown): DeviceConnectionView | null {
  if (!exact(v, ['schemaVersion','deviceId','facilityId','studentId','registrationRevision','connectionRevision','connectedAt','expiresAt','disconnectedAt','checkedAt','status'])
    || v.schemaVersion !== 1 || !owner(v) || !isServiceId(v.deviceId) || !isDeviceRevision(v.registrationRevision) || !isDeviceRevision(v.connectionRevision)
    || !isServiceInstant(v.connectedAt) || !isServiceInstant(v.expiresAt) || !isServiceInstant(v.checkedAt)
    || v.connectedAt >= v.expiresAt || v.connectedAt > v.checkedAt
    || !(v.disconnectedAt === null || (isServiceInstant(v.disconnectedAt) && v.connectedAt <= v.disconnectedAt && v.disconnectedAt <= v.checkedAt))) return null;
  const status = v.disconnectedAt !== null ? 'disconnected' : v.checkedAt >= v.expiresAt ? 'expired' : 'connected';
  if (v.status !== status) return null;
  return { ...v } as unknown as DeviceConnectionView;
}
export const deviceRegistrationErrorStatuses = Object.freeze({ invalid_input:400, unauthenticated:401, csrf_rejected:403, device_denied:403, forbidden:403, version_conflict:409, request_conflict:409, proof_required:403, not_connected:409, capacity_exceeded:409, temporarily_unavailable:503 });
export type DeviceRegistrationErrorCode = keyof typeof deviceRegistrationErrorStatuses;
export function parseDeviceRegistrationError(v: unknown): { readonly code: DeviceRegistrationErrorCode } | null {
  return exact(v, ['code']) && typeof v.code === 'string' && Object.hasOwn(deviceRegistrationErrorStatuses, v.code) ? { code: v.code as DeviceRegistrationErrorCode } : null;
}
export function createDeviceRegistrationFixture(): DeviceRegistrationView {
  return { schemaVersion:1,deviceId:'device-a',facilityId:'facility-a',studentId:'student-a',registrationRevision:1,registeredAt:'2026-11-03T00:00:00.000Z',expiresAt:'2026-11-10T00:00:00.000Z',revokedAt:null,checkedAt:'2026-11-03T00:00:00.000Z',status:'active' };
}
