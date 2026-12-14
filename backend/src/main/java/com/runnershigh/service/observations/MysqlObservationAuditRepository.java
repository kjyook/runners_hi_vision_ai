package com.runnershigh.service.observations;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static com.runnershigh.service.observations.ObservationValues.*;

/** First assessments share the authoritative intake transaction. Never starts another transaction. */
@Repository
@LegacyStorageFixtureOnly
public class MysqlObservationAuditRepository {
    private final JdbcTemplate jdbc;
    private final MysqlCaptureStreamRepository streams;
    private final MysqlCaptureClockRepository clocks;
    private final Consumer<String> checkpoint;
    @org.springframework.beans.factory.annotation.Autowired
    public MysqlObservationAuditRepository(JdbcTemplate jdbc,MysqlCaptureStreamRepository streams,MysqlCaptureClockRepository clocks) {
        this(jdbc,streams,clocks,ignored->{});
    }
    MysqlObservationAuditRepository(JdbcTemplate jdbc,MysqlCaptureStreamRepository streams,MysqlCaptureClockRepository clocks,Consumer<String> checkpoint) {
        this.jdbc=Objects.requireNonNull(jdbc);this.streams=Objects.requireNonNull(streams);this.clocks=Objects.requireNonNull(clocks);this.checkpoint=Objects.requireNonNull(checkpoint);
    }
    private static IllegalStateException failure(){return new IllegalStateException("dependency_failure");}
    private static void require(boolean value){if(!value)throw failure();}
    private static String text(Map<String,Object> row,String key){Object value=row.get(key);require(value instanceof String);return (String)value;}
    private static long integer(Map<String,Object> row,String key,long minimum){Object value=row.get(key);require(count(value,minimum));return countValue(value);}
    private static long timestamp(Map<String,Object> row,String key){Object value=row.get(key);require(number(value,-MAX,MAX)&&((Number)value).doubleValue()==Math.rint(((Number)value).doubleValue()));return ((Number)value).longValue();}
    private static long epoch(Object value){require(instant(value));return Instant.parse((String)value).toEpochMilli();}
    private static String identifier(String value){require(id(value));return value;}
    private static Map<String,Object> submission(Map<String,Object> record){return object(record.get("submission"));}
    private record Source(Map<String,Object> row,Map<String,Object> original,Map<String,Object> scope,long commit,long boundary) {}

