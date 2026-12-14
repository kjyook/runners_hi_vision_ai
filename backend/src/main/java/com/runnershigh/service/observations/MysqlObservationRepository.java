package com.runnershigh.service.observations;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.shared.ServiceTime;
import com.runnershigh.service.shared.MetadataReadBudget;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Metadata only, in the caller's authoritative transaction. No independently committed writes. */
@Repository
@LegacyStorageFixtureOnly
public class MysqlObservationRepository {
    /** Inspect the existing own-DataSource holder using Spring's protected extension API. Never starts a transaction. */
    private static final class TransactionPresence extends DataSourceTransactionManager {
        TransactionPresence(javax.sql.DataSource source) {super(source);}
        boolean active() {return isExistingTransaction(doGetTransaction());}
    }
    private final JdbcTemplate jdbc;
    private final Consumer<String> checkpoint;
    @org.springframework.beans.factory.annotation.Autowired
    public MysqlObservationRepository(JdbcTemplate jdbc) { this(jdbc, ignored -> {}); }
    MysqlObservationRepository(JdbcTemplate jdbc, Consumer<String> checkpoint) {
        this.jdbc=Objects.requireNonNull(jdbc);this.checkpoint=Objects.requireNonNull(checkpoint);
    }
    public record Snapshot(long watermark, Map<String,Object> capture, List<Map<String,Object>> observations) {
        public Snapshot {
            if(watermark<0||watermark>MAX)throw dependency();
            capture=capture==null?null:copy(capture);
            observations=observations.stream().map(ObservationValues::copy).toList();
        }
    }
    /** Explicit server work limits, not study/attention thresholds or sampling bins. */
    public record BatchLimits(int maxCaptureBindings,int maxSessionIds,int maxJdbcRows) {
        public BatchLimits {if(maxCaptureBindings<1||maxSessionIds<1||maxJdbcRows<1||maxJdbcRows==Integer.MAX_VALUE)throw new IllegalArgumentException("invalid_observation_read_budget");}
    }
    /** Detached receipt-cutoff snapshot. Intake watermark covers captures/analyses/generic events;
     * command-owned session events are instead protected by the same directory transaction and receipts. */
    public record BatchSnapshot(long watermark,String dataCutoff,List<Map<String,Object>> captures,List<Map<String,Object>> observations,List<Map<String,Object>> events) {
        public BatchSnapshot {require(watermark>=0&&watermark<=MAX&&instant(dataCutoff));captures=captures.stream().map(ObservationValues::copy).toList();observations=observations.stream().map(ObservationValues::copy).toList();events=events.stream().map(ObservationValues::copy).toList();}
    }
    private static IllegalStateException dependency() { return new IllegalStateException("dependency_failure"); }
    private static void require(boolean condition) { if(!condition)throw dependency(); }
    private static String text(Map<String,Object> value,String field) { Object v=value.get(field);require(v instanceof String);return (String)v; }
    private static String identifier(String value) { require(id(value));return value; }
    private static long epoch(Object value) { require(instant(value));return Instant.parse((String)value).toEpochMilli(); }
    private static long number(Map<String,Object> row,String field) { Object n=row.get(field);require(n instanceof Number);return ((Number)n).longValue(); }
    private static Long nullableLong(Map<String,Object> row,String field) {return row.get(field)==null?null:number(row,field);}
    private static Map<String,Object> submission(Map<String,Object> value) { return object(value.get("submission")); }
    private static Map<String,Object> observationSubmission(Map<String,Object> value) { return submission(object(value.get("revision"))); }
    private static boolean sameScope(Map<String,Object> a,Map<String,Object> b) {
        return Objects.equals(a.get("facilityId"),b.get("facilityId"))&&Objects.equals(a.get("studentId"),b.get("studentId"))&&Objects.equals(a.get("deviceId"),b.get("deviceId"));
    }
    private record Binding(ConnectionHolder holder,Connection connection) {}
    /** Global transaction flags also describe unrelated DataSources; verify our bound connection before any SQL. */
    private Binding transaction() {
        require(TransactionSynchronizationManager.isActualTransactionActive());
        require(!TransactionSynchronizationManager.isCurrentTransactionReadOnly());
        var source=jdbc.getDataSource();require(source!=null);
        Object resource=TransactionSynchronizationManager.getResource(source);
        require(resource instanceof ConnectionHolder);
        var holder=(ConnectionHolder)resource;require(holder.isSynchronizedWithTransaction()&&new TransactionPresence(source).active());
        try {
            Connection connection=holder.getConnection();require(connection!=null&&!connection.getAutoCommit());
            return new Binding(holder,connection);
        }catch(SQLException|IllegalStateException failure){throw dependency();}
    }
    private void sameBinding(Binding expected) {var current=transaction();require(current.holder()==expected.holder()&&current.connection()==expected.connection());}
    private long boundary(Binding binding) {
        sameBinding(binding);var rows=jdbc.queryForList("SELECT singleton,revision FROM rhv_intake_revision WHERE singleton=1 FOR UPDATE");sameBinding(binding);
        require(rows.size()==1&&number(rows.getFirst(),"singleton")==1);long revision=number(rows.getFirst(),"revision");require(revision>=0&&revision<=MAX);return revision;
    }
    public <T>T observations(SessionBoundTransactions.Context context,Function<ObservationTransaction,T> callback) {
        return write(context,"observation.write",false,callback);
    }
    public <T>T sessionEvents(SessionBoundTransactions.Context context,Function<ObservationTransaction,T> callback) {
        return write(context,"study.write",true,callback);
    }
    private <T>T write(SessionBoundTransactions.Context context,String action,boolean events,Function<ObservationTransaction,T> callback) {
        var binding=transaction();Objects.requireNonNull(context);require(action.equals(context.action()));
        var tx=new Tx(context,events,boundary(binding),binding);
        try { T result=Objects.requireNonNull(callback).apply(tx);tx.finish();return result; }
        finally { tx.active=false; }
    }
    /** Caller must authorize this internal job/read before entry. Does not require an interactive session. */
    public Snapshot asOfForJob(com.runnershigh.service.reports.ReportJobTransactions.Context context,String studentId,String captureId,String cutoff,Long watermark) {
        Objects.requireNonNull(context);context.requireJdbc(jdbc);require(compare(cutoff,context.now())<=0);
        var result=asOf(context.facilityId(),studentId,captureId,cutoff,watermark);
        context.requireJdbc(jdbc);context.now();return result;
    }
    /** Caller must authorize this internal job/read before entry. Does not require an interactive session. */
    public Snapshot asOf(String facilityId,String studentId,String captureId,String cutoff,Long watermark) {
        identifier(facilityId);identifier(studentId);identifier(captureId);long at=epoch(cutoff);var binding=transaction();long current=boundary(binding);
        long selected=watermark==null?current:watermark;require(selected>=0&&selected<=current);
        return projectSnapshot(new Reader(current,binding),facilityId,studentId,captureId,at,selected);
    }
    private Snapshot projectSnapshot(Reader reader,String facilityId,String studentId,String captureId,long at,long selected) {
        var stored=reader.capture(captureId);
        if(stored!=null) {
            var row=reader.captureRow(captureId);
            if(!Objects.equals(submission(stored).get("facilityId"),facilityId)||!Objects.equals(submission(stored).get("studentId"),studentId)
                    ||number(row,"received_at_ms")>at||number(row,"commit_revision")>selected)stored=null;
        }
        var found=new ArrayList<Map<String,Object>>();
        for(var row:reader.captureObservationRows(captureId)) {
            var currentRecord=reader.observation(row);var scope=object(currentRecord.get("scope"));
            if(!Objects.equals(scope.get("facilityId"),facilityId)||!Objects.equals(scope.get("studentId"),studentId)
                    ||number(row,"received_at_ms")>at||number(row,"commit_revision")>selected)continue;
            var states=reader.states(text(row,"observation_id"));Map<String,Object> state=null;
            for(var candidate:states)if(number(candidate,"commit_revision")<=selected&&number(candidate,"effective_at_ms")<=at)state=candidate;
            require(state!=null);found.add(project(currentRecord,state));
        }
        return new Snapshot(selected,stored,found);
    }
    /** All stored history for the facility through cutoff, including analysis-before-capture IDs.
     * Never trims to successful labels or a representative picture. Budget exhaustion fails the read. */
    public BatchSnapshot batchForJob(com.runnershigh.service.reports.ReportJobTransactions.Context context,String cutoff,Long watermark,BatchLimits limits) {
        Objects.requireNonNull(context);Objects.requireNonNull(limits);context.requireJdbc(jdbc);long at=epoch(cutoff);require(compare(cutoff,context.now())<=0);
        String facility=context.facilityId();var binding=transaction();long current=boundary(binding),selected=watermark==null?current:watermark;require(selected>=0&&selected<=current);
        var reader=new BudgetReader(current,binding,limits.maxJdbcRows());var identities=new TreeSet<List<String>>((a,b)->{int c=a.get(0).compareTo(b.get(0));return c!=0?c:a.get(1).compareTo(b.get(1));});
        for(String table:List.of("rhv_capture","rhv_observation"))for(var row:reader.rows("SELECT capture_id,student_id FROM "+table+" WHERE facility_id=? AND received_at_ms<=? AND commit_revision<=? ORDER BY capture_id,student_id",facility,at,selected)){
            identities.add(List.of(identifier(text(row,"capture_id")),identifier(text(row,"student_id"))));if(identities.size()>limits.maxCaptureBindings())throw budget();
        }
        var captures=new LinkedHashMap<String,Map<String,Object>>();var observations=new LinkedHashMap<String,Map<String,Object>>();
        for(var identity:identities){var value=projectSnapshot(reader,facility,identity.get(1),identity.get(0),at,selected);
            if(value.capture()!=null){var old=captures.putIfAbsent(identity.get(0),value.capture());require(old==null||old.equals(value.capture()));}
            for(var observation:value.observations()){String id=text(observationSubmission(observation),"observationId");var old=observations.putIfAbsent(id,observation);require(old==null||old.equals(observation));}
        }
        var sessionIds=new TreeSet<String>();for(var row:reader.rows("SELECT session_id FROM rhv_study_event WHERE facility_id=? GROUP BY session_id,event_id ORDER BY session_id,event_id",facility)){
            sessionIds.add(identifier(text(row,"session_id")));if(sessionIds.size()>limits.maxSessionIds())throw budget();
        }
        var events=new LinkedHashMap<String,Map<String,Object>>();for(String session:sessionIds)for(var event:reader.events("session_id=?",session)){
            require(Objects.equals(event.get("facilityId"),facility));if(epoch(event.get("receivedAt"))>at)continue;
            var commits=reader.rows("SELECT commit_revision FROM rhv_intake_event_commit WHERE event_id=? AND event_revision=?",event.get("eventId"),event.get("eventRevision"));require(commits.size()<=1);
            if(!commits.isEmpty()&&number(commits.getFirst(),"commit_revision")>selected)continue;
            String key=text(event,"eventId")+":"+countValue(event.get("eventRevision"));var old=events.putIfAbsent(key,event);require(old==null||old.equals(event));
        }
        context.requireJdbc(jdbc);context.now();sameBinding(binding);require(boundary(binding)==current);
        context.beforeCommit(()->{context.requireJdbc(jdbc);context.now();require(boundary(binding)==current);});
        return new BatchSnapshot(selected,cutoff,new ArrayList<>(captures.values()),new ArrayList<>(observations.values()),new ArrayList<>(events.values()));
    }
    /** First job phase only: directory X precedes this intake barrier. No input is materialized here. */
    public long acquireReportCutoff(com.runnershigh.service.reports.ReportJobTransactions.Context context){
        context.requireJdbc(jdbc);var binding=transaction();long value=boundary(binding);context.now();sameBinding(binding);return value;
    }
    /** Per-student legacy compatibility. Bounded metadata and the exact frozen receipt/commit/event cutoffs;
     * never invokes the facility-wide reader or holds the global intake X while preparing a student. */
    public BatchSnapshot batchForJobStudent(com.runnershigh.service.reports.ReportJobTransactions.Context context,
            Map<String,Object> period,String studentId,String cutoff,long selected,long eventMaxSeq,BatchLimits limits){
        context.requireJdbc(jdbc);Objects.requireNonNull(limits);require(id(studentId)&&Objects.equals(context.facilityId(),period.get("facilityId"))&&Objects.equals(context.serviceDate(),period.get("serviceDate"))&&compare(cutoff,context.now())<=0&&count(eventMaxSeq,0));
        String facility=context.facilityId();long at=epoch(cutoff);var binding=transaction();
        var watermarkRows=jdbc.queryForList("SELECT singleton,revision FROM rhv_intake_revision WHERE singleton=1");require(watermarkRows.size()==1&&number(watermarkRows.getFirst(),"singleton")==1);long current=number(watermarkRows.getFirst(),"revision");require(selected>=0&&selected<=current&&current<=MAX);
        var checkedPeriod=com.runnershigh.service.aggregation.StudyReadModels.period(period);String start=(String)checkedPeriod.get("start"),end=(String)checkedPeriod.get("end");
        long from=epoch(start),until=epoch(end);
        var reader=new BudgetReader(current,binding,limits.maxJdbcRows());var identities=new TreeSet<String>();
        // Wire instants are canonical UTC YYYY-MM-DDTHH:mm:ss.SSSZ. Binary ordering is therefore
        // the same millisecond [start,end) ordering, without MySQL/session-timezone conversion.
        String timeJson="JSON_EXTRACT(c.record_json,'$.submission.capturedAt')",timeText="JSON_UNQUOTE("+timeJson+")";
        String capturedAt="CAST("+timeText+" AS BINARY)";
        String inPeriod=capturedAt+">=CAST(? AS BINARY) AND "+capturedAt+"<CAST(? AS BINARY)";
        // Date selection must not hide corrupt stored data. Establish exactly the wire's ASCII
        // UTC-millisecond/Gregorian shape before excluding an old date. CASE guards every numeric
        // CAST; ELSE 0 also covers JSON null/missing/non-string values without SQL NULL ambiguity.
        // Invalid/undated values are retained and rejected by the existing strict body projector.
        String year="CAST(SUBSTRING("+timeText+",1,4) AS UNSIGNED)";
        String leap="(MOD("+year+",400)=0 OR (MOD("+year+",4)=0 AND MOD("+year+",100)<>0))";
        String monthDays="CASE SUBSTRING("+timeText+",6,2) WHEN '02' THEN 28+IF("+leap+",1,0) WHEN '04' THEN 30 WHEN '06' THEN 30 WHEN '09' THEN 30 WHEN '11' THEN 30 ELSE 31 END";
        String canonicalTime="CASE WHEN JSON_TYPE("+timeJson+")='STRING' AND OCTET_LENGTH("+timeText+")=24 AND REGEXP_LIKE("+timeText+",'^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9][.][0-9]{3}Z$','c') THEN CAST(SUBSTRING("+timeText+",9,2) AS UNSIGNED)<=("+monthDays+") ELSE 0 END";
        // Filter known dates before BudgetReader debits materialized rows. Retained historical
        // photos must not spend today's identity/body budget or select today's raw/mixed branch.
        for(var row:reader.rows("SELECT c.capture_id FROM rhv_capture c WHERE c.facility_id=? AND c.student_id=? AND c.received_at_ms<=? AND c.commit_revision<=? AND (NOT ("+canonicalTime+") OR ("+inPeriod+")) ORDER BY c.capture_id",facility,studentId,at,selected,start,end)){
            identities.add(identifier(text(row,"capture_id")));if(identities.size()>limits.maxCaptureBindings())throw budget();
        }
        // An observation has no capture time. Only a same-scope capture visible at BOTH frozen
        // cutoffs may establish its day. Missing/foreign-scope/late captures leave it undated;
        // preserve that original conservative contribution and budget, never guess from receipts
        // or analyzedAt and never use a future capture to reinterpret an earlier snapshot.
        // Conflict quarantine is terminal: a later matching capture does not resolve it. Only
        // conflict states visible at this snapshot may prevent date attribution.
        String observationSql="""
                SELECT o.capture_id FROM rhv_observation o
                LEFT JOIN rhv_capture c ON c.capture_id=o.capture_id AND c.facility_id=o.facility_id
                    AND c.student_id=o.student_id AND c.device_id=o.device_id
                    AND c.received_at_ms<=? AND c.commit_revision<=?
                WHERE o.facility_id=? AND o.student_id=? AND o.received_at_ms<=? AND o.commit_revision<=?
                    AND (c.capture_id IS NULL OR NOT (%s) OR (%s) OR EXISTS(
                        SELECT 1 FROM rhv_observation_state s WHERE s.observation_id=o.observation_id
                            AND s.capture_link='scope_conflict' AND s.commit_revision<=? AND s.effective_at_ms<=?))
                ORDER BY o.capture_id,o.observation_id
                """.formatted(canonicalTime,inPeriod);
        for(var row:reader.rows(observationSql,at,selected,facility,studentId,at,selected,start,end,selected,at)){
            identities.add(identifier(text(row,"capture_id")));if(identities.size()>limits.maxCaptureBindings())throw budget();
        }
        var captures=new LinkedHashMap<String,Map<String,Object>>();var observations=new LinkedHashMap<String,Map<String,Object>>();
        for(String capture:identities){var value=projectSnapshot(reader,facility,studentId,capture,at,selected);var visible=value.capture();
            boolean belongs=visible!=null&&from<=epoch(submission(visible).get("capturedAt"))&&epoch(submission(visible).get("capturedAt"))<until;
            if(belongs)captures.put(capture,visible);
            for(var o:value.observations())if("scope_conflict".equals(o.get("captureLink"))||visible==null||!sameScope(submission(visible),object(o.get("scope")))||belongs)observations.put(text(observationSubmission(o),"observationId"),o);
        }
        var sessionIds=new TreeSet<String>();
        for(var row:reader.rows("SELECT DISTINCT session_id FROM rhv_study_event WHERE facility_id=? AND student_id=? AND received_at_ms<=? AND report_source_seq<=? ORDER BY session_id",facility,studentId,at,eventMaxSeq)){
            sessionIds.add(identifier(text(row,"session_id")));if(sessionIds.size()>limits.maxSessionIds())throw budget();
        }
        var events=new LinkedHashMap<String,Map<String,Object>>();
        for(String session:sessionIds)for(var event:reader.events("session_id=?",session)){
            require(Objects.equals(event.get("facilityId"),facility)&&Objects.equals(event.get("studentId"),studentId));if(epoch(event.get("receivedAt"))>at)continue;
            var sequence=reader.rows("SELECT report_source_seq FROM rhv_study_event WHERE event_id=? AND event_revision=?",event.get("eventId"),event.get("eventRevision"));require(sequence.size()==1);if(number(sequence.getFirst(),"report_source_seq")>eventMaxSeq)continue;
            var commits=reader.rows("SELECT commit_revision FROM rhv_intake_event_commit WHERE event_id=? AND event_revision=?",event.get("eventId"),event.get("eventRevision"));require(commits.size()<=1);if(!commits.isEmpty()&&number(commits.getFirst(),"commit_revision")>selected)continue;
            String key=text(event,"eventId")+":"+countValue(event.get("eventRevision"));var old=events.putIfAbsent(key,event);require(old==null||old.equals(event));
        }
        context.requireJdbc(jdbc);context.now();sameBinding(binding);
        return new BatchSnapshot(selected,cutoff,new ArrayList<>(captures.values()),new ArrayList<>(observations.values()),new ArrayList<>(events.values()));
    }
    private static MetadataReadBudget.Exceeded budget(){return new MetadataReadBudget.Exceeded();}
    private static Map<String,Object> project(Map<String,Object> record,Map<String,Object> state) {
        Long captureAt=nullableLong(state,"capture_received_at_ms");
        return ObservationWire.scopedObservation(map("scope",record.get("scope"),"revision",record.get("revision"),"captureLink",state.get("capture_link"),
                "captureReceivedAt",captureAt==null?null:ServiceTime.format(Instant.ofEpochMilli(captureAt))));
    }
    private class Reader {
        final long maximum;
        final Binding binding;
        final Set<List<String>> validatedCommandScopes=new HashSet<>();
        Reader(long maximum,Binding binding) { this.maximum=maximum;this.binding=binding;bound(); }
        void pending(String captureId) {require(capture(captureId)==null);}
        void revision(long value) {require(value>=1&&value<=maximum);}
        void bound() {sameBinding(binding);}
        List<Map<String,Object>> rows(String sql,Object...args) {bound();return jdbc.queryForList(sql+" FOR UPDATE",args);}
        Map<String,Object> one(List<Map<String,Object>> rows) {require(rows.size()<=1);return rows.isEmpty()?null:rows.getFirst();}
        void owner(String account,Map<String,Object> scope) {
            var row=one(rows("SELECT account_id,facility_id,student_id FROM rhv_device_registration WHERE device_id=?",scope.get("deviceId")));
            require(row!=null&&Objects.equals(account,row.get("account_id"))&&Objects.equals(scope.get("facilityId"),row.get("facility_id"))&&Objects.equals(scope.get("studentId"),row.get("student_id")));
        }
        Map<String,Object> captureRow(String id) {
            return one(rows("SELECT * FROM rhv_capture WHERE capture_id=? OR payload_capture_id=?",identifier(id),id));
        }
        Map<String,Object> capture(String id) {
            var row=captureRow(id);if(row==null)return null;
            try {
                var result=ObservationWire.storedCapture(json(text(row,"record_json")));var input=submission(result);
                require(Objects.equals(row.get("capture_id"),input.get("captureId"))&&Objects.equals(id,input.get("captureId"))&&Objects.equals(row.get("payload_capture_id"),input.get("captureId")));
                for(String field:List.of("facilityId","studentId","deviceId"))require(Objects.equals(input.get(field),row.get(snake(field))));
                require(number(row,"received_at_ms")==epoch(result.get("receivedAt")));revision(number(row,"commit_revision"));owner(text(row,"account_id"),input);return result;
            }catch(RuntimeException bad){if(bad instanceof MetadataReadBudget.Exceeded)throw bad;throw dependency();}
        }
        Map<String,Object> key(String id) { return one(rows("SELECT * FROM rhv_observation_key WHERE observation_id=?",identifier(id))); }
        Map<String,Object> rawObservation(String id) {
            return one(rows("SELECT * FROM rhv_observation WHERE observation_id=? OR payload_observation_id=?",identifier(id),id));
        }
        List<Map<String,Object>> states(String id) {
            return rows("SELECT * FROM rhv_observation_state WHERE observation_id=? ORDER BY commit_revision,transition_order",id);
        }
        Map<String,Object> observation(Map<String,Object> row) {
            try {
                String id=text(row,"observation_id");var key=key(id);require(key!=null&&Objects.equals(key.get("key_kind"),"canonical")&&Objects.equals(key.get("capture_id"),row.get("capture_id")));
                require(one(rows("SELECT alias_id FROM rhv_observation_alias WHERE alias_id=?",id))==null);
                var original=ObservationWire.scopedObservation(ObservationStoredNumbers.focusRevision(object(json(text(row,"record_json"))),false));var input=observationSubmission(original);var scope=object(original.get("scope"));
                require(Objects.equals(id,input.get("observationId"))&&Objects.equals(row.get("payload_observation_id"),id)&&Objects.equals(row.get("capture_id"),input.get("captureId"))&&Objects.equals(row.get("payload_capture_id"),input.get("captureId"))
                        &&number(row,"analysis_revision")==countValue(input.get("analysisRevision"))&&number(row,"received_at_ms")==epoch(object(original.get("revision")).get("receivedAt")));
                for(String field:List.of("facilityId","studentId","deviceId"))require(Objects.equals(scope.get(field),row.get(snake(field))));
                revision(number(row,"commit_revision"));owner(text(row,"account_id"),scope);
                var history=states(id);require(!history.isEmpty()&&number(row,"state_count")==history.size()
                        &&number(row,"latest_state_revision")==number(history.getLast(),"commit_revision")&&number(row,"latest_state_order")==number(history.getLast(),"transition_order"));Map<String,Object> previous=null;long previousTime=Long.MIN_VALUE;
                for(var state:history) {
                    require(Objects.equals(state.get("observation_id"),id));long rev=number(state,"commit_revision");revision(rev);require(number(state,"transition_order")>=1&&number(state,"effective_at_ms")>=number(row,"received_at_ms")&&number(state,"effective_at_ms")>=previousTime);
                    var projected=project(original,state);
                    if(previous==null)require(rev==number(row,"commit_revision")&&number(state,"effective_at_ms")==number(row,"received_at_ms")&&original.equals(projected));
                    else {
                        require(number(previous,"commit_revision")<rev||(number(previous,"commit_revision")==rev&&number(previous,"transition_order")<number(state,"transition_order")));
                        String before=text(previous,"capture_link"),after=text(state,"capture_link");
                        require(!before.equals(after)&&!before.equals("scope_conflict")&&(after.equals("scope_conflict")||(before.equals("pending_capture")&&after.equals("linked"))));
                    }
                    if(Objects.equals(state.get("capture_link"),"linked")) {
                        var capture=capture(text(input,"captureId"));require(capture!=null&&sameScope(submission(capture),scope)&&epoch(capture.get("receivedAt"))==number(state,"capture_received_at_ms")
                                &&number(state,"effective_at_ms")>=epoch(capture.get("receivedAt"))&&number(captureRow(text(input,"captureId")),"commit_revision")<=rev);
                    }
                    previous=state;previousTime=number(state,"effective_at_ms");
                }
                require(!Objects.equals(history.getFirst().get("capture_link"),"scope_conflict"));
                if(Objects.equals(history.getLast().get("capture_link"),"pending_capture"))pending(text(input,"captureId"));
                // Every alias/key edge for this canonical is validated, not followed recursively.
                for(var alias:rows("SELECT a.*, k.key_kind,k.capture_id FROM rhv_observation_alias a LEFT JOIN rhv_observation_key k ON k.observation_id=a.alias_id WHERE a.canonical_id=?",id)) {
                    require(Objects.equals(alias.get("key_kind"),"alias")&&Objects.equals(alias.get("capture_id"),input.get("captureId"))&&!Objects.equals(alias.get("alias_id"),id));revision(number(alias,"commit_revision"));
                    require(number(alias,"commit_revision")>=number(row,"commit_revision")&&rawObservation(text(alias,"alias_id"))==null);
                }
                return project(original,history.getLast());
            }catch(RuntimeException bad){if(bad instanceof MetadataReadBudget.Exceeded)throw bad;throw dependency();}
        }
        Map<String,Object> byId(String id) {
            var key=key(id);var row=rawObservation(id);var alias=one(rows("SELECT * FROM rhv_observation_alias WHERE alias_id=?",id));
            if(key==null) {require(row==null&&alias==null);return null;}
            if(Objects.equals(key.get("key_kind"),"canonical")) {require(row!=null&&alias==null);return observation(row);}
            require(Objects.equals(key.get("key_kind"),"alias")&&row==null&&alias!=null);revision(number(alias,"commit_revision"));
            row=rawObservation(text(alias,"canonical_id"));require(row!=null&&Objects.equals(key.get("capture_id"),row.get("capture_id"))&&number(alias,"commit_revision")>=number(row,"commit_revision"));return observation(row);
        }
        List<Map<String,Object>> captureObservationRows(String id) {
            identifier(id);
            var candidates=rows("SELECT * FROM rhv_observation WHERE capture_id=? OR payload_capture_id=? ORDER BY analysis_revision,observation_id",id,id);
            var found=new HashSet<String>();for(var row:candidates) {var result=observation(row);require(Objects.equals(observationSubmission(result).get("captureId"),id));found.add(text(row,"observation_id"));}
            for(var key:rows("SELECT * FROM rhv_observation_key WHERE capture_id=?",id)) {var value=byId(text(key,"observation_id"));require(value!=null&&Objects.equals(observationSubmission(value).get("captureId"),id));if(Objects.equals(key.get("key_kind"),"canonical"))require(found.contains(text(key,"observation_id")));}
            return candidates;
        }
        List<Map<String,Object>> events(String predicate,Object...arguments) {
            var eventRows=rows("SELECT * FROM rhv_study_event WHERE "+predicate+" ORDER BY event_id,event_revision",arguments);
            var metadata=new HashMap<List<Object>,Map<String,Object>>();
            for(var row:rows("SELECT * FROM rhv_intake_event_commit WHERE "+predicate,arguments)) {
                var key=List.of(row.get("event_id"),number(row,"event_revision"));
                require(metadata.putIfAbsent(key,row)==null);
            }
            var values=new ArrayList<Map<String,Object>>();
            var origins=new HashMap<String,String>();
            for(var row:eventRows) {
                try {
                    var e=ObservationWire.event(json(text(row,"record_json")));
                    for(String field:List.of("eventId","sessionId","facilityId","studentId","deviceId"))
                        require(Objects.equals(e.get(field),row.get(snake(field))));
                    require(countValue(e.get("sequence"))==number(row,"sequence")&&countValue(e.get("eventRevision"))==number(row,"event_revision")
                            &&epoch(e.get("occurredAt"))==number(row,"occurred_at_ms")&&epoch(e.get("receivedAt"))==number(row,"received_at_ms"));
                    String provenance=text(row,"provenance"),session=text(e,"sessionId");
                    require(member(provenance,"study_command","observation_intake"));
                    String previous=origins.putIfAbsent(session,provenance);
                    require(previous==null||previous.equals(provenance));
                    if(previous==null)require(rows("SELECT event_id FROM rhv_study_event WHERE session_id=? AND provenance<>?",session,provenance).isEmpty());
                    var commit=metadata.remove(List.of(row.get("event_id"),number(row,"event_revision")));
                    if(provenance.equals("study_command")) {
                        require(number(row,"event_revision")==1&&commit==null);ownerFromEvent(e);
                        var commandScope=List.of(text(e,"facilityId"),text(e,"studentId"));
                        if(validatedCommandScopes.add(commandScope))assertCommandHistory(map("facilityId",e.get("facilityId"),"studentId",e.get("studentId")));
                    } else {
                        require(commit!=null);revision(number(commit,"commit_revision"));owner(text(commit,"account_id"),e);
                        require(Objects.equals(commit.get("session_id"),session));
                    }
                    values.add(e);
                }catch(RuntimeException bad){if(bad instanceof MetadataReadBudget.Exceeded)throw bad;throw dependency();}
            }
            require(metadata.isEmpty());
            return List.copyOf(values);
        }
        void ownerFromEvent(Map<String,Object> event) {
            var row=one(rows("SELECT account_id,facility_id,student_id FROM rhv_device_registration WHERE device_id=?",event.get("deviceId")));require(row!=null);owner(text(row,"account_id"),event);
        }
        void assertCommandHistory(Map<String,Object> scope){new com.runnershigh.service.study.MysqlStudyRepository(jdbc).assertHistory(scope);}
    }
    private final class BudgetReader extends Reader {
        final MetadataReadBudget budget;
        BudgetReader(long maximum,Binding binding,int rows){super(maximum,binding);budget=new MetadataReadBudget(rows);}
        @Override List<Map<String,Object>> rows(String sql,Object...arguments){
            bound();var result=budget.rows(jdbc,sql,arguments);bound();return result;
        }
        @Override void assertCommandHistory(Map<String,Object> scope){
            bound();int consumed=new com.runnershigh.service.study.MysqlStudyRepository(jdbc).assertHistoryBounded(scope,budget.remaining());
            budget.consume(consumed);bound();
        }
    }
    private static String snake(String field) {
        return switch(field) {case "facilityId"->"facility_id";case "studentId"->"student_id";case "deviceId"->"device_id";case "eventId"->"event_id";case "sessionId"->"session_id";default->throw dependency();};
    }
    private final class Tx extends Reader implements ObservationTransaction {
        final SessionBoundTransactions.Context context;final boolean eventsMode;final String account;final String now;final long received;
        boolean active=true;long revision;long order;
        boolean finishing;
        final Set<String> newCaptures=new HashSet<>(), touchedCaptures=new HashSet<>();
        final Thread ownerThread=Thread.currentThread();
        Tx(SessionBoundTransactions.Context context,boolean events,long maximum,Binding binding) {
            super(maximum,binding);this.context=context;eventsMode=events;account=context.authorization().accountId();require(id(account));
            now=ServiceTime.format(context.now());received=epoch(now);revision=maximum;
        }
        void alive() {require(active&&ownerThread==Thread.currentThread());bound();require(context.action().equals(eventsMode?"study.write":"observation.write"));context.now();}
        void mode(boolean events) {alive();require(eventsMode==events);}
        int update(String sql,Object... arguments) {alive();int changed=jdbc.update(sql,arguments);bound();return changed;}
        @Override void revision(long value) {require(value>=1&&value<=revision);}
        @Override void pending(String captureId) {
            if(!finishing&&newCaptures.contains(captureId))return;
            super.pending(captureId);
        }
        void finish() {alive();finishing=true;for(String id:touchedCaptures)captureObservationRows(id);}
        void scope(Map<String,Object> value) {
            var scope=context.authorization().scope();
            if(scope instanceof AccessDecision.FacilityScope facility)require(Objects.equals(value.get("facilityId"),facility.facilityId()));
            else if(scope instanceof AccessDecision.StudentsScope students)require(Objects.equals(value.get("facilityId"),students.facilityId())&&students.studentIds().contains(value.get("studentId")));
            else throw dependency();
            owner(account,value);
        }
        long change() {
            alive();if(revision==maximum) {require(maximum<MAX);revision=maximum+1;require(update("UPDATE rhv_intake_revision SET revision=? WHERE singleton=1 AND revision=?",revision,maximum)==1);checkpoint.accept("revision");}
            return revision;
        }
        @Override public String accountId(){alive();return account;}
        @Override public String receivedAt(){alive();return now;}
        @Override public Map<String,Object> getCapture(String id){alive();return capture(id);}
        @Override public Map<String,Object> getObservation(String id){alive();return byId(id);}
        @Override public Map<String,Object> getObservationRevision(String id,long rev) {
            alive();require(count(rev,1));Map<String,Object> result=null;for(var row:captureObservationRows(id))if(number(row,"analysis_revision")==rev){require(result==null);result=observation(row);}return result;
        }
        @Override public List<Map<String,Object>> listCaptureObservations(String id){alive();return captureObservationRows(id).stream().map(this::observation).toList();}
        @Override public void putCapture(Map<String,Object> input) {
            mode(false);var record=ObservationWire.storedCapture(input);var s=submission(record);scope(s);require(Objects.equals(record.get("receivedAt"),now));String id=text(s,"captureId");var old=capture(id);
            if(old!=null){require(old.equals(record));return;}
            update("INSERT INTO rhv_capture(capture_id,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json) VALUES (?,?,?,?,?,?,?,?)",id,account,s.get("facilityId"),s.get("studentId"),s.get("deviceId"),received,change(),encode(record));checkpoint.accept("capture");
            newCaptures.add(id);touchedCaptures.add(id);
        }
        @Override public void putObservation(Map<String,Object> input) {
            mode(false);var record=ObservationWire.scopedObservation(input);var s=observationSubmission(record);String id=text(s,"observationId");var old=byId(id);
            if(old==null) {
                var owner=object(record.get("scope"));scope(owner);require(Objects.equals(object(record.get("revision")).get("receivedAt"),now));
                require(getObservationRevision(text(s,"captureId"),countValue(s.get("analysisRevision")))==null);long rev=change();
                update("INSERT INTO rhv_observation_key(observation_id,capture_id,key_kind) VALUES (?,?,'canonical')",id,s.get("captureId"));checkpoint.accept("observation_key");
                update("INSERT INTO rhv_observation(observation_id,capture_id,analysis_revision,account_id,facility_id,student_id,device_id,received_at_ms,commit_revision,record_json,latest_state_revision,latest_state_order,state_count) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,0)",id,s.get("captureId"),s.get("analysisRevision"),account,owner.get("facilityId"),owner.get("studentId"),owner.get("deviceId"),received,rev,encode(ObservationStoredNumbers.focusRevision(record,true)),rev,order+1);checkpoint.accept("observation");
            } else {
                require(Objects.equals(observationSubmission(old).get("observationId"),id)&&Objects.equals(old.get("scope"),record.get("scope"))&&Objects.equals(old.get("revision"),record.get("revision")));
                if(old.equals(record))return;
                String before=text(old,"captureLink"),after=text(record,"captureLink");require(!before.equals("scope_conflict")&&(after.equals("scope_conflict")||(before.equals("pending_capture")&&after.equals("linked"))));
                if(after.equals("linked"))scope(object(record.get("scope")));
                require(received>=epoch(object(record.get("revision")).get("receivedAt")));
            }
            update("INSERT INTO rhv_observation_state(observation_id,commit_revision,transition_order,effective_at_ms,capture_link,capture_received_at_ms) VALUES (?,?,?,?,?,?)",id,change(),++order,received,record.get("captureLink"),record.get("captureReceivedAt")==null?null:epoch(record.get("captureReceivedAt")));checkpoint.accept("observation_state");
            require(update("UPDATE rhv_observation SET latest_state_revision=?,latest_state_order=?,state_count=state_count+1 WHERE observation_id=?",revision,order,id)==1);checkpoint.accept("observation_anchor");
            touchedCaptures.add(text(s,"captureId"));
            require(observation(Objects.requireNonNull(rawObservation(id))).equals(record));
        }
        @Override public void putObservationAlias(String alias,String canonical) {
            mode(false);identifier(alias);identifier(canonical);require(!alias.equals(canonical));var original=byId(canonical);require(original!=null&&Objects.equals(observationSubmission(original).get("observationId"),canonical));scope(object(original.get("scope")));
            var existing=byId(alias);if(existing!=null){require(Objects.equals(observationSubmission(existing).get("observationId"),canonical));return;}
            update("INSERT INTO rhv_observation_key(observation_id,capture_id,key_kind) VALUES (?,?,'alias')",alias,observationSubmission(original).get("captureId"));checkpoint.accept("alias_key");
            update("INSERT INTO rhv_observation_alias(alias_id,canonical_id,commit_revision) VALUES (?,?,?)",alias,canonical,change());checkpoint.accept("alias");require(byId(alias).equals(original));
        }
        @Override public Map<String,Object> getSessionEvent(String id,long revision) {alive();require(count(revision,1));return listEventRevisions(id).stream().filter(e->countValue(e.get("eventRevision"))==revision).findFirst().orElse(null);}
        @Override public List<Map<String,Object>> listEventRevisions(String id) {alive();return events("event_id=?",identifier(id));}
        @Override public List<Map<String,Object>> listSessionEvents(String id) {alive();return events("session_id=?",identifier(id));}
        @Override public boolean isCommandOwnedEvent(String id) {alive();identifier(id);var values=events("event_id=?",id);return !values.isEmpty()&&Objects.equals(one(rows("SELECT provenance FROM rhv_study_event WHERE event_id=? AND event_revision=1",id)).get("provenance"),"study_command");}
        @Override public boolean isCommandOwnedSession(String id) {alive();identifier(id);events("session_id=?",id);return !rows("SELECT event_id FROM rhv_study_event WHERE session_id=? AND provenance='study_command'",id).isEmpty();}
        @Override public void putSessionEvent(Map<String,Object> input) {
            mode(true);var e=ObservationWire.event(input);scope(e);String id=text(e,"eventId");var existing=getSessionEvent(id,countValue(e.get("eventRevision")));
            if(existing!=null){require(existing.equals(e));return;}
            require(!isCommandOwnedEvent(id)&&!isCommandOwnedSession(text(e,"sessionId"))&&Objects.equals(e.get("receivedAt"),now));
            var prior=listEventRevisions(id);if(!prior.isEmpty()) {
                var first=prior.getFirst();for(String field:List.of("eventId","sessionId","facilityId","studentId","deviceId","sequence"))require(Objects.equals(e.get(field),first.get(field)));
            } else {
                for(var previous:listSessionEvents(text(e,"sessionId")))require(sameScope(previous,e)&&countValue(previous.get("sequence"))!=countValue(e.get("sequence")));
                var owner=one(rows("SELECT facility_id,student_id FROM rhv_study_session WHERE session_id=?",e.get("sessionId")));
                if(owner==null)update("INSERT INTO rhv_study_session(session_id,facility_id,student_id) VALUES (?,?,?)",
                        e.get("sessionId"),e.get("facilityId"),e.get("studentId"));
                else require(Objects.equals(owner.get("facility_id"),e.get("facilityId"))&&Objects.equals(owner.get("student_id"),e.get("studentId")));
                checkpoint.accept("event_identity");
            }
            update("""
                    INSERT INTO rhv_study_event (event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,
                        provenance,occurred_at_ms,received_at_ms,record_json)
                    VALUES (?,?,?,?,?,?,?,'observation_intake',?,?,?)
                    """,id,e.get("eventRevision"),e.get("sessionId"),e.get("sequence"),e.get("facilityId"),e.get("studentId"),
                    e.get("deviceId"),epoch(e.get("occurredAt")),received,encode(e));checkpoint.accept("event_revision");
            update("INSERT INTO rhv_intake_event_commit(event_id,event_revision,session_id,commit_revision,account_id) VALUES (?,?,?,?,?)",id,e.get("eventRevision"),e.get("sessionId"),change(),account);checkpoint.accept("event_commit");require(getSessionEvent(id,countValue(e.get("eventRevision"))).equals(e));
        }
    }
}
