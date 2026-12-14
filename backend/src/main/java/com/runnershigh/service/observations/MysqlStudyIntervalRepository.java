package com.runnershigh.service.observations;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.runnershigh.service.reports.EndReportWork;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.aggregation.AggregationSupport;
import com.runnershigh.service.aggregation.StudyReadModels;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.reports.ReportJobTransactions;
import java.sql.Savepoint;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.ms;
import static com.runnershigh.service.aggregation.AggregationSupport.iso;

/** Compact immutable contributions. A public batch is data, never transaction or device authority.
 * Intake takes facility SHARE before allocating row IDs, then a student/day write guard and stream/root locks.
 * Facility setup creates the shared gate once. Per-day counters bound capacity without a global COUNT or mutex.
 * Cutoff callers keep the exclusive barrier transaction brief, persist its watermark and timestamp, then read as-of.
 */
public final class MysqlStudyIntervalRepository {
    /** Explicit technical capacity, not a study-attitude threshold. Exceeding it never silently truncates. */
    public record Limits(int intervalsPerDay,int revisionsPerInterval,long storedBytesPerDay,int readRows,long readBytes,int recentReceiptsPerDay) {
        public Limits { if(intervalsPerDay<1||revisionsPerInterval<1||storedBytesPerDay<1||readRows<1||readRows>=Integer.MAX_VALUE||readBytes<1||storedBytesPerDay>MAX||readBytes>MAX||recentReceiptsPerDay<1)throw new IllegalArgumentException("study_interval_limits"); }
    }
    /** Both values are selected by current server configuration, never from request JSON. */
    public record Acceptance(String serverPolicyHash,String modelRegistryVersion) {
        public Acceptance { if(!hash(serverPolicyHash)||!version(modelRegistryVersion))throw new IllegalArgumentException("study_interval_provenance"); }
    }
    public record Stored(long rowId,Map<String,Object> body,String contentHash,Map<String,Object> receipt,Acceptance acceptance) {
        public Stored { body=copy(body);receipt=copy(receipt); }
    }
    public record Recent(Map<String,Object> snapshot,Map<String,Object> receipt,boolean stale) {
        public Recent { snapshot=copy(snapshot);receipt=copy(receipt); }
    }
    private static final int RECENT_MAX=1_048_576;
    private final JdbcTemplate jdbc;
    private final Limits limits;
    private final StudyInputModeGuard modes;
    public MysqlStudyIntervalRepository(JdbcTemplate jdbc,Limits limits){this(jdbc,limits,new StudyInputModeGuard(jdbc));}
    private final StudyRetentionPolicy retention;
    private final boolean endReportsEnabled;

    public MysqlStudyIntervalRepository(JdbcTemplate jdbc,Limits limits,StudyInputModeGuard modes){
        this(jdbc, limits, modes, StudyRetentionPolicy.disabled());
    }

    public MysqlStudyIntervalRepository(JdbcTemplate jdbc,Limits limits,StudyInputModeGuard modes,StudyRetentionPolicy retention){
        this(jdbc,limits,modes,retention,false);
    }