    public <T>T access(SessionBoundTransactions.Context context,Function<Access,T> operation) {
        try(var bound=ObservationJdbcBoundary.capture(jdbc)) {
            Objects.requireNonNull(context);require("observation.write".equals(context.action())&&context.authorization().scope() instanceof AccessDecision.StudentsScope);
            var access=new Access(context,bound);
            try {T result=Objects.requireNonNull(operation).apply(access);access.alive();return result;}
            finally {access.active=false;}
        }
    }
    public final class Access {
        private final SessionBoundTransactions.Context context;
        private final ObservationJdbcBoundary.Bound bound;
        private final String account;
        private boolean active=true;
        private Access(SessionBoundTransactions.Context context,ObservationJdbcBoundary.Bound bound) {
            this.context=context;this.bound=bound;account=context.authorization().accountId();require(id(account));
        }
        private void alive(){require(active);bound.check();require("observation.write".equals(context.action())&&Objects.equals(account,context.authorization().accountId()));context.now();}
        private List<Map<String,Object>> rows(String sql,Object... values){alive();var result=jdbc.queryForList(sql+" FOR UPDATE",values);alive();return result;}
        private Map<String,Object> one(List<Map<String,Object>> values){require(values.size()<=1);return values.isEmpty()?null:values.getFirst();}
        private int update(String sql,Object... values){alive();int changed=jdbc.update(sql,values);alive();return changed;}
        private void scope(Map<String,Object> value){
            alive();var grant=context.authorization().scope();require(grant instanceof AccessDecision.StudentsScope students
                    &&Objects.equals(students.facilityId(),value.get("facilityId"))&&students.studentIds().contains(value.get("studentId")));
        }
        private long[] boundary(){
            var markers=rows("SELECT singleton,legacy_max_revision FROM rhv_assessment_legacy_boundary");require(markers.size()==1);
            require(integer(markers.getFirst(),"singleton",1)==1);long legacy=integer(markers.getFirst(),"legacy_max_revision",0);
            var revisions=rows("SELECT singleton,revision FROM rhv_intake_revision");require(revisions.size()==1&&integer(revisions.getFirst(),"singleton",1)==1);
            long current=integer(revisions.getFirst(),"revision",0);require(legacy<=current);return new long[]{legacy,current};
        }
        private Map<String,Object> captureRow(String id){return one(rows("SELECT * FROM rhv_capture WHERE capture_id=? OR payload_capture_id=?",identifier(id),id));}
        private Map<String,Object> observationRow(String id){return one(rows("SELECT * FROM rhv_observation WHERE observation_id=? OR payload_observation_id=?",identifier(id),id));}
        private Map<String,Object> auditRow(boolean capture,String id){
            String table=capture?"rhv_capture_assessment_audit":"rhv_observation_assessment_audit",key=capture?"capture_id":"observation_id",reverse=capture?"payload_capture_id":"payload_observation_id";
            return one(rows("SELECT * FROM "+table+" WHERE "+key+"=? OR "+reverse+"=?",identifier(id),id));
        }
        private Source source(boolean capture,String id){
            var limits=boundary();var row=capture?captureRow(id):observationRow(id);
            if(row==null){require(auditRow(capture,id)==null);throw failure();}
            try {
                var original=capture?ObservationWire.storedCapture(json(text(row,"record_json"))):ObservationWire.scopedObservation(ObservationStoredNumbers.focusRevision(object(json(text(row,"record_json"))),false));
                var revision=capture?original:object(original.get("revision"));var s=submission(revision);String key=capture?"captureId":"observationId",column=capture?"capture_id":"observation_id";
                var owner=capture?copy(pick(s,"facilityId","studentId","deviceId")):ObservationWire.scope(original.get("scope"));scope(owner);
                require(Objects.equals(s.get(key),id)&&Objects.equals(row.get(column),id)&&Objects.equals(row.get(capture?"payload_capture_id":"payload_observation_id"),id)
                        &&Objects.equals(row.get("account_id"),account)&&timestamp(row,"received_at_ms")==epoch(revision.get("receivedAt")));
                for(String field:new String[]{"facilityId","studentId","deviceId"})require(Objects.equals(owner.get(field),row.get(snake(field))));
                if(!capture){
                    require(Objects.equals(row.get("capture_id"),s.get("captureId"))&&Objects.equals(row.get("payload_capture_id"),s.get("captureId"))
                            &&integer(row,"analysis_revision",1)==countValue(s.get("analysisRevision")));
                    var keyRow=one(rows("SELECT observation_id,capture_id,key_kind FROM rhv_observation_key WHERE observation_id=?",id));
                    require(keyRow!=null&&Objects.equals(keyRow.get("observation_id"),id)&&Objects.equals(keyRow.get("capture_id"),s.get("captureId"))&&Objects.equals(keyRow.get("key_kind"),"canonical"));
                }
                long commit=integer(row,"commit_revision",1);require(commit<=limits[1]);
                return new Source(row,capture?original:map("scope",owner,"revision",revision),owner,commit,limits[0]);
            }catch(RuntimeException invalid){throw failure();}
        }
        private Map<String,Object> checked(boolean capture,Map<String,Object> row,Source source){
            try {
                var audit=capture?ObservationAuditRecords.capture(json(text(row,"record_json"))):ObservationAuditRecords.observation(ObservationStoredNumbers.focusRevision(object(json(text(row,"record_json"))),false));
                var original=capture?object(audit.get("capture")):map("scope",audit.get("scope"),"revision",audit.get("revision"));
                var originalRevision=capture?original:object(original.get("revision"));var s=submission(originalRevision);String id=text(s,capture?"captureId":"observationId");
                require(original.equals(source.original())&&Objects.equals(audit.get("accountId"),source.row().get("account_id"))&&Objects.equals(audit.get("accountId"),row.get("account_id"))
                        &&Objects.equals(audit.get("accountId"),row.get("payload_account_id"))&&Objects.equals(row.get(capture?"capture_id":"observation_id"),id)
                        &&Objects.equals(row.get(capture?"payload_capture_id":"payload_observation_id"),id)&&Objects.equals(row.get("assessment_policy_version"),audit.get("assessmentPolicyVersion"))
                        &&timestamp(row,"assessed_at_ms")==epoch(audit.get("assessedAt")));
                for(String field:new String[]{"facilityId","studentId","deviceId"})require(Objects.equals(source.scope().get(field),row.get(snake(field))));
                if(capture){
                    require(Objects.equals(row.get("known_capture_stream_id"),audit.get("knownCaptureStreamId"))&&Objects.equals(row.get("known_clock_sync_id"),audit.get("knownClockSyncId")));
                    captureReferences(audit);
                }else require(Objects.equals(row.get("model_registry_version"),audit.get("modelRegistryVersion")));
                return audit;
            }catch(RuntimeException invalid){throw failure();}
        }
        private void captureReferences(Map<String,Object> audit){
            var stored=object(audit.get("capture"));var capture=submission(stored);var evidence=object(audit.get("evidence"));Map<String,Object> stream=null,clock=null;
            if(audit.get("knownCaptureStreamId")!=null){stream=streams.access(context,a->a.byId(text(audit,"knownCaptureStreamId")));require(stream!=null);}
            if(audit.get("knownClockSyncId")!=null){clock=clocks.access(context,a->a.bySyncId(text(audit,"knownClockSyncId")));require(clock!=null);}
            var policy=object(audit.get("policy"));String end=stream==null?null:clock==null?text(object(stream.get("binding")),"validUntil"):text(evidence,"intervalEnd");
            var decision=ObservationCaptureAssessment.assess(capture,text(audit,"accountId"),text(audit,"assessedAt"),stream,end,clock,
                    new ObservationCaptureAssessment.Policy(text(policy,"version"),((Number)policy.get("maxUncertaintyMs")).doubleValue(),((Number)policy.get("frameTimingBudgetMs")).doubleValue()));
            require(Objects.equals(decision.captureStreamId(),audit.get("knownCaptureStreamId"))&&Objects.equals(decision.clockSyncId(),audit.get("knownClockSyncId"))&&decision.evidence().equals(evidence));
            var expected=map("scope",copy(pick(capture,"facilityId","studentId","deviceId")),"captureId",capture.get("captureId"),"capturedAt",capture.get("capturedAt"),"sessionId",capture.get("sessionId"),
                    "associationStatus",stored.get("associationStatus"),"assignmentRevision",stored.get("assignmentRevision"),"timeTrust",stored.get("timeTrust"));
            require(decision.assessment().equals(expected));
        }
        public Map<String,Object> capture(String id){return read(true,id);}
        public Map<String,Object> observation(String canonicalObservationId){return read(false,canonicalObservationId);}
        private Map<String,Object> read(boolean capture,String id){
            var source=source(capture,id);var row=auditRow(capture,id);
            if(row==null){require(source.commit()<=source.boundary());return null;}
            return checked(capture,row,source);
        }
        public void insertCapture(Map<String,Object> input,int maximum){insert(true,input,maximum);}
        public void insertObservation(Map<String,Object> input,int maximum){insert(false,input,maximum);}
        private void insert(boolean capture,Map<String,Object> input,int maximum){
            alive();require(maximum>0);var audit=capture?ObservationAuditRecords.capture(input):ObservationAuditRecords.observation(input);
            var original=capture?object(audit.get("capture")):map("scope",audit.get("scope"),"revision",audit.get("revision"));var revision=capture?original:object(original.get("revision"));
            var s=submission(revision);String id=text(s,capture?"captureId":"observationId");var source=source(capture,id);
            require(original.equals(source.original())&&Objects.equals(audit.get("accountId"),account)&&source.commit()>source.boundary());
            var previous=auditRow(capture,id);if(previous!=null){require(checked(capture,previous,source).equals(audit));return;}
            String assessed=text(audit,"assessedAt");require(compare(assessed,ServiceTime.format(context.startedAt()))>=0&&compare(assessed,ServiceTime.format(context.now()))<=0);
            if(capture)captureReferences(audit);
            String table=capture?"rhv_capture_assessment_audit":"rhv_observation_assessment_audit";
            var capacity=rows("SELECT COUNT(*) amount FROM "+table);require(capacity.size()==1&&integer(capacity.getFirst(),"amount",0)<maximum);
            var owner=source.scope();
            if(capture)require(update("INSERT INTO rhv_capture_assessment_audit(capture_id,account_id,facility_id,student_id,device_id,assessed_at_ms,assessment_policy_version,known_capture_stream_id,known_clock_sync_id,record_json) VALUES (?,?,?,?,?,?,?,?,?,?)",id,account,owner.get("facilityId"),owner.get("studentId"),owner.get("deviceId"),epoch(assessed),audit.get("assessmentPolicyVersion"),audit.get("knownCaptureStreamId"),audit.get("knownClockSyncId"),encode(audit))==1);
            else require(update("INSERT INTO rhv_observation_assessment_audit(observation_id,account_id,facility_id,student_id,device_id,assessed_at_ms,assessment_policy_version,model_registry_version,record_json) VALUES (?,?,?,?,?,?,?,?,?)",id,account,owner.get("facilityId"),owner.get("studentId"),owner.get("deviceId"),epoch(assessed),audit.get("assessmentPolicyVersion"),audit.get("modelRegistryVersion"),encode(ObservationStoredNumbers.focusRevision(audit,true)))==1);
            checkpoint.accept(capture?"capture_audit":"observation_audit");require(audit.equals(read(capture,id)));
        }
    }
    private static String snake(String field){return field.replaceAll("([A-Z])","_$1").toLowerCase(Locale.ROOT);}
}
