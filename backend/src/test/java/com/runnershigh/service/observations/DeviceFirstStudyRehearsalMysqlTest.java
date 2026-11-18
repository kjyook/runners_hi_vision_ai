package com.runnershigh.service.observations;

import com.runnershigh.service.reports.IntervalReportDevelopmentJob;
import com.runnershigh.service.shared.ServiceTime;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.devices.DevicePolicy;
import com.runnershigh.service.evidence.EvidenceBlobStore;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.sql.Timestamp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.aggregation.AggregationSupport.records;

/** Actual default App/A/FSA experiment. Synthetic camera and policy provenance are explicit. */
@Testcontainers
@EnabledIfEnvironmentVariable(named="RHV_DEVICE_FIRST_REHEARSAL",matches="1")
@ActiveProfiles("interval-report-development")
@Import(DeviceFirstStudyRehearsalMysqlTest.Clocks.class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.hikari.maximum-pool-size=5","server.servlet.session.timeout=14d","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=5",
    "rhv.devices.enrollment-ttl=14d","rhv.devices.connection-lease=1h","rhv.capture-streams.binding-ttl=1h","rhv.capture-clock.profile-validity=1h",
    "rhv.capture-clock.max-round-trip-ms=10000","rhv.capture-clock.max-commit-delay-ms=10000","rhv.capture-clock.max-uncertainty-ms=10000",
    "rhv.observation-intake.max-uncertainty-ms=20000","rhv.observation-intake.frame-timing-budget-ms=10",
    "rhv.capture-plan-policies.enabled=true","rhv.capture-plan-policies.max-json-bytes=4096","rhv.capture-plan-policies.max-concurrent-requests=8",
    "rhv.capture-plan-policies.request-timeout=5s","rhv.capture-plan-policies.max-policies=100","rhv.capture-plan-policies.max-requests=100",
    "rhv.capture-plan-events.enabled=true","rhv.capture-plan-events.max-records=200","rhv.capture-plan-events.max-report-rows=200",
    "rhv.study-intervals.enabled=true","rhv.study-intervals.max-json-bytes=1048576","rhv.study-intervals.max-concurrent-requests=8","rhv.study-intervals.request-timeout=5s",
    "rhv.study-intervals.max-intervals-per-day=500","rhv.study-intervals.max-revisions-per-interval=20","rhv.study-intervals.max-stored-bytes-per-day=8000000",
    "rhv.study-intervals.max-read-rows=500","rhv.study-intervals.max-read-bytes=8000000","rhv.study-intervals.max-recent-receipts-per-day=500",
    "rhv.interval-evidence.enabled=true","rhv.evidence.enabled=true","rhv.evidence.max-image-bytes=524288","rhv.evidence.max-concurrent-uploads=2",
    "rhv.evidence.request-timeout=5s","rhv.evidence.max-metadata-bytes=8192","rhv.evidence.max-concurrent-metadata-requests=4",
    "rhv.evidence.server-retention-policy-version=wi07-lab-seven-days-v1","rhv.evidence.request-ttl=1h",
    "rhv.interval-report-publication.enabled=true","rhv.interval-report-publication.poll-delay=1s"
})
class DeviceFirstStudyRehearsalMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
        .withCommand("--skip-log-bin").withDatabaseName("wi07_whole_flow").withUsername("test").withPassword("fixture-only")
        .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static final LocalDate DAY=LocalDate.now(ZoneOffset.UTC).plusDays(2);
    static final ZoneOffset KST=ZoneOffset.ofHours(9);
    static final Instant INITIAL=DAY.atTime(20,23).toInstant(KST),FIRST=DAY.atTime(22,0).toInstant(KST),SECOND=FIRST.plusSeconds(14400);
    static Path output(){return Path.of(Objects.requireNonNull(System.getenv("RHV_DEVICE_FIRST_REHEARSAL_OUTPUT"))).toAbsolutePath();}
    static Map<String,Object> input(){try{return object(json(Files.readString(output().resolve("fixture-input.json"))));}catch(Exception e){throw new IllegalStateException("missing_rehearsal_input",e);}}
    static boolean full(){return "full".equals(input().get("mode"));}
    static boolean continuation(){return "continuation".equals(input().get("mode"));}
    static boolean photoTail(){return "photo-tail".equals(input().get("mode"));}
    static Map<String,Object> registry(){
        var doc=StudyIntervalHttpMysqlTest.mutable(full()||photoTail()?IntervalEvidenceHttpMysqlTest.registry():StudyIntervalHttpMysqlTest.registry());
        var entry=records(doc.get("entries")).getFirst();var p=object(object(entry.get("schedule")).get("period"));
        p.put("serviceDate",DAY.toString());p.put("start",ServiceTime.format(DAY.atStartOfDay().toInstant(KST)));p.put("end",ServiceTime.format(FIRST));
        object(entry.get("schedule")).put("firstDataCutoff",ServiceTime.format(FIRST));object(entry.get("schedule")).put("supplementDataCutoff",ServiceTime.format(SECOND));
        return doc;
    }
    static Map<String,Object> jobs(){
        var entry=records(registry().get("entries")).getFirst();
        return map("schemaVersion",1,"version","wi07-lab-jobs-v1","limits",new IntervalReportSourceHttpMysqlTest().limits(),"entries",List.of(map(
            "jobId","wi07-whole-flow-job","validFrom",ServiceTime.format(INITIAL.minusSeconds(3600)),"validUntil",ServiceTime.format(SECOND.plusSeconds(3600)),
            "schedule",entry.get("schedule"),"aggregationPolicy",entry.get("aggregationPolicy"),"evidencePolicy",entry.get("evidencePolicy"),"sessionCatalogCompleteFrom",ServiceTime.format(INITIAL.minusSeconds(3600)))));
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p){
        p.add("spring.datasource.url",MYSQL::getJdbcUrl);p.add("spring.datasource.username",MYSQL::getUsername);p.add("spring.datasource.password",MYSQL::getPassword);
        p.add("rhv.study-intervals.policy-registry-json",()->encode(registry()));
        p.add("rhv.observation-intake.model-registry-json",()->encode(map("schemaVersion",1,"registryVersion","wi07-exact-research-a-v1","entries",List.of(map("model",input().get("model"),"compatibility","compatible")))));
        p.add("rhv.evidence.private-root",()->output().resolve("server-photos").toString());
        p.add("rhv.interval-report-publication.jobs-json",()->encode(jobs()));
        // Explicit lab values at the actual highest-precedence fixture boundary, never product defaults.
        p.add("rhv.devices.connection-lease",()->"1h");p.add("rhv.capture-streams.binding-ttl",()->"1h");p.add("rhv.capture-clock.profile-validity",()->"1h");p.add("rhv.devices.enrollment-ttl",()->"14d");
        p.add("rhv.capture-settings.registry-json",()->{
            var settings=StudyIntervalHttpMysqlTest.mutable(json(System.getProperty("rhv.capture-settings.registry-json")));
            var delivery=object(records(settings.get("facilities")).getFirst().get("delivery"));delivery.put("ackRetentionMs",604800000);delivery.put("maxAttempts",100);delivery.put("retryDelayMs",60000);return encode(settings);
        });
    }
    static final class RunningClock extends Clock {
        private volatile Instant anchor=INITIAL;private volatile long nano=System.nanoTime();
        public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}
        public synchronized Instant instant(){return anchor.plusNanos(System.nanoTime()-nano);}
        synchronized void advance(Instant at){if(at.isBefore(instant()))throw new IllegalArgumentException("clock_must_advance_after_stop");anchor=at;nano=System.nanoTime();}
    }
    @TestConfiguration(proxyBeanMethods=false) static class Clocks {@Bean @Primary RunningClock rehearsalClock(){return new RunningClock();}}
    @Autowired JdbcTemplate jdbc;@Autowired PasswordEncoder encoder;@Autowired RunningClock clock;
    @Autowired PlatformTransactionManager transactions;
    @Autowired CaptureStreamPolicy streamPolicy;@Autowired CaptureClockPolicy clockPolicy;@Autowired DevicePolicy devicePolicy;
    @Autowired @Qualifier("studentEvidenceBlobStore") EvidenceBlobStore blobs;
    @Autowired IntervalReportDevelopmentJob scheduledJob;
    @Value("${local.server.port}")int port;
    long rows(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    void write(String name,Object value)throws Exception{Path tmp=output().resolve(name+".tmp");Files.writeString(tmp,encode(value));Files.move(tmp,output().resolve(name),StandardCopyOption.ATOMIC_MOVE);}
    void awaitFile(Process process,String name,long seconds)throws Exception{
        long until=System.nanoTime()+Duration.ofSeconds(seconds).toNanos();boolean announced=false;
        while(process.isAlive()&&!Files.exists(output().resolve(name))&&System.nanoTime()<until){
            if(!announced&&Files.exists(output().resolve("native-picker-ready.json"))){System.out.println("WI07 NATIVE PICKER READY: "+output());announced=true;}
            // Native picker is an explicitly authorized manual root-CUA handoff; exclude that wait from the deadline.
            if(Files.exists(output().resolve("manual-waiting.json")))until=System.nanoTime()+Duration.ofSeconds(seconds).toNanos();
            TimeUnit.MILLISECONDS.sleep(100);
        }
        assertTrue(Files.exists(output().resolve(name)),"Expected "+name+"; inspect browser-process.log and browser-result.json");
    }
    Map<String,Object> publication(long revision)throws Exception{
        long until=System.nanoTime()+Duration.ofSeconds(45).toNanos();
        while(System.nanoTime()<until){
            long published=jdbc.queryForObject("SELECT COALESCE(MAX(latest_revision),0) FROM rhv_report_day WHERE facility_id='facility' AND service_date=?",Long.class,DAY.toString());
            long student=jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student WHERE facility_id='facility' AND service_date=? AND student_id='student' AND revision=?",Long.class,DAY.toString(),revision);
            if(published>=revision&&student==1)break;TimeUnit.MILLISECONDS.sleep(100);
        }
        var doc=object(json(jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE facility_id='facility' AND service_date=? AND student_id='student' AND revision=?",String.class,DAY.toString(),revision)));
        assertEquals(revision,((Number)object(doc.get("target")).get("revision")).longValue());return doc;
    }
    void storedWitness(Map<String,Object> wanted){
        var selected=jdbc.queryForList("SELECT * FROM rhv_study_interval_revision WHERE batch_id=?",wanted.get("batchId"));assertEquals(1,selected.size(),"a retry must retain exactly one immutable revision");var row=selected.getFirst();
        assertEquals(wanted.get("contentHash"),row.get("content_hash"));
        var body=StudyIntervalWire.batch(StudyIntervalPayload.unpack((byte[])row.get("packed_payload"),((Number)row.get("canonical_bytes")).intValue(),StudyIntervalWire.MAX_BYTES,(String)row.get("content_hash")));
        assertEquals(wanted.get("canonicalBatch"),com.runnershigh.service.aggregation.AggregationSupport.canonical(body));
        assertEquals(wanted.get("batchId"),body.get("batchId"));assertEquals(wanted.get("intervalId"),body.get("intervalId"));
        if(wanted.get("owner")!=null)assertEquals(object(wanted.get("owner")).get("accountId"),row.get("account_id"));
        if(wanted.get("originalReceipt")!=null)assertEquals(object(wanted.get("originalReceipt")).get("receivedAt"),ServiceTime.format(Instant.ofEpochMilli(((Number)row.get("received_at_ms")).longValue())));
    }
    void deleteOwnedExpiredPhotos()throws Exception{
        var selected=jdbc.queryForList("SELECT * FROM rhv_interval_evidence_selection WHERE state='succeeded' AND facility_id='facility' AND student_id='student' AND service_date=?",DAY.toString());
        assertEquals(3,selected.size());
        for(var asset:selected){var binding=map("facilityId",asset.get("facility_id"),"studentId",asset.get("student_id"),"deviceId",asset.get("device_id"),"captureId",asset.get("capture_id"),"evidenceId",asset.get("evidence_id"),"contentHash",asset.get("content_hash"));var receipt=blobs.inspect(binding);assertNotNull(receipt);assertTrue(blobs.deleteExpired(receipt));assertEquals("deleted",blobs.inspect(binding).state());assertFalse(Files.exists(output().resolve("server-photos").resolve(receipt.storageKey()).resolve("image.bin")));}
    }
    @Test void defaultAppUsesActualAAndNativeSelectedFolderThenRetainsOriginalOwnershipAcrossRecovery()throws Exception{
        assertNotNull(scheduledJob); // Genuine profile bean; no direct runDue masquerading as scheduling.
        assertEquals(Duration.ofHours(1),streamPolicy.bindingTtl());assertEquals(Duration.ofHours(1),clockPolicy.profileValidity());assertEquals(Duration.ofHours(1),devicePolicy.connectionLease());
        write("wired-policy.json",map("streamTtlMs",streamPolicy.bindingTtl().toMillis(),"profileTtlMs",clockPolicy.profileValidity().toMillis(),"connectionLeaseMs",devicePolicy.connectionLease().toMillis(),"enrollmentTtlMs",devicePolicy.enrollmentTtl().toMillis(),"serverNow",ServiceTime.format(clock.instant()),"wallNow",ServiceTime.format(Instant.now())));
        var helper=new CaptureClockHttpIntegrationTest();helper.jdbc=jdbc;helper.encoder=encoder;helper.port=port;helper.seed();
        jdbc.update("INSERT INTO rhv_teacher_assignment VALUES('wi07-assignment','teacher','facility','student',?,NULL)",Timestamp.from(INITIAL.minusSeconds(60)));
        new TransactionTemplate(transactions).executeWithoutResult(tx->new MysqlRosterHistoryRepository(jdbc).beforeMutation(1,INITIAL.minusSeconds(60)));
        var fixture=new LinkedHashMap<>(input());fixture.putAll(map("day",DAY.toString(),"serverNow",clock.instant().toEpochMilli(),"wallOffsetMs",clock.instant().toEpochMilli()-System.currentTimeMillis(),"initial",INITIAL.toString(),"firstCutoff",ServiceTime.format(FIRST),"secondCutoff",ServiceTime.format(SECOND),"labTtlMs",3600000,"registry",registry()));
        write("fixture.json",fixture);
        var repo=Path.of("..").toAbsolutePath().normalize();
        var builder=new ProcessBuilder(Objects.requireNonNull(System.getenv("RHV_CHROME_NODE")),repo.resolve("backend/src/test/browser/device-first-study-rehearsal-chrome.mjs").toString(),repo.resolve("frontend").toString(),Integer.toString(port),output().toString());
        builder.environment().put("RHV_BROWSER_FIXTURE_PASSWORD",CaptureClockHttpIntegrationTest.PASSWORD);
        builder.redirectErrorStream(true).redirectOutput(output().resolve("browser-process.log").toFile());
        Process child=builder.start();
        try{
            awaitFile(child,"capture-stopped.json",full()?3600:photoTail()?900:600);
            assertEquals(0,rows("rhv_capture"));assertEquals(0,rows("rhv_observation"));
            if(!full())assertTrue(rows("rhv_study_interval_revision")>0,"smoke must actually commit the default App summary");
            assertTrue(rows("rhv_capture_plan_event")>0,"App must obtain genuine online verified START");
            write("server-after-stop.json",map("intervalRevisions",rows("rhv_study_interval_revision"),"rawCaptures",rows("rhv_capture"),"rawAnalyses",rows("rhv_observation"),"planEvents",jdbc.queryForList("SELECT submission_json,receipt_json FROM rhv_capture_plan_event")));
            if(full()||continuation()){
                var stopped=object(json(Files.readString(output().resolve("capture-stopped.json"))));if(full())storedWitness(object(stopped.get("quarterWitness")));
                for(var warmup:records(stopped.get("warmupFrozen")))storedWitness(warmup);
                var frozen=records(stopped.get("frozenCore"));assertFalse(frozen.isEmpty());var late=frozen.stream().filter(v->v.get("originalReceipt")==null).toList();assertFalse(late.isEmpty());
                if(continuation()){assertEquals(frozen.size(),late.size());assertTrue(frozen.stream().allMatch(v->v.get("originalRecentReceipt")==null));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_interval_revision WHERE student_id='student'",Integer.class));}
                for(var pending:late)assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_interval_revision WHERE batch_id=?",Integer.class,pending.get("batchId")),"first-late must truly never have arrived before22");
                clock.advance(FIRST.plusMillis(1000));var first=publication(1);String original=jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='student' AND revision=1",String.class);
                String unchangedOther=jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='other' AND revision=1",String.class);
                write("first-published.json",map("serverNow",clock.instant().toEpochMilli(),"report",first));awaitFile(child,"first-confirmed.json",120);
                String confirmation=encode(jdbc.queryForList("SELECT * FROM rhv_report_confirmation"));assertEquals(1,rows("rhv_report_confirmation"));
                clock.advance(SECOND.minusSeconds(60));write("reconnect.json",map("serverNow",clock.instant().toEpochMilli()));awaitFile(child,"recovered.json",180);
                for(var row:frozen)storedWitness(row);
                long profileUntil=Instant.parse((String)object(stopped.get("captureProfile")).get("validUntil")).toEpochMilli();
                for(var pending:late){long received=jdbc.queryForObject("SELECT received_at_ms FROM rhv_study_interval_revision WHERE batch_id=?",Long.class,pending.get("batchId"));assertTrue(received>FIRST.toEpochMilli()&&received<SECOND.toEpochMilli()&&received>profileUntil);}
                clock.advance(SECOND.plusMillis(1000));
                var second=publication(2);assertNotEquals(encode(first.get("facts")),encode(second.get("facts")));assertNotEquals(first.get("sourceManifest"),second.get("sourceManifest"));
                var manifest=records(object(second.get("sourceManifest")).get("selected"));for(var pending:late)if(frozen.stream().noneMatch(next->Objects.equals(next.get("intervalId"),pending.get("intervalId"))&&((Number)next.get("revision")).longValue()>((Number)pending.get("revision")).longValue()))assertTrue(manifest.stream().anyMatch(s->Objects.equals(s.get("batchId"),pending.get("batchId"))&&Objects.equals(s.get("contentHash"),pending.get("contentHash"))),"changed02 requires that newly received partial");
                assertEquals(1,jdbc.queryForObject("SELECT MAX(revision) FROM rhv_report_student WHERE student_id='other'",Integer.class));assertEquals(unchangedOther,jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='other' AND revision=1",String.class));
                write("second-published.json",map("serverNow",clock.instant().toEpochMilli(),"report",second));awaitFile(child,"second-checked.json",120);
                assertEquals(original,jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='student' AND revision=1",String.class));
                assertEquals(confirmation,encode(jdbc.queryForList("SELECT * FROM rhv_report_confirmation")));
                assertEquals(continuation()?0:3,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded' AND facility_id='facility' AND student_id='student' AND service_date=?",Integer.class,DAY.toString()),"continuation must not claim the separately verified three-photo capture");
                var expiryRows=records(stopped.get("expiryFrozen"));assertFalse(expiryRows.isEmpty());
                long deliveryExpiry=expiryRows.stream().mapToLong(row->((Number)row.get("deliveryExpiresAt")).longValue()).max().orElseThrow();
                clock.advance(Instant.ofEpochMilli(deliveryExpiry+1));write("outbox-expiry.json",map("serverNow",clock.instant().toEpochMilli()));awaitFile(child,"outbox-expiry-checked.json",180);
                for(var row:expiryRows)assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_interval_revision WHERE batch_id=?",Integer.class,row.get("batchId")),"never-ACKed expired source must not become a server contribution");
                for(var row:frozen)storedWitness(row);
                long localExpiry=((Number)stopped.get("lastLocalExpiry")).longValue();
                long serverExpiry=continuation()?0:jdbc.queryForObject("SELECT MAX(expires_at_ms) FROM rhv_evidence_asset",Long.class);
                clock.advance(Instant.ofEpochMilli(Math.max(localExpiry,serverExpiry)+1));write("expiry.json",map("serverNow",clock.instant().toEpochMilli()));
                awaitFile(child,"expiry-checked.json",180);
                if(full())deleteOwnedExpiredPhotos();
                assertEquals(original,jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='student' AND revision=1",String.class));
                assertEquals(continuation()?0:3,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded' AND facility_id='facility' AND student_id='student' AND service_date=?",Integer.class,DAY.toString()));
                assertEquals(confirmation,encode(jdbc.queryForList("SELECT * FROM rhv_report_confirmation")));
                write(continuation()?"continuation-server-result.json":"full-server-result.json",map("continuationOnly",continuation(),"physicalDeletionMode",continuation()?"no server photos in short continuation; verified separately":"direct existing TTL-aware EvidenceBlobStore.deleteExpired on only three owned assets; not a scheduled GC worker run","originalReportUnchanged",true,"confirmationUnchanged",true,"successfulQuotaNotRefunded",full(),"compactRevisions",rows("rhv_study_interval_revision"),"serverAssets",jdbc.queryForList("SELECT asset_id,expires_at_ms FROM rhv_evidence_asset")));
            }else if(photoTail()){
                var stopped=object(json(Files.readString(output().resolve("capture-stopped.json"))));for(var source:records(stopped.get("frozen")))storedWitness(source);
                assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded' AND facility_id='facility' AND student_id='student' AND service_date=?",Integer.class,DAY.toString()));
                assertEquals(3,jdbc.queryForObject("SELECT COUNT(DISTINCT content_hash) FROM rhv_interval_evidence_selection WHERE state='succeeded' AND facility_id='facility' AND student_id='student' AND service_date=?",Integer.class,DAY.toString()));
                clock.advance(FIRST.plusMillis(1000));var first=publication(1);String original=jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='student' AND revision=1",String.class);
                write("photo-tail-published.json",map("serverNow",clock.instant().toEpochMilli(),"report",first));awaitFile(child,"photo-tail-checked.json",180);
                assertEquals(1,rows("rhv_report_confirmation"));String confirmation=encode(jdbc.queryForList("SELECT * FROM rhv_report_confirmation"));assertEquals(original,jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='student' AND revision=1",String.class));
                long localExpiry=((Number)stopped.get("lastLocalExpiry")).longValue(),serverExpiry=jdbc.queryForObject("SELECT MAX(expires_at_ms) FROM rhv_evidence_asset",Long.class);
                clock.advance(Instant.ofEpochMilli(Math.max(localExpiry,serverExpiry)+1));write("expiry.json",map("serverNow",clock.instant().toEpochMilli()));awaitFile(child,"expiry-checked.json",180);deleteOwnedExpiredPhotos();
                assertEquals(original,jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id='student' AND revision=1",String.class));assertEquals(confirmation,encode(jdbc.queryForList("SELECT * FROM rhv_report_confirmation")));assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded' AND facility_id='facility' AND student_id='student' AND service_date=?",Integer.class,DAY.toString()));
                write("photo-tail-server-result.json",map("scopedOnly",true,"notFullQuarterOrChanged02",true,"threeActualAssets",true,"originalReportUnchanged",true,"confirmationUnchanged",true,"successfulQuotaNotRefunded",true,"physicalDeletionMode","direct existing TTL-aware method on only three owned assets; not scheduled GC worker"));
            }
            assertTrue(child.waitFor(60,TimeUnit.SECONDS),"browser did not finish/clean up");assertEquals(0,child.exitValue(),"See browser result/process log");
            assertEquals("pass",object(json(Files.readString(output().resolve("browser-result.json")))).get("status"));
        }finally{if(child.isAlive()){child.destroy();if(!child.waitFor(10,TimeUnit.SECONDS))child.destroyForcibly().waitFor(10,TimeUnit.SECONDS);}}
    }
}
