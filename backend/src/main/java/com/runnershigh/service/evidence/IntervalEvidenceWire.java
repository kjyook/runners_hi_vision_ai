package com.runnershigh.service.evidence;

import java.util.*;
import com.runnershigh.service.observations.ObservationFailure;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.ms;

/** Wire peer of packages/contracts/service/interval-evidence. Never authorization. */
public final class IntervalEvidenceWire {
    private IntervalEvidenceWire(){}
    public static final long RESERVATION_MS=120000;
    private static void require(boolean ok){if(!ok)throw new ObservationFailure("invalid_shape","intervalEvidence");}
    public static Map<String,Object> scope(Object raw){require(keys(raw,"facilityId","studentId","deviceId"));var v=copy(raw);require(v.values().stream().allMatch(com.runnershigh.service.observations.ObservationValues::id));return v;}
    public static Map<String,Object> source(Object raw){require(keys(raw,"intervalId","revision","batchId","contentHash"));var v=copy(raw);require(id(v.get("intervalId"))&&id(v.get("batchId"))&&count(v.get("revision"),1)&&hash(v.get("contentHash")));return v;}
    public static Map<String,Object> selection(Object raw){require(keys(raw,"schemaVersion","scope","source","evidenceId"));var v=copy(raw);require(count(v.get("schemaVersion"),1)&&countValue(v.get("schemaVersion"))==1&&id(v.get("evidenceId")));scope(v.get("scope"));source(v.get("source"));return v;}
    public static Map<String,Object> command(Object raw){require(keys(raw,"schemaVersion","scope","permitId","fence"));var v=copy(raw);require(count(v.get("schemaVersion"),1)&&countValue(v.get("schemaVersion"))==1&&id(v.get("permitId"))&&count(v.get("fence"),1));scope(v.get("scope"));return v;}
    public static Map<String,Object> permit(Object raw){
        require(keys(raw,"schemaVersion","permitId","fence","source","facilityId","studentId","deviceId","captureId","evidenceId","contentHash","capturedAt","mimeType","byteSize","reason","episodeKey","requestedAt","expiresAt"));var v=copy(raw);
        require(count(v.get("schemaVersion"),1)&&countValue(v.get("schemaVersion"))==1&&List.of("permitId","facilityId","studentId","deviceId","captureId","evidenceId").stream().allMatch(k->id(v.get(k)))&&count(v.get("fence"),1)&&hash(v.get("contentHash"))&&Objects.equals(v.get("mimeType"),"image/jpeg")&&count(v.get("byteSize"),1)&&countValue(v.get("byteSize"))<=16777216);
        source(v.get("source"));require(member(v.get("reason"),com.runnershigh.service.intervals.StudyIntervalWire.REASONS));
        require(v.get("episodeKey") instanceof String s&&!s.isEmpty()&&s.length()<=1024&&s.chars().noneMatch(c->c<32||c==127));
        require(instant(v.get("capturedAt"))&&instant(v.get("requestedAt"))&&instant(v.get("expiresAt"))&&compare(v.get("capturedAt"),v.get("requestedAt"))<=0&&ms(v.get("expiresAt"))-ms(v.get("requestedAt"))==RESERVATION_MS);return v;
    }
    static Map<String,Object> binding(Map<String,Object> permit){return EvidenceWire.binding(pick(permit,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash"));}
    static Map<String,Object> unavailable(String reason){return map("status","unavailable","reason",reason);}
}
