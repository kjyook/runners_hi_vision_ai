package com.runnershigh.service.observations;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Per-stream protocol selection inside the existing authoritative transaction. */
public final class StudyInputModeGuard {
    public static final String RAW="raw-observations-v1", INTERVAL="interval-v1";
    @FunctionalInterface public interface SparseCaptureAuthority {
        boolean selected(SessionBoundTransactions.Context context,Map<String,Object> capture);
    }
    private final JdbcTemplate jdbc;
    private final SparseCaptureAuthority sparse;
    public StudyInputModeGuard(JdbcTemplate jdbc){this(jdbc,(context,capture)->false);}
    public StudyInputModeGuard(JdbcTemplate jdbc,SparseCaptureAuthority sparse){this.jdbc=Objects.requireNonNull(jdbc);this.sparse=Objects.requireNonNull(sparse);}
    private static void require(boolean ok){if(!ok)throw new IllegalStateException("study_interval_dependency");}
    private void scope(SessionBoundTransactions.Context context,Map<String,Object> value){
        context.requireJdbc(jdbc);
        require("observation.write".equals(context.action())&&context.authorization().scope() instanceof AccessDecision.StudentsScope);
        var grant=(AccessDecision.StudentsScope)context.authorization().scope();
        require(id(value.get("facilityId"))&&id(value.get("studentId"))&&id(value.get("deviceId"))
                &&grant.facilityId().equals(value.get("facilityId"))&&grant.studentIds().contains(value.get("studentId")));
    }
    private static String string(Map<String,Object> value,String key){require(value.get(key) instanceof String);return (String)value.get(key);}
    private static long number(Map<String,Object> value,String key){require(count(value.get(key),0));return countValue(value.get(key));}
    private Map<String,Object> mode(SessionBoundTransactions.Context context,String stream){
        require(id(stream));context.requireJdbc(jdbc);
        var rows=jdbc.queryForList("SELECT * FROM rhv_study_input_mode WHERE capture_stream_id=? FOR UPDATE",stream);
        require(rows.size()<=1);if(rows.isEmpty())return null;var row=rows.getFirst();
        for(String k:List.of("capture_stream_id","account_id","facility_id","student_id","device_id","session_id"))require(id(row.get(k)));
        require(Objects.equals(row.get("capture_stream_id"),stream)&&member(row.get("input_mode"),RAW,INTERVAL));
        number(row,"claimed_at_ms");return row;
    }
    private static boolean same(Map<String,Object> row,Map<String,Object> scope,String account,boolean session){
        return Objects.equals(row.get("account_id"),account)&&Objects.equals(row.get("facility_id"),scope.get("facilityId"))
                &&Objects.equals(row.get("student_id"),scope.get("studentId"))&&Objects.equals(row.get("device_id"),scope.get("deviceId"))
                &&(!session||Objects.equals(row.get("session_id"),scope.get("sessionId")));
    }
    private Map<String,Object> binding(SessionBoundTransactions.Context context,String stream,Map<String,Object> scope){
        context.requireJdbc(jdbc);var rows=jdbc.queryForList("SELECT capture_stream_id,account_id,facility_id,student_id,device_id,session_id FROM rhv_capture_stream_binding WHERE capture_stream_id=?",stream);
        require(rows.size()<=1);if(rows.isEmpty())return null;var b=rows.getFirst();
        return same(b,scope,context.authorization().accountId(),false)?b:null;
    }
    private boolean rawHistory(SessionBoundTransactions.Context context,Map<String,Object> scope){
        context.requireJdbc(jdbc);
        var audited=jdbc.queryForList("SELECT capture_id FROM rhv_capture_assessment_audit WHERE known_capture_stream_id=? AND account_id=? AND facility_id=? AND student_id=? AND device_id=? LIMIT 1",
                scope.get("captureStreamId"),context.authorization().accountId(),scope.get("facilityId"),scope.get("studentId"),scope.get("deviceId"));
        if(!audited.isEmpty())return true;
        return !jdbc.queryForList("""
                SELECT c.capture_id FROM rhv_capture c JOIN rhv_assessment_legacy_boundary b ON b.singleton=1
                WHERE c.facility_id=? AND c.student_id=? AND c.device_id=? AND c.account_id=?
                  AND c.commit_revision<=b.legacy_max_revision
                  AND JSON_UNQUOTE(JSON_EXTRACT(c.record_json,'$.submission.captureStreamId'))=? LIMIT 1
                """,scope.get("facilityId"),scope.get("studentId"),scope.get("deviceId"),context.authorization().accountId(),scope.get("captureStreamId")).isEmpty();
    }
    private void requireNoLostIntervalMode(String stream){require(jdbc.queryForList("SELECT row_id FROM rhv_study_interval_revision WHERE capture_stream_id=? LIMIT 1",stream).isEmpty());}
    private Map<String,Object> insert(SessionBoundTransactions.Context context,Map<String,Object> scope,String selected){
        require(id(scope.get("captureStreamId"))&&id(scope.get("sessionId")));
        long now=context.now().toEpochMilli();require(now>=0);
        require(jdbc.update("INSERT INTO rhv_study_input_mode(capture_stream_id,account_id,facility_id,student_id,device_id,session_id,input_mode,claimed_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                scope.get("captureStreamId"),context.authorization().accountId(),scope.get("facilityId"),scope.get("studentId"),scope.get("deviceId"),scope.get("sessionId"),selected,now)==1);
        return map("capture_stream_id",scope.get("captureStreamId"),"account_id",context.authorization().accountId(),"facility_id",scope.get("facilityId"),
                "student_id",scope.get("studentId"),"device_id",scope.get("deviceId"),"session_id",scope.get("sessionId"),"input_mode",selected,"claimed_at_ms",now);
    }
    /** The caller already validated original device/time/plan authority. A conflict never changes mode. */
    public boolean claimInterval(SessionBoundTransactions.Context context,Map<String,Object> batch){
        var value=object(batch.get("scope"));scope(context,value);String stream=string(value,"captureStreamId");
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{
            var row=mode(context,stream);
            if(row!=null)return same(row,value,context.authorization().accountId(),true)&&INTERVAL.equals(row.get("input_mode"));
            if(rawHistory(context,value))return false;
            requireNoLostIntervalMode(stream);
            try{insert(context,value,INTERVAL);}
            catch(DuplicateKeyException race){row=mode(context,stream);return row!=null&&same(row,value,context.authorization().accountId(),true)&&INTERVAL.equals(row.get("input_mode"));}
            bound.check();return true;
        }finally{bound.check();}}
    }
    /** Legacy capture admission. Unknown/unbound streams keep legacy assessment behavior. */
    public boolean rawCaptureAllowed(SessionBoundTransactions.Context context,Map<String,Object> capture){
        return rawAdmission(context,capture).allowed();
    }
    private record RawAdmission(boolean allowed,Map<String,Object> createdClaim){}
    /** A conflict may commit legacy quarantine metadata. Release only this request's new
     * mode row; exceptions still escape for rollback of the complete authority transaction. */
    public Map<String,Object> withRawCaptureAdmission(SessionBoundTransactions.Context context,Map<String,Object> capture,Supplier<Map<String,Object>> action){
        Objects.requireNonNull(action);var admission=rawAdmission(context,capture);
        if(!admission.allowed())return map("status","conflict","reason","identity_conflict");
        var result=Objects.requireNonNull(action.get());
        if(admission.createdClaim()!=null&&!member(result.get("status"),"accepted","duplicate")){
            context.requireJdbc(jdbc);var row=admission.createdClaim();
            require(jdbc.update("DELETE FROM rhv_study_input_mode WHERE capture_stream_id=? AND account_id=? AND facility_id=? AND student_id=? AND device_id=? AND session_id=? AND input_mode=? AND claimed_at_ms=?",
                    row.get("capture_stream_id"),row.get("account_id"),row.get("facility_id"),row.get("student_id"),row.get("device_id"),row.get("session_id"),row.get("input_mode"),row.get("claimed_at_ms"))==1);
        }
        return result;
    }
    private RawAdmission rawAdmission(SessionBoundTransactions.Context context,Map<String,Object> capture){
        scope(context,capture);Object id=capture.get("captureStreamId");if(id==null)return new RawAdmission(true,null);require(ObservationValues.id(id));
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{
            var row=mode(context,(String)id);
            if(row!=null){
                if(!same(row,capture,context.authorization().accountId(),false))return new RawAdmission(false,null);
                return new RawAdmission(RAW.equals(row.get("input_mode"))||sparse.selected(context,copy(capture)),null);
            }
            requireNoLostIntervalMode((String)id);
            var known=binding(context,(String)id,capture);if(known==null)return new RawAdmission(true,null);
            var selected=new LinkedHashMap<>(capture);selected.put("sessionId",known.get("session_id"));
            final Map<String,Object> created;
            try{created=insert(context,selected,RAW);}
            catch(DuplicateKeyException race){row=mode(context,(String)id);return new RawAdmission(row!=null&&same(row,capture,context.authorization().accountId(),false)
                    &&(RAW.equals(row.get("input_mode"))||sparse.selected(context,copy(capture))),null);}
            bound.check();return new RawAdmission(true,created);
        }finally{bound.check();}}
    }
    /** Pending legacy analyses remain pending; known interval captures never gain a second raw contribution. */
    public boolean rawAnalysisAllowed(SessionBoundTransactions.Context context,Map<String,Object> suppliedScope,String captureId){
        scope(context,suppliedScope);require(id(captureId));
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{
            var rows=jdbc.queryForList("SELECT account_id,facility_id,student_id,device_id,record_json FROM rhv_capture WHERE capture_id=? AND facility_id=? AND student_id=? AND device_id=?",
                    captureId,suppliedScope.get("facilityId"),suppliedScope.get("studentId"),suppliedScope.get("deviceId"));
            require(rows.size()<=1);if(rows.isEmpty())return true;var row=rows.getFirst();
            require(Objects.equals(row.get("account_id"),context.authorization().accountId()));
            var stored=ObservationWire.storedCapture(json(string(row,"record_json")));var capture=object(stored.get("submission"));
            require(Objects.equals(capture.get("captureId"),captureId));for(String key:List.of("facilityId","studentId","deviceId"))require(Objects.equals(capture.get(key),suppliedScope.get(key)));
            var stream=capture.get("captureStreamId");if(stream==null)return true;
            var selected=mode(context,(String)stream);if(selected==null)requireNoLostIntervalMode((String)stream);bound.check();
            return selected==null||same(selected,capture,context.authorization().accountId(),false)&&RAW.equals(selected.get("input_mode"));
        }finally{bound.check();}}
    }
}
