package com.runnershigh.service.reports.bounded;

import com.zaxxer.hikari.*;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import com.runnershigh.service.access.*;
import com.runnershigh.service.auth.*;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.reports.*;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.bounded.BoundedReportPorts.*;

/** Real MySQL/job/session/confirmation integration. Source-port fixtures do not claim real intake HTTP. */
@Testcontainers
class BoundedReportMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("bounded_reports").withUsername("test").withPassword("fixture-only").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static HikariDataSource data;static JdbcTemplate jdbc;static DataSourceTransactionManager manager;
    static final Instant START=Instant.parse("2026-11-03T13:00:00.000Z");
    static final class MutableClock extends Clock {volatile Instant value=START;public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return value;}}
    MutableClock clock;FixtureSources sources;ReportJobTransactions jobs;MysqlBoundedReportStore store;MysqlBoundedReportQueries queries;SessionBoundTransactions sessions;ReportInputConfiguration configuration;
    @BeforeAll static void setup(){var config=new HikariConfig();config.setJdbcUrl(MYSQL.getJdbcUrl());config.setUsername(MYSQL.getUsername());config.setPassword(MYSQL.getPassword());config.setMaximumPoolSize(5);config.setConnectionTimeout(5000);data=new HikariDataSource(config);jdbc=new JdbcTemplate(data);manager=new DataSourceTransactionManager(data);Flyway.configure().dataSource(data).load().migrate();}
    @AfterAll static void close(){if(data!=null)data.close();}
    static Map<String,Object> mutable(Object raw){return object(json(encode(raw)));}
    static Map<String,Object> rawFixture()throws Exception{var corpus=object(json(Files.readString(Path.of("src/test/resources/aggregation-golden.json"))));var input=mutable(((List<?>)records(corpus.get("cases")).getFirst().get("args")).getFirst());object(input.get("policy")).put("focus",null);var page=mutable(((List<?>)input.get("rosterPages")).getFirst());page.put("totalCount",1);page.put("nextOffset",null);input.put("rosterPages",List.of(page));return input;}
    static Object replaceCount(Object value){if(value instanceof Map<?,?> m){var result=new LinkedHashMap<String,Object>();m.forEach((k,v)->result.put((String)k,replaceCount(v)));return result;}if(value instanceof List<?> l)return l.stream().map(BoundedReportMysqlTest::replaceCount).toList();return value instanceof Number n&&n.longValue()==45?12L:value;}
    @BeforeEach void seed()throws Exception{
        for(String table:List.of("rhv_report_confirmation","rhv_report_publication_member","rhv_report_publication_job","rhv_report_slot","rhv_report_student_detail","rhv_report_student","rhv_report_bundle","rhv_report_day","SPRING_SESSION_ATTRIBUTES","SPRING_SESSION","rhv_report_roster_history WHERE directory_revision>0","rhv_access_grant WHERE grant_kind='student_assignment'","rhv_access_grant WHERE grant_kind='membership'","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");jdbc.update("INSERT INTO rhv_facility VALUES('facility-a','Synthetic','active')");
        for(String account:List.of("admin","teacher","empty")){jdbc.update("INSERT INTO rhv_account VALUES(?,?,'fixture','active',1,?)",account,account,Timestamp.from(START));jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,'facility-a',?,NULL,?,NULL)","membership-"+account,account,account.equals("admin")?"facility_admin":"teacher",Timestamp.from(START.minusSeconds(1)));int i=List.of("admin","teacher","empty").indexOf(account);jdbc.update("INSERT INTO SPRING_SESSION VALUES(?,?,?,?,1800,?,?)",uuid(i*2+1),uuid(i*2+2),START.toEpochMilli(),START.toEpochMilli(),START.plusSeconds(86400).toEpochMilli(),account);}
        for(String student:List.of("student-a","student-i","student-n","student-x"))jdbc.update("INSERT INTO rhv_student VALUES(?,'facility-a',?,'active')",student,"학생 "+student);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assigned','teacher','facility-a','student-i',?,NULL)",Timestamp.from(START.minusSeconds(1)));
        clock=new MutableClock();sources=new FixtureSources();configuration=new ReportInputConfiguration(map("period",sources.raw.get("period"),"firstDataCutoff",sources.raw.get("dataCutoff"),"supplementDataCutoff","2026-11-03T17:00:00.000Z"),sources.raw.get("policy"),null);
        var registry=new ReportJobRegistry("bounded-fixture-v1",List.of(map("jobId","configured-job","facilityId","facility-a","serviceDate","2026-11-03","policyHash",configuration.policyHash(),"validFrom","2026-11-03T00:00:00.000Z","validUntil","2026-11-04T00:00:00.000Z")));jobs=new ReportJobTransactions(jdbc,manager,clock,()->registry);store=new MysqlBoundedReportStore(jdbc,jobs,sources,new Limits(2,10,2_000_000,2,5,1000));queries=new MysqlBoundedReportQueries(jdbc,new MysqlBoundedReportQueries.Limits(2,200,2_000_000,100,10000));var access=new AccessService(jdbc,manager);var accounts=new AuthAccountRepository(jdbc);var policy=new AuthPolicy(Duration.ofHours(12),10,Duration.ofMinutes(1),100,2);sessions=new SessionBoundTransactions(new DirectoryTransactions(jdbc,access,accounts,policy,clock,manager),access,accounts,policy,jdbc,clock);
    }
    static String uuid(int i){return "00000000-0000-0000-0000-"+String.format("%012d",i);}
    <T>T read(String account,String student,java.util.function.Function<SessionBoundTransactions.Context,T> operation){int i=List.of("admin","teacher","empty").indexOf(account);return sessions.executeConcurrent(new AccountPrincipal(account,account,1,clock.instant().minusSeconds(1)),new MockHttpSession(null,uuid(i*2+2)),"report.read","facility-a",student,operation);}
    Request request(String slot){return new Request("configured-job",configuration,slot);}
    Map<String,Object> run(String slot){return new BoundedReportPublication(store).run(request(slot),30);}
    Map<String,Object> index(String account,Long revision,String after){return read(account,null,c->queries.index(c,"facility-a","2026-11-03",revision,after,2));}
    Map<String,Object> detail(String account,String student,long revision){return read(account,student,c->queries.detail(c,"facility-a","2026-11-03",student,BoundedReportPreparation.reportId("facility-a","2026-11-03",student),revision));}
    final class FixtureSources implements SourcePort {
        final Map<String,Object> raw;final Map<String,Object> interval;final AtomicInteger freezes=new AtomicInteger();boolean unavailable,candidateOnly,changed;
        FixtureSources()throws Exception{raw=rawFixture();var b=mutable(BoundedReportPreparationTest.batch());var period=object(raw.get("period"));b.put("period",period);b.put("scope",map("facilityId","facility-a","studentId","student-i","deviceId","device","sessionId","session","captureStreamId","stream","planId","plan","policyReceiptId","policy"));b.put("window",pick(period,"start","end"));var run=mutable(records(b.get("runs")).getFirst());run.put("firstAt",period.get("start"));run.put("count",12);b.put("runs",List.of(run));b.put("coverage",map("expectedObservations",12,"expectedCapturedObservations",12,"coveredPresenceObservations",12));var p=mutable(b.get("policy"));p.put("aggregationVersion",object(raw.get("policy")).get("version"));p.put("qualityPeriodMinutes",object(raw.get("policy")).get("periodMinutes"));b.put("policy",p);var summary=object(replaceCount(b.get("summary")));var pm=object(((List<?>)summary.get("periodMetrics")).getFirst());pm.put("periodKey",period.get("serviceDate")+":period:0");b.put("summary",summary);interval=StudyIntervalWire.batch(b);}
        public FrozenInput freeze(ReportJobTransactions.Context c,Request request){c.requireJdbc(jdbc);freezes.incrementAndGet();return new FrozenInput(100,100,100,100,map("fixtureSource","historical-roster"));}
        public RosterPage roster(ReportJobTransactions.Context c,JobSnapshot j,String after,int limit){c.requireJdbc(jdbc);if(unavailable)throw new RosterUnavailable("not_loaded");var ids=List.of("student-a","student-i","student-n","student-x").stream().filter(s->after==null||s.compareTo(after)>0).toList();var selected=ids.stream().limit(limit).map(s->map("studentId",s,"facilityId","facility-a","displayName","학생 "+s,"status","active","teacherAccountIds",List.of("teacher"))).toList();return new RosterPage(selected,ids.size()>limit?(String)selected.getLast().get("studentId"):null);}
        public StudentSources student(ReportJobTransactions.Context c,JobSnapshot j,Map<String,Object> member){c.requireJdbc(jdbc);String student=(String)member.get("studentId");if(student.equals("student-x"))throw new IllegalStateException("fixture_processing_failure");if(student.equals("student-a")){var input=mutable(raw);input.put("dataCutoff",j.dataCutoff());object(input.get("sessions")).put("receivedAt",j.dataCutoff());return new StudentSources(List.of(),input,null,List.of(map("sourceKind","raw-observations-v1","fixtureInputHash",manifestHash(raw))),true);}if(student.equals("student-i")){var b=mutable(interval);if(candidateOnly||changed){b.put("batchId","corrected-batch");b.put("revision",2);b.put("previousRevisionHash",StudyIntervalWire.contentHash(interval));}if(candidateOnly)b.put("candidates",List.of(map("evidenceId","evidence","captureId","capture","contentHash","e".repeat(64),"mimeType","image/jpeg","byteSize",100,"capturedAt",object(b.get("window")).get("start"),"reason","phone_interaction_observed","episodeKey","fixture-episode")));if(changed)b.put("limitations",List.of("late-input"));b=StudyIntervalWire.batch(b);String hash=StudyIntervalWire.contentHash(b);var receipt=StudyIntervalWire.receipt(map("schemaVersion",1,"batchId",b.get("batchId"),"intervalId",b.get("intervalId"),"revision",b.get("revision"),"contentHash",hash,"receivedAt","2026-11-03T00:04:01.000Z"));return new StudentSources(List.of(new MysqlStudyIntervalRepository.Stored(1,b,hash,receipt,new MysqlStudyIntervalRepository.Acceptance(j.policyHash(),"model-v1"))),null,null,List.of(),false);}return new StudentSources(List.of(),null,null,List.of(),false);}
    }
    void stageAll(Lease lease){while(store.snapshotPage(lease)){}for(int round=0;round<10;round++){var members=store.claimMembers(lease);for(var member:members)try{store.stage(lease,member,BoundedReportPreparation.prepare(lease.snapshot(),member,store.read(lease,member)));}catch(RuntimeException failure){store.retryMember(lease,member,"processing_failed");}if(store.beginFinish(lease))return;}fail("fixture did not finish staging");}
    void complete(Lease lease){stageAll(lease);assertEquals("published",store.finish(lease).get("status"));}
    @Test void stagingIsInvisibleAndCommitPublishesRawIntervalNoDataAndFailedRoster(){var claim=store.claim(request("first_22"),"worker-a");var lease=claim.lease();while(store.snapshotPage(lease)){}var members=store.claimMembers(lease);for(var m:members)store.stage(lease,m,BoundedReportPreparation.prepare(lease.snapshot(),m,store.read(lease,m)));assertEquals("not_found",detail("teacher","student-i",1).get("status"));assertEquals("not_found",index("admin",null,null).get("status"));var confirmations=new MysqlReportConfirmationRepository(jdbc);var target=new MysqlReportConfirmationRepository.Target("facility-a","student-i",BoundedReportPreparation.reportId("facility-a","2026-11-03","student-i"),1);assertEquals(MysqlReportConfirmationRepository.Missing.TARGET_NOT_FOUND,read("teacher","student-i",c->confirmations.read(c,target)));assertEquals(MysqlReportConfirmationRepository.Missing.TARGET_NOT_FOUND,sessions.executeForAssignedTeacher(new AccountPrincipal("teacher","teacher",1,START.minusSeconds(1)),new MockHttpSession(null,uuid(4)),"review.write","facility-a","student-i",c->confirmations.confirm(c,target)));complete(lease);var admin=index("admin",null,null);assertEquals(4L,object(admin.get("counts")).get("rosterStudents"));assertEquals(1L,object(admin.get("counts")).get("processingFailedStudents"));var teacher=index("teacher",null,null);assertEquals(1L,object(teacher.get("counts")).get("rosterStudents"));assertEquals("published",object(teacher.get("header")).get("publicationState"));assertFalse(encode(teacher).contains("student-x"));assertEquals("available",detail("teacher","student-i",1).get("status"));assertEquals("raw-observations-v1",object(detail("admin","student-a",1).get("document")).get("sourceKind"));assertEquals("no-data-v1",object(detail("admin","student-n",1).get("document")).get("sourceKind"));var empty=index("empty",null,null);assertEquals(List.of(),empty.get("items"));assertEquals(0L,object(empty.get("counts")).get("rosterStudents"));assertEquals("published",object(empty.get("header")).get("publicationState"));}
    @Test void expiredLeaseResumesFrozenJobAndStaleWorkerCannotStageOrFinish(){var a=store.claim(request("first_22"),"worker-a").lease();while(store.snapshotPage(a)){}var work=store.claimMembers(a);var prepared=BoundedReportPreparation.prepare(a.snapshot(),work.getFirst(),store.read(a,work.getFirst()));clock.value=clock.value.plusSeconds(2);var b=store.claim(request("first_22"),"worker-b").lease();assertNotNull(b);assertEquals(a.snapshot(),b.snapshot());assertEquals(1,sources.freezes.get());assertTrue(b.fence()>a.fence());assertThrows(RuntimeException.class,()->store.stage(a,work.getFirst(),prepared));assertThrows(RuntimeException.class,()->store.finish(a));complete(b);}
    @Test void duplicateAndUnchanged02CreateNoNewPublicVersionAndPreserveConfirmation(){assertEquals("published",run("first_22").get("status"));String report=BoundedReportPreparation.reportId("facility-a","2026-11-03","student-i");var confirmations=new MysqlReportConfirmationRepository(jdbc);var target=new MysqlReportConfirmationRepository.Target("facility-a","student-i",report,1);var first=sessions.executeForAssignedTeacher(new AccountPrincipal("teacher","teacher",1,START.minusSeconds(1)),new MockHttpSession(null,uuid(4)),"review.write","facility-a","student-i",c->confirmations.confirm(c,target));assertEquals("duplicate",run("first_22").get("status"));clock.value=Instant.parse("2026-11-03T17:00:00.000Z");sources.candidateOnly=true;assertEquals("unchanged",run("supplement_02").get("status"));assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle WHERE publication_state='committed'",Long.class));assertEquals("not_found",detail("teacher","student-i",2).get("status"));assertEquals(first,read("teacher","student-i",c->confirmations.read(c,target)));}
    @Test void changed02AppendsAndKeepsPreviousExactDocument(){assertEquals("published",run("first_22").get("status"));var old=detail("teacher","student-i",1);clock.value=Instant.parse("2026-11-03T17:00:00.000Z");sources.changed=true;assertEquals("published",run("supplement_02").get("status"));assertEquals(old,detail("teacher","student-i",1));var next=detail("teacher","student-i",2);assertEquals(map("reportId",BoundedReportPreparation.reportId("facility-a","2026-11-03","student-i"),"revision",1),next.get("supersedes"));}
    @Test void delayedFirstRecoveryUsesBothOriginalSlots(){clock.value=Instant.parse("2026-11-03T17:00:00.000Z");assertEquals("unchanged",run("supplement_02").get("status"));assertEquals(2L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_slot",Long.class));assertEquals("delayed_first",object(detail("teacher","student-i",1).get("header")).get("publicationKind"));}
    @Test void terminalRosterFailureIsNotAnEmptyPublishedReport(){sources.unavailable=true;assertEquals("roster_unavailable",run("first_22").get("status"));assertEquals("roster_unavailable",index("admin",null,null).get("status"));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle WHERE publication_state='committed'",Long.class));}
    @Test void indexHashPayloadHashCursorScopeAndBudgetsFailClosed(){assertEquals("published",run("first_22").get("status"));assertEquals("invalid_request",index("admin",null,"student-a").get("status"));assertEquals("invalid_request",index("teacher",1L,"student-a").get("status"));var row=jdbc.queryForMap("SELECT roster_json FROM rhv_report_publication_member WHERE student_id='student-i'");jdbc.update("UPDATE rhv_report_publication_member SET roster_json=JSON_SET(roster_json,'$.displayName','tampered') WHERE student_id='student-i'");assertThrows(RuntimeException.class,()->index("teacher",null,null));assertThrows(RuntimeException.class,()->detail("teacher","student-i",1));jdbc.update("UPDATE rhv_report_publication_member SET roster_json=? WHERE student_id='student-i'",row.get("roster_json"));assertEquals("available",detail("teacher","student-i",1).get("status"));jdbc.update("UPDATE rhv_report_student SET record_json=JSON_SET(record_json,'$.content.summary','tampered') WHERE student_id='student-i'");assertThrows(RuntimeException.class,()->detail("teacher","student-i",1));var small=new MysqlBoundedReportQueries(jdbc,new MysqlBoundedReportQueries.Limits(2,200,10,100,10000));assertThrows(RuntimeException.class,()->read("admin",null,c->small.index(c,"facility-a","2026-11-03",null,null,2)));}
    @Test void rawMetadataMarkerDoesNotLoadTheLargeLegacyBody(){String opaque=encode(map("legacyFixture","x".repeat(100000)));String report=BoundedReportPreparation.reportId("facility-a","2026-11-03","student-i");jdbc.update("INSERT INTO rhv_report_day(facility_id,service_date,latest_revision) VALUES('facility-a','2026-11-03',1)");jdbc.update("INSERT INTO rhv_report_bundle(facility_id,service_date,revision,facility_report_id,policy_hash,semantic_hash,data_cutoff_ms,published_at_ms,record_json) VALUES('facility-a','2026-11-03',1,?,?,?,?,?,?)",BoundedReportPreparation.reportId("facility-a","2026-11-03",null),configuration.policyHash(),"a".repeat(64),START.toEpochMilli(),START.toEpochMilli(),opaque);jdbc.update("INSERT INTO rhv_report_student(report_id,revision,facility_id,service_date,facility_revision,student_id,record_json) VALUES(?,1,'facility-a','2026-11-03',1,'student-i',?)",report,opaque);var tiny=new MysqlBoundedReportQueries(jdbc,new MysqlBoundedReportQueries.Limits(2,10,1,100,10000));assertEquals("legacy",read("admin",null,c->tiny.index(c,"facility-a","2026-11-03",null,null,2)).get("status"));assertEquals("legacy",read("teacher","student-i",c->tiny.detail(c,"facility-a","2026-11-03","student-i",report,1)).get("status"));}
    @Test void concurrentClaimsHaveOneOwnerAndOneFrozenSnapshot()throws Exception{try(var executor=Executors.newFixedThreadPool(2)){var a=executor.submit(()->store.claim(request("first_22"),"worker-a"));var b=executor.submit(()->store.claim(request("first_22"),"worker-b"));var results=List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS));assertEquals(1,results.stream().filter(c->c.lease()!=null).count());assertEquals(1,results.stream().filter(c->Objects.equals(c.status(),"busy")).count());assertEquals(1,sources.freezes.get());assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_publication_job",Long.class));}}
    @Test void finishRejectsCorruptedTerminalIndexWithoutPublishingAnyRevision(){var lease=store.claim(request("first_22"),"worker").lease();stageAll(lease);jdbc.update("UPDATE rhv_report_publication_member SET roster_json=JSON_SET(roster_json,'$.displayName','tampered') WHERE job_id=? AND student_id='student-i'",lease.snapshot().jobId());assertThrows(RuntimeException.class,()->store.finish(lease));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle WHERE publication_state='committed'",Long.class));assertEquals(0L,jdbc.queryForObject("SELECT latest_revision FROM rhv_report_day WHERE facility_id='facility-a' AND service_date='2026-11-03'",Long.class));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_slot",Long.class));}

    @Test void backfillPreservesEveryPublishedDocumentAndExistingConfirmation() {
        assertEquals("published",run("first_22").get("status"));
        String reportId = BoundedReportPreparation.reportId("facility-a","2026-11-03","student-i");
        var target = new MysqlReportConfirmationRepository.Target("facility-a","student-i",reportId,1);
        var confirmations = new MysqlReportConfirmationRepository(jdbc);
        var confirmation = sessions.executeForAssignedTeacher(
                new AccountPrincipal("teacher","teacher",1,START.minusSeconds(1)),new MockHttpSession(null,uuid(4)),
                "review.write","facility-a","student-i", c -> confirmations.confirm(c,target));
        var hashes = jdbc.queryForList("SELECT student_id,revision,payload_hash FROM rhv_report_student ORDER BY student_id");
        var original = new LinkedHashMap<String,Map<String,Object>>();
        for (String student : List.of("student-a","student-i","student-n")) {
            var document = detail("admin",student,1);
            assertEquals("available",document.get("status"));
            original.put(student,document);
        }
        var storage = new BoundedReportDetailStorage(jdbc);
        var tx = new TransactionTemplate(manager);
        assertThrows(IllegalStateException.class, () -> storage.splitExisting(2));
        assertEquals(2,tx.execute(status -> storage.splitExisting(2)).intValue());
        assertEquals(1,tx.execute(status -> storage.splitExisting(2)).intValue());
        assertEquals(0,tx.execute(status -> storage.splitExisting(2)).intValue());
        assertEquals(3L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student_detail",Long.class));
        assertEquals(hashes,jdbc.queryForList("SELECT student_id,revision,payload_hash FROM rhv_report_student ORDER BY student_id"));
        original.forEach((student,document) -> assertEquals(document,detail("admin",student,1)));
        assertEquals(confirmation,read("teacher","student-i", c -> confirmations.read(c,target)));
    }

    @Test void publishedSplitProtectsBothHashesAndExpiresDetailsBeforeReports() {
        var retention = new StudyRetentionPolicy(true);
        store = new MysqlBoundedReportStore(jdbc,jobs,sources,new Limits(2,10,2_000_000,2,5,1000),retention);
        queries = new MysqlBoundedReportQueries(jdbc,new MysqlBoundedReportQueries.Limits(2,200,2_000_000,100,10000),retention);
        assertEquals("published",run("first_22").get("status"));
        String reportId = BoundedReportPreparation.reportId("facility-a","2026-11-03","student-i");
        var original = detail("teacher","student-i",1);
        assertEquals("available",original.get("status"));
        var originalDocument = object(original.get("document"));
        assertFalse(records(object(originalDocument.get("timeline")).get("entries")).isEmpty());
        var stored = jdbc.queryForMap("""
                SELECT s.record_json, s.summary_hash, s.detail_hash, d.detail_json
                FROM rhv_report_student s JOIN rhv_report_student_detail d USING (report_id,revision)
                WHERE report_id=? AND revision=1
                """,reportId);
        assertTrue(hash(stored.get("summary_hash")));
        assertTrue(hash(stored.get("detail_hash")));
        jdbc.update("UPDATE rhv_report_student SET record_json=JSON_SET(record_json,'$.content.summary','tampered') WHERE report_id=?",reportId);
        assertThrows(IllegalStateException.class, () -> detail("teacher","student-i",1));
        jdbc.update("UPDATE rhv_report_student SET record_json=? WHERE report_id=?",stored.get("record_json"),reportId);
        jdbc.update("UPDATE rhv_report_student_detail SET detail_json=JSON_SET(detail_json,'$.schemaVersion',42) WHERE report_id=?",reportId);
        assertThrows(IllegalStateException.class, () -> detail("teacher","student-i",1));
        jdbc.update("DELETE FROM rhv_report_student_detail WHERE report_id=?",reportId);
        assertThrows(IllegalStateException.class, () -> detail("teacher","student-i",1));
        jdbc.update("INSERT INTO rhv_report_student_detail(report_id,revision,detail_json) VALUES (?,1,?)",reportId,stored.get("detail_json"));

        var operationsClose = Instant.parse("2026-11-03T17:00:00.000Z");
        var detailDeadline = operationsClose.plus(Duration.ofDays(30));
        moveClock(detailDeadline.minusMillis(1));
        assertEquals(original,detail("teacher","student-i",1));
        moveClock(detailDeadline);
        jdbc.update("DELETE FROM rhv_report_student_detail WHERE report_id=?",reportId);
        var summary = detail("teacher","student-i",1);
        var summaryDocument = object(summary.get("document"));
        assertEquals(original.get("target"),summary.get("target"));
        assertEquals(originalDocument.get("content"),summaryDocument.get("content"));
        assertNull(summaryDocument.get("timeline"));
        assertEquals("expired",summaryDocument.get("timelineStatus"));
        assertEquals(List.of(),object(summaryDocument.get("facts")).get("intervalRefs"));
        assertEquals(List.of(),object(object(summaryDocument.get("facts")).get("summary")).get("periodMetrics"));
        assertEquals("available",index("teacher",1L,null).get("status"));

        var reportDeadline = operationsClose.plus(Duration.ofDays(90));
        moveClock(reportDeadline.minusMillis(1));
        assertEquals(summary,detail("teacher","student-i",1));
        moveClock(reportDeadline);
        assertEquals("not_found",detail("teacher","student-i",1).get("status"));
        assertEquals("not_found",index("teacher",null,null).get("status"));
    }

    private void moveClock(Instant at) {
        clock.value = at;
        jdbc.update("UPDATE SPRING_SESSION SET EXPIRY_TIME=?",at.plus(Duration.ofHours(1)).toEpochMilli());
    }

}
