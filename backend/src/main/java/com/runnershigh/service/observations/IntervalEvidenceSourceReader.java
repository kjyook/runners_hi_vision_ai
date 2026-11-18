package com.runnershigh.service.observations;

import java.util.*;
import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.evidence.IntervalEvidenceWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Bounded exact locator for sparse-photo requests, including a prior operating day after reconnect. */
public final class IntervalEvidenceSourceReader {
    private final JdbcTemplate jdbc;
    public IntervalEvidenceSourceReader(JdbcTemplate jdbc){this.jdbc=Objects.requireNonNull(jdbc);}
    public Map<String,Object> period(SessionBoundTransactions.Context ctx,Map<String,Object> rawScope,Map<String,Object> rawSource){
        ctx.requireJdbc(jdbc);var scope=IntervalEvidenceWire.scope(rawScope);var source=IntervalEvidenceWire.source(rawSource);
        if(!ctx.action().equals("observation.write")||!(ctx.authorization().scope() instanceof AccessDecision.StudentsScope granted)||!granted.facilityId().equals(scope.get("facilityId"))||!granted.studentIds().contains(scope.get("studentId")))throw new IllegalStateException("dependency_failure");
        try(var boundary=ObservationJdbcBoundary.capture(jdbc)){try{
            var rows=jdbc.queryForList("""
                SELECT r.* FROM rhv_study_interval_revision r JOIN rhv_study_interval_root root
                  ON root.interval_id=r.interval_id AND root.latest_revision=r.interval_revision AND root.latest_hash=r.content_hash
                WHERE r.interval_id=? AND r.interval_revision=? AND r.batch_id=? AND r.content_hash=?
                  AND r.facility_id=? AND r.student_id=? AND r.device_id=? AND r.account_id=?
                LIMIT 2
                """,source.get("intervalId"),source.get("revision"),source.get("batchId"),source.get("contentHash"),scope.get("facilityId"),scope.get("studentId"),scope.get("deviceId"),ctx.authorization().accountId());
            if(rows.isEmpty())return null;if(rows.size()!=1)throw new IllegalStateException("dependency_failure");var row=rows.getFirst();
            if(!count(row.get("canonical_bytes"),1)||countValue(row.get("canonical_bytes"))>StudyIntervalWire.MAX_BYTES||!(row.get("packed_payload") instanceof byte[] packed)||packed.length>StudyIntervalWire.MAX_BYTES+1024)throw new IllegalStateException("dependency_failure");
            var batch=StudyIntervalWire.batch(StudyIntervalPayload.unpack(packed,(int)countValue(row.get("canonical_bytes")),StudyIntervalWire.MAX_BYTES,(String)source.get("contentHash")));
            if(!pick(object(batch.get("scope")),"facilityId","studentId","deviceId").equals(scope)||!Objects.equals(batch.get("intervalId"),source.get("intervalId"))||!Objects.equals(batch.get("batchId"),source.get("batchId"))||countValue(batch.get("revision"))!=countValue(source.get("revision")))throw new IllegalStateException("dependency_failure");
            return object(batch.get("period"));
        }finally{boundary.check();}}
    }
}
