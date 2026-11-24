import {
  parseRegisterStudentDeviceRequest, parseConnectStudentDeviceRequest, parseDeviceConnectionMutation,
  parseDeviceRegistrationView, parseDeviceConnectionView, parseDeviceRegistrationError, deviceRegistrationErrorStatuses,
  type DeviceOwnerScope, type RegisterStudentDeviceRequest, type ConnectStudentDeviceRequest, type DeviceConnectionMutation,
  type DeviceRegistrationView, type DeviceConnectionView,
} from "@runners-high/contracts";
import { CookieJsonError, createCookieJsonClient, type CookieJsonOptions, type CookieJsonResponse } from "../shared/cookie-json.ts";
export interface StudentDeviceTransport {
  register(body: RegisterStudentDeviceRequest, signal: AbortSignal): Promise<DeviceRegistrationView>;
  connect(deviceId: string, body: ConnectStudentDeviceRequest, signal: AbortSignal): Promise<DeviceConnectionView>;
  connection(deviceId: string, scope: DeviceOwnerScope, signal: AbortSignal): Promise<DeviceConnectionView>;
  disconnect(deviceId: string, body: DeviceConnectionMutation, signal: AbortSignal): Promise<DeviceConnectionView>;
}
function devicePath(id: string): string {
  if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(id)) throw new CookieJsonError("invalid_input");
  return `/api/student-devices/${encodeURIComponent(id)}`;
}
export function createStudentDeviceTransport(options: CookieJsonOptions = {}): StudentDeviceTransport {
  const client = createCookieJsonClient(options);
  function parse<T>(response: CookieJsonResponse, parser: (body: unknown) => T | null, statuses: readonly number[]): T {
    if (!statuses.includes(response.status)) {
      const error = parseDeviceRegistrationError(response.body);
      throw new CookieJsonError(error && deviceRegistrationErrorStatuses[error.code] === response.status ? error.code : "invalid_response", response.status);
    }
    const value = parser(response.body); if (!value) throw new CookieJsonError("invalid_response"); return value;
  }
  return {
    async register(body, signal) {
      const checked = parseRegisterStudentDeviceRequest(body); if (!checked) throw new CookieJsonError("invalid_input");
      return parse(await client.post("/api/student-devices/register", checked, signal), parseDeviceRegistrationView, [200, 201]);
    },
    async connect(deviceId, body, signal) {
      const checked = parseConnectStudentDeviceRequest(body); if (!checked) throw new CookieJsonError("invalid_input");
      return parse(await client.post(`${devicePath(deviceId)}/connect`, checked, signal), parseDeviceConnectionView, [200]);
    },
    async connection(deviceId, scope, signal) {
      const checked = parseRegisterStudentDeviceRequest({ ...scope, requestId: "read" }); if (!checked) throw new CookieJsonError("invalid_input");
      return parse(await client.get(`${devicePath(deviceId)}/connection?facilityId=${encodeURIComponent(scope.facilityId)}&studentId=${encodeURIComponent(scope.studentId)}`, signal), parseDeviceConnectionView, [200]);
    },
    async disconnect(deviceId, body, signal) {
      const checked = parseDeviceConnectionMutation(body); if (!checked) throw new CookieJsonError("invalid_input");
      return parse(await client.post(`${devicePath(deviceId)}/disconnect`, checked, signal), parseDeviceConnectionView, [200]);
    },
  };
}
