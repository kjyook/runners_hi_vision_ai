package com.runnershigh.service.reports;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Detached immutable published revisions. Implementations serialize facility/day and commit atomically. */
public interface ReportPublicationRepository {
    Map<String,Object> getLatest(String facilityId,String serviceDate);
    Map<String,Object> getRevision(String facilityId,String serviceDate,long revision);
    <T>T transaction(String facilityId,String serviceDate,Function<Transaction,T> operation);
    /** Records an attempted publication without creating or changing a published revision. */
    void recordRosterUnavailable(String facilityId,String serviceDate,String policyHash);
    List<Map<String,Object>> listPendingEvidence(String facilityId,String serviceDate);
    List<Map<String,Object>> listPendingEvidenceSelections(String facilityId,String serviceDate);
    void recordEvidenceDispatch(String facilityId,String serviceDate,List<Map<String,Object>> records);
    interface Transaction {
        Map<String,Object> getLatest();
        Map<String,Object> getSlot(String slot);
        Map<String,Object> getRevision(long revision);
        void putBundle(Map<String,Object> bundle,List<Map<String,Object>> intents);
        void putSlot(Map<String,Object> record);
        Map<String,Object> getEvidenceSelection(String workId);
        void putEvidenceSelection(Map<String,Object> state);
        void putEvidenceIntent(Map<String,Object> intent);
    }
}
