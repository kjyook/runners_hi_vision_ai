package com.runnershigh.service.reports;

import com.runnershigh.service.observations.*;
import com.runnershigh.service.study.StudyTransition;
import com.runnershigh.service.study.StudyWire;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.ReportPublicationEngineTest.change;

/** Genuine job/transaction and existing metadata/projector over scripted JDBC. No SQL engine or real auth. */
class ReportObservationBatchTest {
    static final String FACILITY="facility-a",DAY="2026-11-03",NOW="2026-11-03T13:00:00.000Z",CUT="2026-11-03T00:10:00.000Z";
    static final MysqlObservationRepository.BatchLimits LARGE=new MysqlObservationRepository.BatchLimits(100,100,10000);
    static long at(Object raw){return Instant.parse((String)raw).toEpochMilli();}
    static String text(Map<String,Object> row,String key){return (String)row.get(key);}
    static final class Sql extends JdbcTemplate {
        final List<String>queries=new ArrayList<>();final List<Long>limits=new ArrayList<>();
        final Map<String,Map<String,Object>>captures=new LinkedHashMap<>(),observations=new LinkedHashMap<>(),keys=new LinkedHashMap<>(),owners=new LinkedHashMap<>(),identities=new LinkedHashMap<>();
        final Map<String,List<Map<String,Object>>>states=new LinkedHashMap<>(),revisions=new LinkedHashMap<>();final List<Map<String,Object>>commits=new ArrayList<>();
        final List<Map<String,Object>>commandRows=new ArrayList<>(),commandEvents=new ArrayList<>();final List<String>rowMapperQueries=new ArrayList<>();Map<String,Object>studyState;
        long watermark=10;boolean leakForeignEnumeration;Runnable afterSessions=()->{};
        Sql(DataSource source){super(source);}
        static List<Map<String,Object>> find(Collection<Map<String,Object>> rows,Predicate<Map<String,Object>> test){return rows.stream().filter(test).map(ObservationValues::copy).toList();}
        static List<Map<String,Object>> present(Map<String,Object> row){return row==null?List.of():List.of(copy(row));}
        @Override public List<Map<String,Object>>queryForList(String sql){return queryForList(sql,new Object[0]);}
        @Override public List<Map<String,Object>>queryForList(String sql,Object... supplied){
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());queries.add(sql);Object[]args=supplied;long limit=Long.MAX_VALUE;
            if(sql.endsWith(" LIMIT ? FOR UPDATE")){limit=((Number)supplied[supplied.length-1]).longValue();assertTrue(limit>=1);limits.add(limit);args=Arrays.copyOf(supplied,supplied.length-1);sql=sql.substring(0,sql.length()-" LIMIT ? FOR UPDATE".length());}
            else assertTrue(sql.endsWith(" FOR UPDATE"));
            var result=route(sql,args);return result.stream().limit(limit).toList();
        }
        List<Map<String,Object>>route(String sql,Object[]a){
            if(sql.contains("current_revision"))return List.of(map("singleton",1,"revision",1));
            if(sql.contains("FROM rhv_facility"))return List.of(map("facility_id",a[0],"status","active"));
            if(sql.contains("FROM rhv_intake_revision"))return List.of(map("singleton",1,"revision",watermark));
            if(sql.startsWith("SELECT capture_id,student_id FROM ")){var table=sql.contains("FROM rhv_capture ")?captures:observations;return find(table.values(),r->(leakForeignEnumeration||Objects.equals(r.get("facility_id"),a[0]))&&countValue(r.get("received_at_ms"))<=((Number)a[1]).longValue()&&countValue(r.get("commit_revision"))<=((Number)a[2]).longValue()).stream().map(r->pick(r,"capture_id","student_id")).toList();}
            if(sql.startsWith("SELECT session_id FROM rhv_study_event")){var result=find(identities.values(),r->Objects.equals(r.get("facility_id"),a[0]));afterSessions.run();return result.stream().map(r->pick(r,"session_id")).toList();}
            if(sql.contains("FROM rhv_device_registration"))return present(owners.get(a[0]));
            if(sql.contains("FROM rhv_capture"))return find(captures.values(),r->Objects.equals(r.get("capture_id"),a[0])||Objects.equals(r.get("payload_capture_id"),a[1]));
            if(sql.contains("FROM rhv_observation_alias"))return List.of();
            if(sql.contains("FROM rhv_observation_key")){if(sql.contains("WHERE observation_id"))return present(keys.get(a[0]));return find(keys.values(),r->Objects.equals(r.get("capture_id"),a[0]));}
            if(sql.contains("FROM rhv_observation_state"))return states.getOrDefault((String)a[0],List.of()).stream().map(ObservationValues::copy).toList();
            if(sql.contains("FROM rhv_observation")){
                if(sql.contains("WHERE observation_id"))return find(observations.values(),r->Objects.equals(r.get("observation_id"),a[0])||Objects.equals(r.get("payload_observation_id"),a[1]));
                return find(observations.values(),r->Objects.equals(r.get("capture_id"),a[0])||Objects.equals(r.get("payload_capture_id"),a[1])).stream().sorted(Comparator.comparingLong(r->countValue(r.get("analysis_revision")))).toList();
            }
            if(sql.contains("FROM rhv_intake_event_commit"))return find(commits,r->sql.contains("WHERE session_id")?Objects.equals(r.get("session_id"),a[0]):Objects.equals(r.get("event_id"),a[0])&&(a.length==1||Objects.equals(r.get("event_revision"),freeze(a[1]))));
            if(sql.startsWith("SELECT event_id FROM rhv_study_event WHERE session_id=? AND provenance<>?"))
                return find(identities.values(),r->Objects.equals(r.get("session_id"),a[0])&&!Objects.equals(r.get("provenance"),a[1]));
            if(sql.startsWith("SELECT * FROM rhv_study_event WHERE ")) {
                var key=sql.contains("WHERE session_id")?"session_id":"event_id";
                var selected=find(identities.values(),r->Objects.equals(r.get(key),a[0]));
                return selected.stream().flatMap(identity -> revisions.getOrDefault(text(identity, "event_id"), List.of()).stream()
                        .<Map<String,Object>>map(revision -> {
                            var row = new LinkedHashMap<>(identity);
                            row.putAll(revision);
                            return row;
                        })).toList();
            }
            if(sql.contains("FROM rhv_study_event i JOIN rhv_study_event r"))return List.of();
            throw new AssertionError("unexpected scripted query: "+sql);
        }
        @Override public <T>List<T>query(String sql,RowMapper<T> mapper,Object...a){
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());rowMapperQueries.add(sql);assertTrue(sql.contains(" LIMIT "),"command-history read must be bounded: "+sql);assertTrue(sql.endsWith(" FOR UPDATE"));long limit=((Number)a[a.length-1]).longValue();limits.add(limit);
            List<Map<String,Object>>rows;if(sql.contains("FROM rhv_study_event c "))rows=commandRows;else if(sql.contains("FROM rhv_study_session"))rows=present(studyState);else if(sql.contains("FROM rhv_study_event i "))rows=commandEvents;else throw new AssertionError("unexpected mapped query: "+sql);
            var result=new ArrayList<T>();for(var row:rows.stream().limit(limit).toList())try{
                var rs=(ResultSet)Proxy.newProxyInstance(ResultSet.class.getClassLoader(),new Class<?>[]{ResultSet.class},(o,m,args)->switch(m.getName()){
                    case "getString"->row.get((String)args[0])==null?null:row.get((String)args[0]).toString();case "getLong"->row.get((String)args[0])==null?0L:((Number)row.get((String)args[0])).longValue();case "wasNull"->false;default->throw new AssertionError("unexpected resultset method "+m.getName());});result.add(mapper.mapRow(rs,result.size()));
            }catch(java.sql.SQLException failure){throw new AssertionError(failure);}return result;
        }
    }
    static final class Setup implements AutoCloseable {
        final ReportPublicationEngineTest.Fixture source=new ReportPublicationEngineTest.Fixture();final ReportRepositoryTest.Store store=new ReportRepositoryTest.Store();final DataSource ds=store.source();final Sql jdbc=new Sql(ds);final ReportJobTransactions jobs;final MysqlObservationRepository repo=new MysqlObservationRepository(jdbc);
        final Map<String,Object>templateCapture=records(source.input.get("captures")).getFirst(),templateObservation=records(source.input.get("observations")).getFirst(),templateEvent=records(object(source.input.get("sessions")).get("events")).getFirst();
        Setup()throws Exception{jobs=new ReportJobTransactions(jdbc,new DataSourceTransactionManager(ds),Clock.fixed(Instant.parse(NOW),ZoneOffset.UTC),()->new ReportJobRegistry("batch-jobs-v1",List.of(map("jobId","batch-job","facilityId",FACILITY,"serviceDate",DAY,"policyHash","a".repeat(64),"validFrom","2026-11-03T00:00:00.000Z","validUntil","2026-11-04T00:00:00.000Z"))));}
        void owner(Map<String,Object>scope){jdbc.owners.put(text(scope,"deviceId"),map("account_id","synthetic-owner","facility_id",scope.get("facilityId"),"student_id",scope.get("studentId")));}
        Map<String,Object> capture(String id,String receipt,long commit){var submission=change(object(templateCapture.get("submission")),"captureId",id);var value=ObservationWire.storedCapture(change(templateCapture,"submission",submission,"receivedAt",receipt));owner(submission);var row=new LinkedHashMap<>(map("capture_id",id,"payload_capture_id",id,"facility_id",submission.get("facilityId"),"student_id",submission.get("studentId"),"device_id",submission.get("deviceId"),"received_at_ms",at(receipt),"commit_revision",commit,"account_id","synthetic-owner","record_json",encode(value)));jdbc.captures.put(id,row);return value;}
        Map<String,Object> state(String id,long commit,long order,String receipt,String link,String captureReceipt){return map("observation_id",id,"commit_revision",commit,"transition_order",order,"effective_at_ms",at(receipt),"capture_link",link,"capture_received_at_ms",captureReceipt==null?null:at(captureReceipt));}
        Map<String,Object> analysis(String id,String capture,long revision,String receipt,long commit,List<Map<String,Object>>history){var originalRevision=object(templateObservation.get("revision"));var submission=change(object(originalRevision.get("submission")),"observationId",id,"captureId",capture,"analysisRevision",revision,"focus",null);var first=history.getFirst();var value=ObservationWire.scopedObservation(change(templateObservation,"revision",change(originalRevision,"submission",submission,"receivedAt",receipt),"captureLink",first.get("capture_link"),"captureReceivedAt",first.get("capture_received_at_ms")==null?null:iso(countValue(first.get("capture_received_at_ms")))));var scope=object(value.get("scope"));owner(scope);var last=history.getLast();jdbc.observations.put(id,new LinkedHashMap<>(map("observation_id",id,"payload_observation_id",id,"capture_id",capture,"payload_capture_id",capture,"analysis_revision",revision,"received_at_ms",at(receipt),"commit_revision",commit,"facility_id",scope.get("facilityId"),"student_id",scope.get("studentId"),"device_id",scope.get("deviceId"),"account_id","synthetic-owner","record_json",encode(value),"state_count",history.size(),"latest_state_revision",last.get("commit_revision"),"latest_state_order",last.get("transition_order"))));jdbc.keys.put(id,map("observation_id",id,"key_kind","canonical","capture_id",capture));jdbc.states.put(id,history);return value;}
        Map<String,Object> pending(String id,String capture,long revision,String receipt,long commit){return analysis(id,capture,revision,receipt,commit,List.of(state(id,commit,1,receipt,"pending_capture",null)));}
        Map<String,Object> event(String id,String session,long revision,String receipt,long commit){var value=ObservationWire.event(change(templateEvent,"eventId",id,"sessionId",session,"eventRevision",revision,"receivedAt",receipt));owner(value);jdbc.identities.putIfAbsent(id,map("event_id",id,"session_id",session,"sequence",value.get("sequence"),"facility_id",value.get("facilityId"),"student_id",value.get("studentId"),"device_id",value.get("deviceId"),"provenance","observation_intake"));var metadata=map("event_id",id,"event_revision",revision,"session_id",session,"commit_revision",commit,"account_id","synthetic-owner");jdbc.commits.add(metadata);jdbc.revisions.computeIfAbsent(id,k->new ArrayList<>()).add(map("event_id",id,"event_revision",revision,"occurred_at_ms",at(value.get("occurredAt")),"received_at_ms",at(receipt),"record_json",encode(value),"commit_revision",commit,"account_id","synthetic-owner","metadata_session",session));return value;}
        Map<String,Object> command(String id,String kind,String receipt){var scope=pick(templateEvent,"facilityId","studentId","deviceId");Map<String,Object>previous=jdbc.studyState==null?null:object(json(text(jdbc.studyState,"record_json")));long revision=previous==null?0:countValue(previous.get("revision"));String oldSession=previous==null?null:text(object(previous.get("session")),"sessionId");var command=StudyWire.command(map("schemaVersion",1,"facilityId",scope.get("facilityId"),"studentId",scope.get("studentId"),"deviceId",scope.get("deviceId"),"clientInstanceId","tab","commandId",id,"kind",kind,"expectedRevision",revision,"sessionId",kind.equals("start")?null:oldSession));var outcome=StudyTransition.apply(previous==null?StudyWire.initial(command):previous,command,receipt,"session-"+id,"event-"+id);assertTrue(outcome.applied());var event=outcome.event();owner(event);var stored=StudyWire.stored(map("accountId","synthetic-owner","command",command,"receipt",outcome.receipt()));String eventId=text(event,"eventId"),session=text(event,"sessionId");var identity=map("event_id",eventId,"session_id",session,"sequence",event.get("sequence"),"facility_id",event.get("facilityId"),"student_id",event.get("studentId"),"device_id",event.get("deviceId"),"provenance","study_command");jdbc.identities.put(eventId,identity);jdbc.revisions.put(eventId,List.of(map("event_id",eventId,"event_revision",1,"occurred_at_ms",at(receipt),"received_at_ms",at(receipt),"record_json",encode(event),"commit_revision",null,"account_id",null,"metadata_session",null)));jdbc.commandRows.add(map("command_id",id,"account_id","synthetic-owner","facility_id",event.get("facilityId"),"student_id",event.get("studentId"),"command_device_id",event.get("deviceId"),"applied_revision",outcome.receipt().get("appliedRevision"),"event_id",eventId,"event_revision",1,"command_json",encode(stored),"device_account","synthetic-owner","device_facility",event.get("facilityId"),"device_student",event.get("studentId")));var joined=new LinkedHashMap<>(identity);joined.putAll(map("event_revision",1,"occurred_at_ms",at(receipt),"received_at_ms",at(receipt),"record_json",encode(event),"device_facility",event.get("facilityId"),"device_student",event.get("studentId")));jdbc.commandEvents.add(joined);jdbc.studyState=map("facility_id",scope.get("facilityId"),"student_id",scope.get("studentId"),"revision",outcome.state().get("revision"),"session_id",session,"record_json",encode(outcome.state()));return event;}
        MysqlObservationRepository.BatchSnapshot read(String cutoff,Long watermark,MysqlObservationRepository.BatchLimits limits){return jobs.execute(FACILITY,DAY,ctx->repo.batchForJob(ctx,cutoff,watermark,limits));}
        MysqlObservationRepository.BatchSnapshot read(){return read(CUT,null,LARGE);}
        public void close(){source.close();}
    }
    @Test void unionIncludesCaptureOnlyAndAnalysisBeforeCaptureWithoutInventingMissingCapture()throws Exception{try(var s=new Setup()){
        var capture=s.capture("photo-only","2026-11-03T00:00:00.600Z",1);var pending=s.pending("analysis-only","not-arrived",1,"2026-11-03T00:00:01.200Z",2);var batch=s.read();assertEquals(List.of(capture),batch.captures());assertEquals(List.of(pending),batch.observations());assertEquals(List.of(),batch.events());assertEquals(10,batch.watermark());assertEquals(CUT,batch.dataCutoff());assertThrows(UnsupportedOperationException.class,()->batch.captures().clear());assertThrows(UnsupportedOperationException.class,()->batch.observations().getFirst().put("captureLink","linked"));assertTrue(s.jdbc.limits.size()>2);
    }}
    @Test void allDistinctAnalysisRevisionsArePreservedInsteadOfLatestOnly()throws Exception{try(var s=new Setup()){
        var first=s.pending("analysis-one","missing",1,"2026-11-03T00:00:01.200Z",1);var second=s.pending("analysis-two","missing",2,"2026-11-03T00:00:02.200Z",2);var batch=s.read();assertEquals(List.of(first,second),batch.observations());assertTrue(batch.captures().isEmpty());
    }}
    @Test void delayedCaptureLinkUsesBothReceiptCutoffAndHistoricalWatermark()throws Exception{try(var s=new Setup()){
        String early="2026-11-03T00:00:01.200Z",later="2026-11-03T00:00:03.000Z";var capture=s.capture("late-photo",later,2);var pending=s.analysis("analysis","late-photo",1,early,1,List.of(s.state("analysis",1,1,early,"pending_capture",null),s.state("analysis",2,1,later,"linked",later)));
        var before=s.read("2026-11-03T00:00:02.000Z",null,LARGE);assertTrue(before.captures().isEmpty());assertEquals(List.of(pending),before.observations());var old=s.read(CUT,1L,LARGE);assertTrue(old.captures().isEmpty());assertEquals(List.of(pending),old.observations());var latest=s.read(CUT,2L,LARGE);assertEquals(List.of(capture),latest.captures());assertEquals("linked",latest.observations().getFirst().get("captureLink"));assertEquals(later,latest.observations().getFirst().get("captureReceivedAt"));
    }}
    @Test void delayedAnalysisReceiptDoesNotBecomeEligibleBecauseAnalysisTimeWasEarlier()throws Exception{try(var s=new Setup()){
        s.pending("late-analysis","missing",1,"2026-11-03T00:20:00.000Z",1);s.capture("late-photo","2026-11-03T00:20:00.000Z",2);assertTrue(s.read().observations().isEmpty());assertTrue(s.read().captures().isEmpty());assertEquals(1,s.read("2026-11-03T00:21:00.000Z",null,LARGE).observations().size());
    }}
    @Test void genericEventCorrectionsRespectReceiptAndIntakeWatermarkIndependently()throws Exception{try(var s=new Setup()){
        var first=s.event("event","session",1,"2026-11-03T00:00:01.000Z",1);var corrected=s.event("event","session",2,"2026-11-03T00:20:00.000Z",4);assertEquals(List.of(first),s.read().events());assertEquals(List.of(first),s.read("2026-11-03T00:21:00.000Z",3L,LARGE).events());assertEquals(List.of(first,corrected),s.read("2026-11-03T00:21:00.000Z",4L,LARGE).events());
    }}
    @Test void existingRowAndStateValidatorsRejectCorruptionInsteadOfReturningPartialBatch()throws Exception{
        for(String corruption:List.of("capture-payload","owner","analysis-key","state-count","state-link"))try(var s=new Setup()){
            if(corruption.startsWith("capture")||corruption.equals("owner")){s.capture("photo","2026-11-03T00:00:00.600Z",1);if(corruption.equals("owner"))s.jdbc.owners.clear();else s.jdbc.captures.get("photo").put("payload_capture_id","wrong");}
            else{s.pending("analysis","missing",1,"2026-11-03T00:00:01.200Z",1);if(corruption.equals("analysis-key"))s.jdbc.keys.clear();else if(corruption.equals("state-count"))s.jdbc.observations.get("analysis").put("state_count",2);else s.jdbc.states.put("analysis",List.of(s.state("analysis",1,1,"2026-11-03T00:00:01.200Z","linked","2026-11-03T00:00:00.600Z")));}
            assertThrows(IllegalStateException.class,s::read,corruption);
        }
    }
    @Test void crossFacilitySessionCollisionCannotLeakAnEvent()throws Exception{try(var s=new Setup()){
        s.event("local","session",1,"2026-11-03T00:00:01.000Z",1);s.event("foreign","session",1,"2026-11-03T00:00:01.000Z",2);var identity=s.jdbc.identities.get("foreign");s.jdbc.identities.put("foreign",change(identity,"facility_id","other","student_id","other-student","device_id","other-device"));var row=s.jdbc.revisions.get("foreign").getFirst();var payload=object(json(text(row,"record_json")));s.jdbc.revisions.put("foreign",List.of(change(row,"record_json",encode(change(payload,"facilityId","other","studentId","other-student","deviceId","other-device")))));s.jdbc.owners.put("other-device",map("account_id","synthetic-owner","facility_id","other","student_id","other-student"));assertThrows(IllegalStateException.class,s::read);
    }}
    @Test void validForeignRowsAreExcludedByScopedIdentityEnumeration()throws Exception{try(var s=new Setup()){
        s.capture("photo","2026-11-03T00:00:00.600Z",1);var row=s.jdbc.captures.get("photo");var value=object(json(text(row,"record_json")));var submission=object(value.get("submission"));s.jdbc.captures.put("photo",change(row,"facility_id","foreign","record_json",encode(change(value,"submission",change(submission,"facilityId","foreign")))));s.jdbc.owners.put(text(submission,"deviceId"),map("account_id","synthetic-owner","facility_id","foreign","student_id",submission.get("studentId")));assertTrue(s.read().captures().isEmpty());
    }}
    @Test void explicitCaptureSessionAndJdbcBudgetsRejectRatherThanTruncate()throws Exception{
        try(var s=new Setup()){s.capture("one","2026-11-03T00:00:00.600Z",1);s.capture("two","2026-11-03T00:00:00.600Z",2);assertEquals("observation_snapshot_budget_exceeded",assertThrows(IllegalStateException.class,()->s.read(CUT,null,new MysqlObservationRepository.BatchLimits(1,10,10000))).getMessage());}
        try(var s=new Setup()){s.event("one","session-one",1,"2026-11-03T00:00:01.000Z",1);s.event("two","session-two",1,"2026-11-03T00:00:01.000Z",2);assertEquals("observation_snapshot_budget_exceeded",assertThrows(IllegalStateException.class,()->s.read(CUT,null,new MysqlObservationRepository.BatchLimits(10,1,10000))).getMessage());}
        try(var s=new Setup()){s.capture("one","2026-11-03T00:00:00.600Z",1);assertEquals("observation_snapshot_budget_exceeded",assertThrows(IllegalStateException.class,()->s.read(CUT,null,new MysqlObservationRepository.BatchLimits(10,10,2))).getMessage());assertTrue(s.jdbc.limits.stream().allMatch(limit->limit>=1&&limit<=3));}
        assertThrows(IllegalArgumentException.class,()->new MysqlObservationRepository.BatchLimits(0,1,1));assertThrows(IllegalArgumentException.class,()->new MysqlObservationRepository.BatchLimits(1,0,1));assertThrows(IllegalArgumentException.class,()->new MysqlObservationRepository.BatchLimits(1,1,Integer.MAX_VALUE));
    }
    @Test void futureCutoffInvalidWatermarkForeignDatasourceAndEscapedJobAreDenied()throws Exception{try(var s=new Setup()){
        assertThrows(IllegalStateException.class,()->s.read("2026-11-03T13:00:00.001Z",null,LARGE));assertThrows(IllegalStateException.class,()->s.read(CUT,11L,LARGE));assertThrows(IllegalStateException.class,()->s.read(CUT,-1L,LARGE));var escaped=new AtomicReference<ReportJobTransactions.Context>();s.jobs.execute(FACILITY,DAY,ctx->{escaped.set(ctx);var foreign=new MysqlObservationRepository(new JdbcTemplate(new ReportRepositoryTest.Store().source()));assertThrows(IllegalStateException.class,()->foreign.batchForJob(ctx,CUT,null,LARGE));return null;});assertThrows(IllegalStateException.class,()->s.repo.batchForJob(escaped.get(),CUT,null,LARGE));
    }}
    @Test void intakeWatermarkChangingDuringTheReadInvalidatesSnapshot()throws Exception{try(var s=new Setup()){
        s.jdbc.afterSessions=()->s.jdbc.watermark++;assertThrows(IllegalStateException.class,s::read);
    }}
    @Test void intakeWatermarkChangingAfterReadStillCannotCommitItsSnapshot()throws Exception{try(var s=new Setup()){
        var callbackReturned=new java.util.concurrent.atomic.AtomicBoolean();assertThrows(IllegalStateException.class,()->s.jobs.execute(FACILITY,DAY,ctx->{var batch=s.repo.batchForJob(ctx,CUT,null,LARGE);callbackReturned.set(true);s.jdbc.watermark++;return batch;}));assertTrue(callbackReturned.get());assertTrue(s.store.rollbacks>0);
    }}
    @Test void commandOwnedEventsUseReceiptCutoffWithoutPretendingIntakeWatermarkCoversThem()throws Exception{try(var s=new Setup()){
        var first=s.command("start","start","2026-11-03T00:00:01.000Z");s.command("end","end","2026-11-03T00:20:00.000Z");assertEquals(List.of(first),s.read(CUT,0L,LARGE).events());assertFalse(s.jdbc.rowMapperQueries.isEmpty());assertTrue(s.jdbc.rowMapperQueries.stream().allMatch(q->q.contains(" LIMIT ")));
    }}
    @Test void commandHistoryConsumesTheSameRowBudgetAndRetainsOriginalChainValidation()throws Exception{
        try(var s=new Setup()){s.command("start","start","2026-11-03T00:00:01.000Z");s.command("end","end","2026-11-03T00:01:00.000Z");s.command("restart","start","2026-11-03T00:02:00.000Z");assertThrows(IllegalStateException.class,()->s.read(CUT,null,new MysqlObservationRepository.BatchLimits(100,100,12)));assertFalse(s.jdbc.rowMapperQueries.isEmpty());assertTrue(s.jdbc.rowMapperQueries.stream().allMatch(q->q.contains(" LIMIT ")));}
        try(var s=new Setup()){s.command("start","start","2026-11-03T00:00:01.000Z");s.jdbc.commandRows.clear();assertThrows(IllegalStateException.class,s::read);}
    }
}
