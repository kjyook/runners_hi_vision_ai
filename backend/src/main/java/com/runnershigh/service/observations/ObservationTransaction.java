package com.runnershigh.service.observations;

import java.util.List;
import java.util.Map;

/** Same-connection callback capability. Adapters must reject use after callback return. */
public interface ObservationTransaction {
    String accountId();
    String receivedAt();
    Map<String,Object> getCapture(String captureId);
    void putCapture(Map<String,Object> capture);
    /** Resolves an alias to its canonical observation. */
    Map<String,Object> getObservation(String observationId);
    Map<String,Object> getObservationRevision(String captureId, long analysisRevision);
    List<Map<String,Object>> listCaptureObservations(String captureId);
    void putObservation(Map<String,Object> observation);
    void putObservationAlias(String aliasId, String canonicalObservationId);
    Map<String,Object> getSessionEvent(String eventId, long eventRevision);
    List<Map<String,Object>> listEventRevisions(String eventId);
    List<Map<String,Object>> listSessionEvents(String sessionId);
    void putSessionEvent(Map<String,Object> event);
    boolean isCommandOwnedEvent(String eventId);
    boolean isCommandOwnedSession(String sessionId);
}
