"use client";

import {
  isAlertMessage,
  isStudentStatusMessage,
  supervisorTopics,
  type SupervisorAlert,
  type SupervisorMe,
} from "@runners-high/contracts";
import { useCallback, useEffect, useRef, useState } from "react";
import { ApiRequestError, type SupervisorApi } from "../../lib/supervisor/api";
import { StompClient, type ConnectionState } from "../../lib/supervisor/stomp";
import { applyAlertMessage, applySnapshot, applyStatusMessage, mergeAlerts, type StudentTable } from "../../lib/supervisor/store";

/** 연결이 정상이어도 지속 시간·최근 수신 표시를 맞추기 위한 보조 HTTP 동기화 주기 */
const RESYNC_INTERVAL_MS = 30_000;

export interface LiveState {
  readonly table: StudentTable;
  readonly alerts: readonly SupervisorAlert[];
  readonly connection: ConnectionState;
  readonly loading: boolean;
  readonly syncError: string | null;
  readonly lastSyncAt: number | null;
  readonly newAlerts: readonly SupervisorAlert[];
  resync(): Promise<void>;
  acknowledge(alertId: number): Promise<void>;
  dismissNewAlert(alertId: number): void;
}

/**
 * 최초 진입·재연결·주기마다 HTTP 로 전체 상태를 받고, 그 사이 변경은 WebSocket 메시지로 반영한다.
 * WebSocket 이벤트만으로 최종 상태를 복원하지 않는다.
 */
export function useSupervisorLive(
  api: SupervisorApi,
  wsUrl: string,
  token: string,
  me: SupervisorMe,
  onUnauthorized: () => void,
): LiveState {
  const [table, setTable] = useState<StudentTable>(() => new Map());
  const [alerts, setAlerts] = useState<SupervisorAlert[]>([]);
  const [connection, setConnection] = useState<ConnectionState>("connecting");
  const [loading, setLoading] = useState(true);
  const [syncError, setSyncError] = useState<string | null>(null);
  const [lastSyncAt, setLastSyncAt] = useState<number | null>(null);
  const [newAlerts, setNewAlerts] = useState<SupervisorAlert[]>([]);
  const unauthorizedRef = useRef(onUnauthorized);
  unauthorizedRef.current = onUnauthorized;

  const resync = useCallback(async () => {
    try {
      const [list, alertList] = await Promise.all([api.students(), api.alerts("ALL")]);
      setTable((prev) => applySnapshot(prev, list.students, list.serverTime));
      setAlerts((prev) => mergeAlerts(prev, alertList));
      setSyncError(null);
      setLastSyncAt(Date.now());
    } catch (e) {
      if (e instanceof ApiRequestError && e.status === 401) {
        unauthorizedRef.current();
        return;
      }
      setSyncError(e instanceof Error ? e.message : "상태를 불러오지 못했습니다.");
    } finally {
      setLoading(false);
    }
  }, [api]);

  useEffect(() => {
    void resync();
    const client = new StompClient({
      url: wsUrl,
      connectHeaders: { Authorization: `Bearer ${token}` },
      onStateChange: setConnection,
      onConnected: () => void resync(),
      onError: (message) => setSyncError(`실시간 연결 오류: ${message}`),
    });
    client.subscribe(supervisorTopics.students(me.institutionId), (body) => {
      const msg: unknown = safeParse(body);
      if (isStudentStatusMessage(msg)) setTable((prev) => applyStatusMessage(prev, msg));
    });
    client.subscribe(supervisorTopics.alerts(me.institutionId), (body) => {
      const msg: unknown = safeParse(body);
      if (!isAlertMessage(msg)) return;
      setAlerts((prev) => {
        const { alerts: next, isNew } = applyAlertMessage(prev, msg);
        if (isNew) {
          const alert = next.find((a) => a.alertId === msg.alertId);
          if (alert) setNewAlerts((t) => [...t.filter((x) => x.alertId !== alert.alertId), alert].slice(-4));
        }
        return next;
      });
    });
    client.activate();
    const timer = setInterval(() => void resync(), RESYNC_INTERVAL_MS);
    return () => {
      clearInterval(timer);
      client.deactivate();
    };
  }, [resync, wsUrl, token, me.institutionId]);

  const acknowledge = useCallback(async (alertId: number) => {
    const updated = await api.acknowledge(alertId);
    setAlerts((prev) => mergeAlerts(prev, [updated]));
    setNewAlerts((t) => t.filter((a) => a.alertId !== alertId));
  }, [api]);

  const dismissNewAlert = useCallback((alertId: number) => {
    setNewAlerts((t) => t.filter((a) => a.alertId !== alertId));
  }, []);

  return { table, alerts, connection, loading, syncError, lastSyncAt, newAlerts, resync, acknowledge, dismissNewAlert };
}

function safeParse(body: string): unknown {
  try {
    return JSON.parse(body);
  } catch {
    return null;
  }
}
