package com.runnershigh.service.reports;

import com.runnershigh.service.retention.StudyRetentionPolicy;
import com.zaxxer.hikari.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.ReportLedgerTest.*;

/** Real MySQL V44 regression for the retired photo-selection publisher and archived report format. */
@Testcontainers
class ReportPublicationMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("report_publication").withUsername("test").withPassword("test");
    static HikariDataSource data;static JdbcTemplate jdbc;static DataSourceTransactionManager manager;static TransactionTemplate interactive;
    Sample sample;String facility,date,at;AtomicReference<ReportJobRegistry> registry;ReportJobTransactions jobs;MysqlReportPublicationRepository repository;
    @BeforeAll static void setup(){var config=new HikariConfig();config.setJdbcUrl(MYSQL.getJdbcUrl());config.setUsername(MYSQL.getUsername());config.setPassword(MYSQL.getPassword());config.setMaximumPoolSize(4);data=new HikariDataSource(config);jdbc=new JdbcTemplate(data);manager=new DataSourceTransactionManager(data);interactive=new TransactionTemplate(manager);interactive.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);Flyway.configure().dataSource(data).target("44").load().migrate();}
    @AfterAll static void close(){if(data!=null)data.close();}
    @BeforeEach void reset()throws Exception{for(String table:List.of("rhv_report_evidence_intent","rhv_report_evidence_selection","rhv_report_slot","rhv_report_student_detail","rhv_report_student","rhv_report_bundle","rhv_report_day"))jdbc.update("DELETE FROM "+table);sample=sample();var p=ReportLedger.period(sample.bundle());facility=(String)p.get("facilityId");date=(String)p.get("serviceDate");at=(String)object(sample.bundle().get("facility")).get("publishedAt");jdbc.update("INSERT INTO rhv_facility(facility_id,display_name,status) VALUES (?,'synthetic report facility','active') ON DUPLICATE KEY UPDATE status='active'",facility);registry=new AtomicReference<>(new ReportJobRegistry("job-test-v1",List.of(map("jobId","report-job","facilityId",facility,"serviceDate",date,"policyHash",object(sample.bundle().get("metadata")).get("policyHash"),"validFrom",iso(ms(at)-3600000),"validUntil",iso(ms(at)+86400000)))));jobs=new ReportJobTransactions(jdbc,manager,Clock.fixed(Instant.parse(at),ZoneOffset.UTC),registry::get);repository=new MysqlReportPublicationRepository(jdbc,jobs);}
    void publish(ReportPublicationRepository.Transaction tx){tx.putBundle(sample.bundle(),sample.intents());tx.putEvidenceSelection(sample.selection());tx.putSlot(sample.slot());}
    void publish(){repository.transaction(facility,date,tx->{publish(tx);return null;});}
    @Test void realMigrationReloadAndImmutableUnit(){publish();repository=new MysqlReportPublicationRepository(jdbc,jobs);assertEquals(copy(sample.bundle()),repository.getLatest(facility,date));assertEquals(sample.intents().size(),repository.listPendingEvidence(facility,date).size());assertThrows(RuntimeException.class,this::publish);assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle",Long.class));assertEquals((long)records(sample.bundle().get("reports")).size(),jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student",Long.class));}
    @Test void exceptionAndJobRevocationRollBackEveryPublicationRow(){assertThrows(IllegalStateException.class,()->repository.transaction(facility,date,tx->{publish(tx);throw new IllegalStateException("synthetic_failure");}));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle",Long.class));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_evidence_intent",Long.class));assertThrows(IllegalStateException.class,()->repository.transaction(facility,date,tx->{publish(tx);registry.set(new ReportJobRegistry("revoked",List.of()));return null;}));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student",Long.class));}
    @Test void genuineSelectionIsScopedToPublishedCaptureAndCurrentInteractiveGrant(){publish();var intent=sample.intents().getFirst();var binding=ReportLedger.binding(intent);var use=map("purpose","teacher_evidence","targetRef",map("kind","report","reportId",intent.get("reportId"),"revision",intent.get("reportRevision")));interactive.execute(status->{var context=ReportRepositoryTest.context(jdbc,at,"evidence.read",facility,(String)intent.get("studentId"));assertTrue(repository.selected(context,binding,use));assertFalse(repository.selected(context,edit(binding,"captureId","other"),use));assertThrows(IllegalStateException.class,()->repository.selected(ReportRepositoryTest.context(jdbc,at,"evidence.read",facility,"other"),binding,use));return null;});}
    @Test void indexedBindingTamperingAndEscapedTransactionFailClosed(){publish();jdbc.update("UPDATE rhv_report_evidence_intent SET capture_id='wrong' WHERE intent_id=?",sample.intents().getFirst().get("intentId"));assertThrows(IllegalStateException.class,()->repository.listPendingEvidence(facility,date));ReportPublicationRepository.Transaction[] escaped=new ReportPublicationRepository.Transaction[1];repository.transaction(facility,date,tx->{escaped[0]=tx;return null;});assertThrows(IllegalStateException.class,escaped[0]::getLatest);}
    @Test void concurrentSlotCreationSerializesOnePublishedRevision()throws Exception{var executor=Executors.newFixedThreadPool(2);try{var tasks=new ArrayList<Future<String>>();for(int i=0;i<2;i++)tasks.add(executor.submit(()->repository.transaction(facility,date,tx->{if(tx.getSlot("first_22")!=null)return "duplicate";publish(tx);return "published";})));var result=new ArrayList<String>();for(var task:tasks)result.add(task.get(20,TimeUnit.SECONDS));assertEquals(1,result.stream().filter("published"::equals).count());assertEquals(1,result.stream().filter("duplicate"::equals).count());assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_slot",Long.class));}finally{executor.shutdownNow();}}

    @Test void legacyBackfillPreservesReportIdentityAndRemovesBothInlineTimelines() {
        var original = addTimeline();
        publish();
        var storage = new LegacyReportDetailStorage(jdbc);
        var report = records(original.get("reports")).getFirst();
        var originalTimeline = report.get("timeline");
        var studentId = (String)object(report.get("facts")).get("studentId");
        var reportId = (String)report.get("reportId");
        long version = countValue(report.get("revision"));
        var detailExpiry = LocalDate.parse(date).plusDays(31).atTime(2,0)
                .atZone(ZoneId.of("Asia/Seoul")).toInstant();
        var reportExpiry = LocalDate.parse(date).plusDays(91).atTime(2,0)
                .atZone(ZoneId.of("Asia/Seoul")).toInstant();
        var retained = new MysqlReportPublicationRepository(jdbc,jobs,new StudyRetentionPolicy(true));

        assertEquals(original,readStudent(retained,studentId,reportId,version,detailExpiry.minusMillis(1)));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student_detail",Long.class));
        var beforeBackfill = readStudent(retained,studentId,reportId,version,detailExpiry);
        assertEquals(map("schemaVersion",1,"status","expired"),records(beforeBackfill.get("reports")).getFirst().get("timeline"));
        int firstBackfill = Objects.requireNonNull(interactive.execute(status -> storage.splitExisting(10)));
        int repeatedBackfill = Objects.requireNonNull(interactive.execute(status -> storage.splitExisting(10)));
        assertEquals(1,firstBackfill);
        assertEquals(0,repeatedBackfill);
        assertEquals(original,retained.getLatest(facility,date));
        assertEquals(original,readStudent(retained,studentId,reportId,version,detailExpiry.minusMillis(1)));

        var physicalBundle = object(json(jdbc.queryForObject("SELECT record_json FROM rhv_report_bundle",String.class)));
        var physicalStudent = object(json(jdbc.queryForObject("""
                SELECT record_json FROM rhv_report_student WHERE report_id=? AND revision=?
                """,String.class,reportId,version)));
        assertFalse(records(physicalBundle.get("reports")).getFirst().containsKey("timeline"));
        assertFalse(physicalStudent.containsKey("timeline"));
        assertEquals(physicalStudent,records(physicalBundle.get("reports")).getFirst());
        assertTrue(records(object(object(physicalStudent.get("content")).get("supportingFacts")).get("periodMetrics")).isEmpty());
        var sidecar = object(json(jdbc.queryForObject("""
                SELECT detail_json FROM rhv_report_student_detail WHERE report_id=? AND revision=?
                """,String.class,reportId,version)));
        assertEquals(originalTimeline,copy(sidecar.get("timeline")));

        jdbc.update("DELETE FROM rhv_report_student_detail");
        assertEquals(beforeBackfill,readStudent(retained,studentId,reportId,version,reportExpiry.minusMillis(1)));
        assertNull(readStudent(retained,studentId,reportId,version,reportExpiry));
    }

    @Test void newLegacyWritesVerifyIndependentDetailAndPreserveOriginalReport() {
        var original = addTimeline();
        repository = new MysqlReportPublicationRepository(jdbc,jobs,new StudyRetentionPolicy(true));
        publish();
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_bundle WHERE summary_hash IS NOT NULL",Long.class));
        assertEquals(original,repository.getLatest(facility,date));
        var report = records(original.get("reports")).getFirst();
        jdbc.update("""
                UPDATE rhv_report_student_detail SET detail_json='{}' WHERE report_id=? AND revision=?
                """,report.get("reportId"),report.get("revision"));
        assertThrows(IllegalStateException.class,() -> repository.getLatest(facility,date));
    }

    private Map<String,Object> addTimeline() {
        var documents = new ArrayList<>(records(sample.bundle().get("reports")));
        var first = documents.getFirst();
        var period = object(object(first.get("facts")).get("period"));
        var timeline = map("schemaVersion",1,"status","available","sessionStatus","recorded","entries",List.of(
                map("kind","study_start","at",period.get("start"),"sessionId","legacy-test-session",
                        "eventId","legacy-test-start","eventRevision",1)));
        documents.set(0,edit(first,"timeline",timeline));
        var bundle = ReportRecords.bundle(edit(sample.bundle(),"reports",documents));
        sample = new Sample(bundle,sample.intents(),sample.selection(),sample.slot());
        return bundle;
    }

    private Map<String,Object> readStudent(MysqlReportPublicationRepository source,String studentId,String reportId,
            long version,Instant now) {
        return interactive.execute(status -> source.readStudentRevision(
                ReportRepositoryTest.context(jdbc,iso(now.toEpochMilli()),"report.read",facility,studentId),
                facility,date,studentId,reportId,version));
    }
}