    MysqlStudyIntervalRepository(JdbcTemplate jdbc,Limits limits,StudyInputModeGuard modes,StudyRetentionPolicy retention,
            boolean endReportsEnabled){
        this.endReportsEnabled=endReportsEnabled;
        this.jdbc=Objects.requireNonNull(jdbc);this.limits=Objects.requireNonNull(limits);this.modes=modes;
        this.retention=Objects.requireNonNull(retention);
    }
    private static void require(boolean ok){if(!ok)throw new IllegalStateException("study_interval_dependency");}
    private static String s(Map<String,Object> value,String key){require(value.get(key) instanceof String);return (String)value.get(key);}
    private static long n(Map<String,Object> value,String key){require(count(value.get(key),0));return countValue(value.get(key));}
    private static int size(Map<String,Object> value,String key,int max){long n=n(value,key);require(n>=1&&n<=max);return (int)n;}
    private static byte[] bytes(Map<String,Object> row){require(row.get("packed_payload") instanceof byte[]);return (byte[])row.get("packed_payload");}
    private static Map<String,Object> response(String status,String reason){return StudyIntervalWire.result(map("status",status,"reason",reason));}
    private static Map<String,Object> receipt(Map<String,Object> batch,String hash,long received){return StudyIntervalWire.receipt(map("schemaVersion",1,"batchId",batch.get("batchId"),"intervalId",batch.get("intervalId"),"revision",batch.get("revision"),"contentHash",hash,"receivedAt",iso(received)));}
    private record SourceRange(Long min,Long max){}
    private static SourceRange sourceRange(Map<String,Object> batch){
        Long first=null,last=null;for(var raw:(List<?>)batch.get("runs")){var run=object(raw);if(run.get("firstSlotOrdinal")==null)continue;long at=countValue(run.get("firstSlotOrdinal"));if(first==null)first=at;last=at+countValue(run.get("count"))-1;}return new SourceRange(first,last);
    }
    private static boolean rangeMatches(Map<String,Object> root,SourceRange range){
        if(range.min()==null)return root.get("source_min_ordinal")==null&&root.get("source_max_ordinal")==null;
        return count(root.get("source_min_ordinal"),0)&&count(root.get("source_max_ordinal"),0)&&countValue(root.get("source_min_ordinal"))==range.min()&&countValue(root.get("source_max_ordinal"))==range.max();
    }
    private static String sourceKey(Map<String,Object> batch){var scope=object(batch.get("scope"));return AggregationSupport.canonical(List.of(scope.get("deviceId"),scope.get("sessionId"),scope.get("captureStreamId"),scope.get("planId")));}
    /** Date-independent nearest source roots. The generated flag skips arbitrarily many nonanalysis blocks. */
    private List<Map<String,Object>> sourceNeighbor(Map<String,Object> batch,boolean before){
        var scope=object(batch.get("scope"));long start=ms(object(batch.get("window")).get("start"));
        String sql="""
                SELECT root.interval_id,root.latest_revision,root.latest_hash,root.source_min_ordinal,root.source_max_ordinal,
                       r.row_id,r.canonical_bytes,OCTET_LENGTH(r.packed_payload) packed_bytes
                FROM rhv_study_interval root FORCE INDEX(ix_study_interval_source_order)
                LEFT JOIN rhv_study_interval_revision r ON r.interval_id=root.interval_id AND r.interval_revision=root.latest_revision
                WHERE root.interval_revision=0 AND root.facility_id=? AND root.student_id=? AND root.device_id=? AND root.session_id=? AND root.capture_stream_id=? AND root.plan_id=?
                  AND root.source_has_ordinals=1 AND root.interval_id<>? AND root.window_start_ms
                """+(before?"<=? ORDER BY root.window_start_ms DESC LIMIT 1":">? ORDER BY root.window_start_ms ASC LIMIT 1");
        var result=jdbc.queryForList(sql,scope.get("facilityId"),scope.get("studentId"),scope.get("deviceId"),scope.get("sessionId"),scope.get("captureStreamId"),scope.get("planId"),batch.get("intervalId"),start);require(result.size()<=1);return result;
    }
    /** Since V18 starts empty, every insertion/revision preserves strict source time/ordinal order under mode X.
     * Therefore checking the nearest predecessor/successor is sufficient; removed ordinal ranges preserve it too. */
    private String ordinalConflict(Map<String,Object> batch,SourceRange range){
        if(range.min()==null)return null;var previous=sourceNeighbor(batch,true);var next=sourceNeighbor(batch,false);long total=0;
        for(var rows:List.of(previous,next))for(var row:rows){require(n(row,"row_id")>0&&n(row,"latest_revision")>0&&hash(row.get("latest_hash"))&&count(row.get("source_min_ordinal"),0)&&count(row.get("source_max_ordinal"),0)&&n(row,"source_min_ordinal")<=n(row,"source_max_ordinal"));total+=size(row,"canonical_bytes",StudyIntervalWire.MAX_BYTES)+size(row,"packed_bytes",StudyIntervalWire.MAX_BYTES+1024);}
        if(total>limits.readBytes())return "capacity_exceeded";
        var window=object(batch.get("window"));
        for(boolean before:List.of(true,false))for(var row:before?previous:next){
            var originals=jdbc.queryForList("SELECT * FROM rhv_study_interval_revision WHERE row_id=?",n(row,"row_id"));require(originals.size()==1);var stored=stored(originals.getFirst());var selectedRange=sourceRange(stored.body());require(selectedRange.min()!=null&&sourceKey(stored.body()).equals(sourceKey(batch))&&countValue(stored.body().get("revision"))==n(row,"latest_revision")&&stored.contentHash().equals(row.get("latest_hash"))&&selectedRange.min()==n(row,"source_min_ordinal")&&selectedRange.max()==n(row,"source_max_ordinal"));
            var neighborWindow=object(stored.body().get("window"));
            if(before?(ms(neighborWindow.get("end"))>ms(window.get("start"))||selectedRange.max()>=range.min()):(ms(neighborWindow.get("start"))<ms(window.get("end"))||selectedRange.min()<=range.max()))return "overlapping_interval";
        }
        return null;
    }
    private static String identity(Map<String,Object> batch){
        var immutable=new LinkedHashMap<>(pick(batch,"scope","period","window","policy","clock"));
        // Existing roots retain their original identity hash. A verified handoff cannot be edited by a revision.
        if(batch.containsKey("renewal"))immutable.put("renewal",batch.get("renewal"));
        return AggregationSupport.manifestHash(immutable);
    }
    private static String date(Map<String,Object> period){return s(period,"serviceDate");}
    private static Map<String,Object> period(Object raw){return StudyReadModels.period(raw);}
    private static boolean scopeEquals(Map<String,Object> row,Map<String,Object> scope){return Objects.equals(row.get("facility_id"),scope.get("facilityId"))&&Objects.equals(row.get("student_id"),scope.get("studentId"))&&Objects.equals(row.get("device_id"),scope.get("deviceId"));}
    private void writeScope(SessionBoundTransactions.Context context,Map<String,Object> scope){
        context.requireJdbc(jdbc);require("observation.write".equals(context.action())&&context.authorization().scope() instanceof AccessDecision.StudentsScope);
        var authorized=(AccessDecision.StudentsScope)context.authorization().scope();require(authorized.facilityId().equals(scope.get("facilityId"))&&authorized.studentIds().contains(scope.get("studentId")));
    }
    private void readScope(SessionBoundTransactions.Context context,Map<String,Object> period,String student){
        context.requireJdbc(jdbc);require(id(student)&&Set.of("observation.write","report.read").contains(context.action()));
        var grant=context.authorization().scope();
        if(grant instanceof AccessDecision.StudentsScope students)require(students.facilityId().equals(period.get("facilityId"))&&students.studentIds().contains(student));
        else if(grant instanceof AccessDecision.FacilityScope facility)require("report.read".equals(context.action())&&facility.facilityId().equals(period.get("facilityId")));
        else require(false);
    }
    private void jobScope(ReportJobTransactions.Context context,Map<String,Object> period,String student){context.requireJdbc(jdbc);require(id(student)&&context.facilityId().equals(period.get("facilityId"))&&context.serviceDate().equals(period.get("serviceDate")));}
    /** Called only by explicit server facility setup; normal intake must never create this shared lock row. */
    public void initializeFacility(String facilityId){require(id(facilityId));jdbc.update("INSERT IGNORE INTO rhv_study_sync_control(facility_id,student_id,service_date) VALUES(?,'','')",facilityId);}
    private void gate(String facility,boolean exclusive){var found=jdbc.queryForList("SELECT facility_id FROM rhv_study_sync_control WHERE facility_id=? AND student_id='' AND service_date='' "+(exclusive?"FOR UPDATE":"FOR SHARE"),facility);require(found.size()==1&&Objects.equals(found.getFirst().get("facility_id"),facility));}
    private Map<String,Object> day(Map<String,Object> period,String student){
        // A duplicate INSERT IGNORE retains a shared lock which competing writers cannot
        // both upgrade below. Acquire the student/day exclusive lock in the first write.
        jdbc.update("INSERT INTO rhv_study_sync_control(facility_id,student_id,service_date) VALUES(?,?,?) ON DUPLICATE KEY UPDATE student_id=student_id",period.get("facilityId"),student,date(period));
        var rows=jdbc.queryForList("SELECT * FROM rhv_study_sync_control WHERE facility_id=? AND student_id=? AND service_date=? FOR UPDATE",period.get("facilityId"),student,date(period));require(rows.size()==1);var row=rows.getFirst();
        for(String key:List.of("interval_count","revision_count","stored_bytes","recent_receipt_count"))n(row,key);return row;
    }
    private List<Map<String,Object>> batchRows(String id){return jdbc.queryForList("SELECT * FROM rhv_study_interval_revision WHERE batch_id=?",id);}
    private Stored stored(Map<String,Object> row){return stored(row,null);}
    private Stored stored(Map<String,Object> row,Map<String,Object> knownRoot){
        try {
            var body=StudyIntervalWire.batch(StudyIntervalPayload.unpack(bytes(row),size(row,"canonical_bytes",StudyIntervalWire.MAX_BYTES),StudyIntervalWire.MAX_BYTES,s(row,"content_hash")));
            var scope=object(body.get("scope"));var p=object(body.get("period"));var w=object(body.get("window"));
            require(n(row,"row_id")>0&&scopeEquals(row,scope)&&id(row.get("account_id"))
                    &&Objects.equals(row.get("batch_id"),body.get("batchId"))&&Objects.equals(row.get("interval_id"),body.get("intervalId"))
                    &&n(row,"interval_revision")==countValue(body.get("revision"))&&Objects.equals(row.get("capture_stream_id"),scope.get("captureStreamId"))
                    &&Objects.equals(row.get("service_date"),p.get("serviceDate"))&&n(row,"window_start_ms")==ms(w.get("start"))&&n(row,"window_end_ms")==ms(w.get("end")));
            Map<String,Object> root=knownRoot;
            if(root==null){var roots=jdbc.queryForList("SELECT * FROM rhv_study_interval_root WHERE interval_id=?",body.get("intervalId"));require(roots.size()==1);root=roots.getFirst();}
            require(scopeEquals(root,scope)&&Objects.equals(root.get("account_id"),row.get("account_id"))&&Objects.equals(root.get("session_id"),scope.get("sessionId"))&&Objects.equals(root.get("capture_stream_id"),scope.get("captureStreamId"))&&Objects.equals(root.get("plan_id"),scope.get("planId"))&&Objects.equals(root.get("identity_hash"),identity(body))&&Objects.equals(root.get("service_date"),p.get("serviceDate"))&&n(root,"window_start_ms")==ms(w.get("start"))&&n(root,"window_end_ms")==ms(w.get("end"))&&n(root,"latest_revision")>=n(row,"interval_revision"));
            require(n(root,"latest_revision")!=n(row,"interval_revision")||Objects.equals(root.get("latest_hash"),row.get("content_hash"))&&rangeMatches(root,sourceRange(body)));
            var provenance=new Acceptance(s(row,"server_policy_hash"),s(row,"model_registry_version"));
            return new Stored(n(row,"row_id"),body,s(row,"content_hash"),receipt(body,s(row,"content_hash"),n(row,"received_at_ms")),provenance);
        }catch(RuntimeException invalid){throw new IllegalStateException("study_interval_dependency");}
    }
    private Map<String,Object> duplicate(Map<String,Object> row,Map<String,Object> batch,String hash,String account){
        if(!Objects.equals(row.get("account_id"),account)||!scopeEquals(row,object(batch.get("scope"))))return response("conflict","identity_conflict");
        var saved=stored(row);if(!saved.contentHash().equals(hash))return response("conflict","content_conflict");
        return StudyIntervalWire.result(map("status","duplicate","receipt",saved.receipt()));
    }
    /** Current session/scope/device must be checked by the caller; historical model/config is deliberately not reinterpreted. */
    public Map<String,Object> retry(SessionBoundTransactions.Context context,Map<String,Object> raw){
        var batch=StudyIntervalWire.batch(raw);writeScope(context,object(batch.get("scope")));
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{var rows=batchRows(s(batch,"batchId"));require(rows.size()<=1);var result=rows.isEmpty()?null:duplicate(rows.getFirst(),batch,StudyIntervalWire.contentHash(batch),context.authorization().accountId());bound.check();return result;}finally{bound.check();}}
    }
    private Savepoint savepoint(){return jdbc.execute((ConnectionCallback<Savepoint>)connection->connection.setSavepoint());}
    private void rollback(Savepoint point){jdbc.execute((ConnectionCallback<Void>)connection->{connection.rollback(point);connection.releaseSavepoint(point);return null;});}
    private void release(Savepoint point){jdbc.execute((ConnectionCallback<Void>)connection->{connection.releaseSavepoint(point);return null;});}
    public Map<String,Object> accept(SessionBoundTransactions.Context context,Map<String,Object> raw,Acceptance provenance){
        return accept(context,raw,provenance,false);
    }
    Map<String,Object> accept(SessionBoundTransactions.Context context,Map<String,Object> raw,Acceptance provenance,
            boolean waitForPredecessor){
        context.requireJdbc(jdbc);Objects.requireNonNull(provenance);final Map<String,Object> batch;
        try{batch=StudyIntervalWire.batch(raw);}catch(ObservationFailure invalid){return response("rejected","invalid_payload");}
        var scope=object(batch.get("scope"));writeScope(context,scope);var period=object(batch.get("period"));var window=object(batch.get("window"));String account=context.authorization().accountId();
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{
            gate(s(scope,"facilityId"),false);
            if (retention.detailExpired(date(period), context.now())) return response("rejected", "unsupported_policy");
            var counters=day(period,s(scope,"studentId"));var packed=StudyIntervalPayload.pack(batch,StudyIntervalWire.MAX_BYTES);
            var duplicates=batchRows(s(batch,"batchId"));if(!duplicates.isEmpty())return duplicate(duplicates.getFirst(),batch,packed.hash(),account);
            var roots=jdbc.queryForList("SELECT * FROM rhv_study_interval_root WHERE interval_id=? FOR UPDATE",batch.get("intervalId"));require(roots.size()<=1);var root=roots.isEmpty()?null:roots.getFirst();long revision=countValue(batch.get("revision"));
            if(root!=null&&(!scopeEquals(root,scope)||!Objects.equals(root.get("account_id"),account)||!Objects.equals(root.get("identity_hash"),identity(batch))))return response("conflict","identity_conflict");
            long latestRevision=root==null?0:n(root,"latest_revision");
            if(waitForPredecessor&&revision>latestRevision+1&&revision<=limits.revisionsPerInterval()) {
                return response("retryable_error","dependency_failure");
            }
            if(revision!=latestRevision+1||!Objects.equals(batch.get("previousRevisionHash"),root==null?null:root.get("latest_hash"))) {
                return response("conflict","revision_conflict");
            }
            if(!jdbc.queryForList("SELECT interval_id FROM rhv_study_interval_root WHERE facility_id=? AND student_id=? AND service_date=? AND interval_id<>? AND window_start_ms<? AND window_end_ms>? LIMIT 1",scope.get("facilityId"),scope.get("studentId"),date(period),batch.get("intervalId"),ms(window.get("end")),ms(window.get("start"))).isEmpty())return response("conflict","overlapping_interval");
            if((root==null&&n(counters,"interval_count")>=limits.intervalsPerDay())||revision>limits.revisionsPerInterval()||packed.bytes().length>limits.storedBytesPerDay()-n(counters,"stored_bytes"))return response("retryable_error","capacity_exceeded");
            var sourceRange=sourceRange(batch);
            var point=savepoint();
            try{
                if(modes!=null){
                    if(!modes.claimInterval(context,batch)){rollback(point);return response("conflict","input_mode_conflict");}
                }else{
                    // The same stream may contribute to two operating dates. Lock it before checking ordinals.
                    var streams=jdbc.queryForList("""
                            SELECT capture_stream_id FROM rhv_capture_stream_binding
                            WHERE capture_stream_id=? AND account_id=? AND facility_id=? AND student_id=?
                                AND device_id=? AND session_id=? FOR UPDATE
                            """,scope.get("captureStreamId"),account,scope.get("facilityId"),scope.get("studentId"),
                            scope.get("deviceId"),scope.get("sessionId"));
                    require(streams.size()==1);
                }
                var ordinalFailure=ordinalConflict(batch,sourceRange);if(ordinalFailure!=null){rollback(point);return response("capacity_exceeded".equals(ordinalFailure)?"retryable_error":"conflict",ordinalFailure);}
                if(root==null)jdbc.update("INSERT INTO rhv_study_interval_root(interval_id,account_id,facility_id,student_id,device_id,session_id,capture_stream_id,plan_id,service_date,window_start_ms,window_end_ms,source_min_ordinal,source_max_ordinal,identity_hash,latest_revision,latest_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,NULL)",batch.get("intervalId"),account,scope.get("facilityId"),scope.get("studentId"),scope.get("deviceId"),scope.get("sessionId"),scope.get("captureStreamId"),scope.get("planId"),date(period),ms(window.get("start")),ms(window.get("end")),sourceRange.min(),sourceRange.max(),identity(batch));
                long received=context.now().toEpochMilli();require(received>=0);
                jdbc.update("INSERT INTO rhv_study_interval_revision(interval_id,interval_revision,batch_id,account_id,facility_id,student_id,device_id,capture_stream_id,service_date,window_start_ms,window_end_ms,received_at_ms,content_hash,server_policy_hash,model_registry_version,canonical_bytes,packed_payload) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",batch.get("intervalId"),revision,batch.get("batchId"),account,scope.get("facilityId"),scope.get("studentId"),scope.get("deviceId"),scope.get("captureStreamId"),date(period),ms(window.get("start")),ms(window.get("end")),received,packed.hash(),provenance.serverPolicyHash(),provenance.modelRegistryVersion(),packed.canonicalBytes(),packed.bytes());
                require(jdbc.update("UPDATE rhv_study_interval_root SET latest_revision=?,latest_hash=?,source_min_ordinal=?,source_max_ordinal=? WHERE interval_id=?",revision,packed.hash(),sourceRange.min(),sourceRange.max(),batch.get("intervalId"))==1);
                require(jdbc.update("UPDATE rhv_study_sync_control SET interval_count=interval_count+?,revision_count=revision_count+1,stored_bytes=stored_bytes+? WHERE facility_id=? AND student_id=? AND service_date=?",root==null?1:0,packed.bytes().length,scope.get("facilityId"),scope.get("studentId"),date(period))==1);
                // A new contribution or correction makes a previously derived range potentially obsolete.
                jdbc.update("UPDATE rhv_study_recent SET stale=TRUE WHERE facility_id=? AND student_id=? AND service_date=? AND current_payload=1 AND window_start_ms<?",scope.get("facilityId"),scope.get("studentId"),date(period),ms(window.get("end")));
                if (endReportsEnabled) {
                    EndReportWork.intervalCommitted(jdbc,s(scope,"facilityId"),s(scope,"studentId"),date(period),
                            s(scope,"sessionId"),received);
                }
                var written=stored(batchRows(s(batch,"batchId")).getFirst());release(point);
                context.beforeCommit(()->{context.requireJdbc(jdbc);var rows=batchRows(s(batch,"batchId"));require(rows.size()==1&&stored(rows.getFirst()).equals(written));});
                bound.check();return StudyIntervalWire.result(map("status","accepted","receipt",written.receipt()));
            }catch(DuplicateKeyException collision){rollback(point);var existing=batchRows(s(batch,"batchId"));return existing.isEmpty()?response("conflict","identity_conflict"):duplicate(existing.getFirst(),batch,packed.hash(),account);}
        }finally{bound.check();}}
    }
    private long watermark(Map<String,Object> period){Long value=jdbc.queryForObject("SELECT MAX(row_id) FROM rhv_study_interval_revision WHERE facility_id=? AND service_date=?",Long.class,period.get("facilityId"),date(period));long result=value==null?0:value;require(result>=0&&result<=MAX);return result;}
    /** Brief exclusive facility barrier waits for already admitted writes before selecting the row watermark. */
    public long acquireCutoff(SessionBoundTransactions.Context context,Map<String,Object> rawPeriod){var p=period(rawPeriod);context.requireJdbc(jdbc);require("report.read".equals(context.action()));var scope=context.authorization().scope();require(scope instanceof AccessDecision.FacilityScope facility&&facility.facilityId().equals(p.get("facilityId"))||scope instanceof AccessDecision.StudentsScope students&&students.facilityId().equals(p.get("facilityId")));try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{gate(s(p,"facilityId"),true);long cutoff=watermark(p);bound.check();return cutoff;}finally{bound.check();}}}
    public long acquireCutoff(ReportJobTransactions.Context context,Map<String,Object> rawPeriod){var p=period(rawPeriod);context.requireJdbc(jdbc);require(context.facilityId().equals(p.get("facilityId"))&&context.serviceDate().equals(p.get("serviceDate")));try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{gate(s(p,"facilityId"),true);long cutoff=watermark(p);bound.check();return cutoff;}finally{bound.check();}}}
    public List<Stored> asOf(SessionBoundTransactions.Context context,Map<String,Object> rawPeriod,String student,String receivedCutoff,long maxRowId){var p=period(rawPeriod);readScope(context,p,student);require(instant(receivedCutoff)&&ms(receivedCutoff)<=context.now().toEpochMilli());try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{var result=read(p,student,receivedCutoff,maxRowId);bound.check();return result;}finally{bound.check();}}}
    public List<Stored> asOf(ReportJobTransactions.Context context,Map<String,Object> rawPeriod,String student,String receivedCutoff,long maxRowId){var p=period(rawPeriod);jobScope(context,p,student);require(instant(receivedCutoff)&&ms(receivedCutoff)<=ms(context.now()));try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{var result=read(p,student,receivedCutoff,maxRowId);for(var stored:result)require(stored.acceptance().serverPolicyHash().equals(context.policyHash()));bound.check();return result;}finally{bound.check();}}}
    public List<Stored> latest(SessionBoundTransactions.Context context,Map<String,Object> rawPeriod,String student){var p=period(rawPeriod);readScope(context,p,student);return asOf(context,p,student,iso(context.now().toEpochMilli()),MAX);}
    /** Reads the report's pinned versions, or returns empty when its source rows are no longer available. */
    public Optional<List<Stored>> pinned(SessionBoundTransactions.Context context, Map<String,Object> rawPeriod,
            String student, List<Long> rowIds) {
        var period = period(rawPeriod);
        readScope(context, period, student);
        require(rowIds.size() <= limits.readRows() && new HashSet<>(rowIds).size() == rowIds.size());
        if (rowIds.isEmpty()) return Optional.of(List.of());
        try (var bound = ObservationJdbcBoundary.capture(jdbc)) {
            try {
                var rows = jdbc.queryForList("""
                        SELECT r.row_id,r.canonical_bytes,OCTET_LENGTH(r.packed_payload) AS packed_bytes
                        FROM rhv_study_interval_revision r
                        JOIN rhv_study_interval_root root ON root.interval_id=r.interval_id
                        WHERE r.facility_id=? AND r.student_id=? AND r.service_date=? AND r.row_id IN (
                        """ + String.join(",", Collections.nCopies(rowIds.size(), "?")) + ")",
                        java.util.stream.Stream.concat(java.util.stream.Stream.of(period.get("facilityId"), student, date(period)),
                                rowIds.stream()).toArray());
                if (rows.size() < rowIds.size()) return Optional.empty();
                require(rows.size() == rowIds.size());
                long total = 0;
                for (var row : rows) {
                    total += size(row, "canonical_bytes", StudyIntervalWire.MAX_BYTES)
                            + size(row, "packed_bytes", StudyIntervalWire.MAX_BYTES + 1024);
                    require(total <= limits.readBytes());
                }
                var stored = selectedWithRoots(rows);
                var result = rowIds.stream().map(stored::get).toList();
                String canonicalPeriod = AggregationSupport.canonical(period);
                for (var source : result) require(AggregationSupport.canonical(source.body().get("period")).equals(canonicalPeriod));
                return Optional.of(result);
            } finally {
                bound.check();
            }
        }
    }

    /** Selected immutable revisions and their roots are read in bounded joins, preserving the canonical checks. */
    private Map<Long,Stored> selectedWithRoots(List<Map<String,Object>> metadata){
        var result=new HashMap<Long,Stored>();
        var columns=List.of("interval_id","account_id","facility_id","student_id","device_id","session_id","capture_stream_id","plan_id","service_date","window_start_ms","window_end_ms","source_min_ordinal","source_max_ordinal","identity_hash","latest_revision","latest_hash");
        String aliases=String.join(",",columns.stream().map(c->"root."+c+" AS __root_"+c).toList());
        for(int offset=0;offset<metadata.size();offset+=64){
            var page=metadata.subList(offset,Math.min(metadata.size(),offset+64));var ids=page.stream().map(r->n(r,"row_id")).toList();
            var rows=jdbc.queryForList("SELECT r.*,"+aliases+" FROM rhv_study_interval_revision r JOIN rhv_study_interval_root root ON root.interval_id=r.interval_id WHERE r.row_id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+") ORDER BY r.row_id",ids.toArray());
            require(rows.size()==page.size());var expected=new HashMap<Long,Map<String,Object>>();for(var m:page)require(expected.put(n(m,"row_id"),m)==null);
            for(var row:rows){long rowId=n(row,"row_id");var m=expected.remove(rowId);require(m!=null&&n(m,"canonical_bytes")==n(row,"canonical_bytes")&&n(m,"packed_bytes")==bytes(row).length);var root=new LinkedHashMap<String,Object>();for(String c:columns){require(row.containsKey("__root_"+c));root.put(c,row.get("__root_"+c));}require(result.put(rowId,stored(row,root))==null);}
            require(expected.isEmpty());
        }
        require(result.size()==metadata.size());return result;
    }
    private List<Stored> read(Map<String,Object> period,String student,String cutoff,long maxRowId){
        require(maxRowId>=0&&maxRowId<=MAX);var rows=jdbc.queryForList("""
                SELECT r.row_id,r.canonical_bytes,OCTET_LENGTH(r.packed_payload) packed_bytes FROM rhv_study_interval_revision r WHERE r.facility_id=? AND r.student_id=? AND r.service_date=? AND r.row_id<=? AND r.received_at_ms<=?
                AND NOT EXISTS(SELECT 1 FROM rhv_study_interval_revision newer WHERE newer.interval_id=r.interval_id AND newer.interval_revision>r.interval_revision AND newer.row_id<=? AND newer.received_at_ms<=?)
                ORDER BY r.window_start_ms,r.interval_id LIMIT ?
                """,period.get("facilityId"),student,date(period),maxRowId,ms(cutoff),maxRowId,ms(cutoff),limits.readRows()+1);
        require(rows.size()<=limits.readRows());long total=0;var result=new ArrayList<Stored>();long previousEnd=-1;var sourceEnds=new HashMap<String,Long>();
        for(var row:rows){total+=size(row,"canonical_bytes",StudyIntervalWire.MAX_BYTES)+size(row,"packed_bytes",StudyIntervalWire.MAX_BYTES+1024);require(total<=limits.readBytes());}
        var selectedRows=selectedWithRoots(rows);
        for(var row:rows){var selected=selectedRows.get(n(row,"row_id"));require(selected!=null);require(AggregationSupport.canonical(selected.body().get("period")).equals(AggregationSupport.canonical(period)));long start=ms(object(selected.body().get("window")).get("start")),end=ms(object(selected.body().get("window")).get("end"));require(start>=previousEnd);previousEnd=end;var range=sourceRange(selected.body());if(range.min()!=null){Long previous=sourceEnds.put(sourceKey(selected.body()),range.max());require(previous==null||range.min()>previous);}result.add(selected);}
        return List.copyOf(result);
    }
    private Map<String,Object> recentReceipt(Map<String,Object> row){require(id(row.get("snapshot_id"))&&hash(row.get("content_hash")));return map("schemaVersion",1,"snapshotId",row.get("snapshot_id"),"contentHash",row.get("content_hash"),"receivedAt",iso(n(row,"received_at_ms")));}
    private static Map<String,Object> recentResponse(String status,String reason){return map("status",status,"reason",reason);}
    private List<Map<String,Object>> recentReceiptRows(Object snapshotId) {
        return jdbc.queryForList("""
                SELECT snapshot_id,account_id,facility_id,student_id,device_id,service_date,content_hash,received_at_ms
                FROM rhv_study_recent WHERE snapshot_id=?
                """, snapshotId);
    }
    private Map<String,Object> recentRetry(SessionBoundTransactions.Context context,Map<String,Object> snapshot,String hash){
        var rows=recentReceiptRows(snapshot.get("snapshotId"));require(rows.size()<=1);if(rows.isEmpty())return null;var old=rows.getFirst();
        if(!scopeEquals(old,object(snapshot.get("scope")))||!Objects.equals(old.get("account_id"),context.authorization().accountId())||!Objects.equals(old.get("service_date"),date(object(snapshot.get("period"))))||!Objects.equals(old.get("content_hash"),hash))return recentResponse("rejected","identity_conflict");
        return map("status","duplicate","receipt",recentReceipt(old));
    }
    /** Current device/scope authority is required first; the original receipt is independent of later policy/source changes. */
    public Map<String,Object> retryRecent(SessionBoundTransactions.Context context,Map<String,Object> raw){
        var snapshot=StudyIntervalSyncWire.recent(raw);writeScope(context,object(snapshot.get("scope")));
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{return recentRetry(context,snapshot,StudyIntervalSyncWire.snapshotHash(snapshot));}finally{bound.check();}}
    }
    /** Recheck the exact current source set after the student/day lock. Service claim validation alone can race a correction. */
    private Map<String,Object> currentSources(Map<String,Object> snapshot){
        var p=object(snapshot.get("period"));var w=object(snapshot.get("window"));var scope=object(snapshot.get("scope"));
        var refs=(List<?>)snapshot.get("sourceRefs");var roots=jdbc.queryForList("""
                SELECT root.interval_id,root.latest_revision,root.latest_hash,r.row_id,r.batch_id,r.canonical_bytes,OCTET_LENGTH(r.packed_payload) packed_bytes
                FROM rhv_study_interval_root root LEFT JOIN rhv_study_interval_revision r ON r.interval_id=root.interval_id AND r.interval_revision=root.latest_revision
                WHERE root.facility_id=? AND root.student_id=? AND root.service_date=? AND root.window_start_ms<? AND root.window_end_ms>?
                ORDER BY root.interval_id LIMIT ?
                """,scope.get("facilityId"),scope.get("studentId"),date(p),ms(w.get("end")),ms(w.get("start")),StudyIntervalSyncWire.MAX_SOURCES+1);
        if(roots.size()>StudyIntervalSyncWire.MAX_SOURCES)return recentResponse("deferred","capacity_exceeded");
        var expected=new HashMap<String,Map<String,Object>>();for(var raw:refs){var ref=object(raw);expected.put(s(ref,"intervalId"),ref);}
        for(var ref:expected.values())if(roots.stream().noneMatch(root->Objects.equals(root.get("interval_id"),ref.get("intervalId"))))return recentResponse("deferred","sources_unavailable");
        if(roots.size()!=expected.size())return recentResponse("rejected","source_conflict");long total=0;
        for(var root:roots){require(root.get("row_id")!=null);total+=size(root,"canonical_bytes",StudyIntervalWire.MAX_BYTES)+size(root,"packed_bytes",StudyIntervalWire.MAX_BYTES+1024);if(total>limits.readBytes())return recentResponse("deferred","capacity_exceeded");var ref=expected.get(s(root,"interval_id"));if(!Objects.equals(root.get("latest_hash"),ref.get("contentHash"))||!Objects.equals(root.get("batch_id"),ref.get("batchId"))||n(root,"latest_revision")!=countValue(ref.get("revision")))return recentResponse("rejected","source_conflict");}
        long first=Long.MAX_VALUE,last=-1;
        for(var root:roots){var rows=jdbc.queryForList("SELECT * FROM rhv_study_interval_revision WHERE row_id=?",n(root,"row_id"));require(rows.size()==1);var source=stored(rows.getFirst());var window=object(source.body().get("window"));if(!AggregationSupport.canonical(source.body().get("period")).equals(AggregationSupport.canonical(p)))return recentResponse("rejected","source_conflict");first=Math.min(first,ms(window.get("start")));last=Math.max(last,ms(window.get("end")));}
        return first!=ms(w.get("start"))||last!=ms(w.get("end"))?recentResponse("rejected","source_conflict"):null;
    }
    /** Current source/policy claim validation happens in the service; a receipt and current cache are separate. */
    public Map<String,Object> acceptRecent(SessionBoundTransactions.Context context,Map<String,Object> raw){
        context.requireJdbc(jdbc);final Map<String,Object> snapshot;try{snapshot=StudyIntervalSyncWire.recent(raw);}catch(ObservationFailure invalid){return recentResponse("rejected","invalid_payload");}
        var scope=object(snapshot.get("scope"));writeScope(context,scope);var p=object(snapshot.get("period"));var w=object(snapshot.get("window"));
        try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{
            gate(s(scope,"facilityId"),false);
            if (retention.detailExpired(date(p), context.now())) return recentResponse("rejected", "policy_mismatch");
            var counters=day(p,s(scope,"studentId"));var packed=StudyIntervalPayload.pack(snapshot,RECENT_MAX);
            var retry=recentRetry(context,snapshot,packed.hash());if(retry!=null)return retry;
            var sourceFailure=currentSources(snapshot);if(sourceFailure!=null)return sourceFailure;
            Long confirmedEnd=jdbc.queryForObject("SELECT MAX(window_end_ms) FROM rhv_study_interval_root WHERE facility_id=? AND student_id=? AND service_date=?",Long.class,scope.get("facilityId"),scope.get("studentId"),date(p));require(confirmedEnd!=null&&confirmedEnd>=ms(snapshot.get("asOf")));boolean stale=confirmedEnd>ms(snapshot.get("asOf"));
            if(n(counters,"recent_receipt_count")>=limits.recentReceiptsPerDay())return recentResponse("deferred","capacity_exceeded");
            var point=savepoint();try{
                jdbc.update("INSERT INTO rhv_study_recent(snapshot_id,account_id,facility_id,student_id,device_id,service_date,content_hash,received_at_ms) VALUES(?,?,?,?,?,?,?,?)",snapshot.get("snapshotId"),context.authorization().accountId(),scope.get("facilityId"),scope.get("studentId"),scope.get("deviceId"),date(p),packed.hash(),context.now().toEpochMilli());
                var current=jdbc.queryForList("SELECT snapshot_id,as_of_ms,window_start_ms FROM rhv_study_recent WHERE facility_id=? AND student_id=? AND service_date=? AND current_payload=1",scope.get("facilityId"),scope.get("studentId"),date(p));require(current.size()<=1);
                if(!current.isEmpty())require(readRecent(context,p,s(scope,"studentId"))!=null);
                long nextEnd=ms(snapshot.get("asOf")),nextStart=ms(w.get("start"));
                if(current.isEmpty()||nextEnd>n(current.getFirst(),"as_of_ms")||
                        nextEnd==n(current.getFirst(),"as_of_ms")&&nextStart<=n(current.getFirst(),"window_start_ms")){
                    if(!current.isEmpty())require(jdbc.update("""
                            UPDATE rhv_study_recent SET as_of_ms=NULL,window_start_ms=NULL,window_end_ms=NULL,
                                canonical_bytes=NULL,packed_payload=NULL,stale=FALSE WHERE snapshot_id=? AND current_payload=1
                            """,current.getFirst().get("snapshot_id"))==1);
                    require(jdbc.update("""
                            UPDATE rhv_study_recent SET as_of_ms=?,window_start_ms=?,window_end_ms=?,
                                canonical_bytes=?,packed_payload=?,stale=? WHERE snapshot_id=?
                            """,nextEnd,nextStart,ms(w.get("end")),packed.canonicalBytes(),packed.bytes(),stale,
                            snapshot.get("snapshotId"))==1);
                }
                jdbc.update("UPDATE rhv_study_sync_control SET recent_receipt_count=recent_receipt_count+1 WHERE facility_id=? AND student_id=? AND service_date=?",scope.get("facilityId"),scope.get("studentId"),date(p));
                var saved=recentReceiptRows(snapshot.get("snapshotId")).getFirst();var receipt=recentReceipt(saved);release(point);
                context.beforeCommit(()->{context.requireJdbc(jdbc);var rows=recentReceiptRows(snapshot.get("snapshotId"));require(rows.size()==1&&rows.getFirst().equals(saved));});bound.check();return map("status","accepted","receipt",receipt);
            }catch(DuplicateKeyException race){rollback(point);return recentResponse("rejected","identity_conflict");}
        }finally{bound.check();}}
    }
    public Recent readRecent(SessionBoundTransactions.Context context,Map<String,Object> rawPeriod,String student){return readRecentThrough(context,rawPeriod,student,null);}
    /** Latest-only cache: omit a projection received after this read's cutoff; never reconstruct an older cache from receipts. */
    public Recent readRecent(SessionBoundTransactions.Context context,Map<String,Object> rawPeriod,String student,String receivedCutoff){
        require(instant(receivedCutoff)&&ms(receivedCutoff)<=context.now().toEpochMilli());return readRecentThrough(context,rawPeriod,student,ms(receivedCutoff));
    }
    private Recent readRecentThrough(SessionBoundTransactions.Context context,Map<String,Object> rawPeriod,String student,Long receivedCutoff){var p=period(rawPeriod);readScope(context,p,student);try(var bound=ObservationJdbcBoundary.capture(jdbc)){try{
        var rows=jdbc.queryForList("SELECT * FROM rhv_study_recent WHERE facility_id=? AND student_id=? AND service_date=? AND current_payload=1",p.get("facilityId"),student,date(p));require(rows.size()<=1);if(rows.isEmpty())return null;var row=rows.getFirst();
        try{long receivedAt=n(row,"received_at_ms");if(receivedCutoff!=null&&receivedAt>receivedCutoff)return null;var snapshot=StudyIntervalSyncWire.recent(StudyIntervalPayload.unpack(bytes(row),size(row,"canonical_bytes",RECENT_MAX),RECENT_MAX,s(row,"content_hash")));var scope=object(snapshot.get("scope"));var w=object(snapshot.get("window"));require(scopeEquals(row,scope)&&Objects.equals(row.get("snapshot_id"),snapshot.get("snapshotId"))&&AggregationSupport.canonical(snapshot.get("period")).equals(AggregationSupport.canonical(p))&&n(row,"as_of_ms")==ms(snapshot.get("asOf"))&&n(row,"window_start_ms")==ms(w.get("start"))&&n(row,"window_end_ms")==ms(w.get("end")));Object stale=row.get("stale");require(stale instanceof Boolean||stale instanceof Number&&count(stale,0)&&countValue(stale)<=1);bound.check();return new Recent(snapshot,recentReceipt(row),Boolean.TRUE.equals(stale)||stale instanceof Number&&countValue(stale)==1);}catch(RuntimeException invalid){throw new IllegalStateException("study_interval_dependency");}
    }finally{bound.check();}}}
}
