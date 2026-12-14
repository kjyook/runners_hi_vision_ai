package com.runnershigh.service.observations;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.evidence.EvidenceBlobStore;
import com.runnershigh.service.evidence.EvidencePolicy;
import com.runnershigh.service.evidence.EvidenceWire;
import com.runnershigh.service.evidence.SessionEvidenceService;
import com.runnershigh.service.reports.MysqlReportPublicationRepository;
import com.runnershigh.service.reports.ReportEvidenceCalls;
import com.runnershigh.service.reports.ReportJobRegistry;
import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.reports.ReportPublicationEngine;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpServletRequest;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@Import(StudentEvidenceHttpIntegrationTest.SelectionFixture.class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.flyway.target=44",
    "server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false","rhv.evidence.enabled=true",
    "server.servlet.session.timeout=8d",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=2",
    "rhv.evidence.max-image-bytes=4096","rhv.evidence.max-concurrent-uploads=2","rhv.evidence.request-timeout=5s",
    "rhv.evidence.max-metadata-bytes=4096","rhv.evidence.max-concurrent-metadata-requests=2",
    "rhv.evidence.server-retention-policy-version=server-test-v1","rhv.evidence.request-ttl=1h"
})
class StudentEvidenceHttpIntegrationTest {
    private static final AtomicReference<Duration> CLOCK_OFFSET=new AtomicReference<>(Duration.ZERO);
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("student_evidence_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    @TempDir static Path temp;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username",MYSQL::getUsername);
        properties.add("spring.datasource.password",MYSQL::getPassword);
        properties.add("rhv.evidence.private-root",()->{
            try{return temp.toRealPath().resolve("private-evidence").toString();}
            catch(IOException unavailable){throw new UncheckedIOException(unavailable);}
        });
    }

    @TestConfiguration(proxyBeanMethods=false)
    static class SelectionFixture {
        @Bean @Primary Clock evidenceTestClock(){
            return new Clock(){
                @Override public ZoneId getZone(){return ZoneOffset.UTC;}
                @Override public Clock withZone(ZoneId zone){return Clock.offset(Clock.system(zone),CLOCK_OFFSET.get());}
                @Override public Instant instant(){return Instant.now().plus(CLOCK_OFFSET.get());}
            };
        }
        @Bean RequestFixture requestFixture(SessionEvidenceService service,EvidenceBlobStore blobs) {
            return new RequestFixture(service,blobs);
        }
    }

    // Registers a selected request without waiting for the WI-06 publication job.
    @RestController
    @TestComponent
    static class RequestFixture {
        private final SessionEvidenceService service;
        private final EvidenceBlobStore blobs;
        RequestFixture(SessionEvidenceService service,EvidenceBlobStore blobs){this.service=service;this.blobs=blobs;}
        @PostMapping("/api/test-fixture/evidence-selection")
        public Map<String,Object> select(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
                @RequestBody Map<String,Object> command) {
            var policy=new EvidencePolicy("retention-test-v1","server-test-v1",EvidenceBlobStore.SEVEN_DAYS_MS,
                    Duration.ofHours(1).toMillis(),4096,List.of("image/jpeg"));
            var usage=map("purpose","teacher_evidence","targetRef",map("kind","report","reportId",command.get("reportId"),"revision",1L));
            return service.createForTeacher(actor,request.getSession(false),
                    map("requestKey","fixture-key","binding",command.get("binding"),"usage",usage),policy,blobs,()->UUID.randomUUID().toString());
        }
    }

    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired EvidenceBlobStore blobs;
    @Autowired PlatformTransactionManager transactions;
    private CaptureClockHttpIntegrationTest fixture;

    @BeforeEach void seed(){
        fixture=new CaptureClockHttpIntegrationTest();
        fixture.jdbc=jdbc;fixture.encoder=encoder;fixture.port=port;fixture.seed();
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment','teacher','facility','student',?,NULL)",
                Timestamp.from(Instant.now().minusSeconds(30)));
    }

    @Test void selectedPhotoIsStoredThroughCookieCsrfAndMySqlAndReceiptRecoversWithoutReupload() throws Exception {
        var run=fixture.clock();
        var student=run.active();
        var committed=fixture.post(student.client(),CaptureClockHttpIntegrationTest.COMMIT,fixture.commitRequest(run,"evidence-clock"));
        assertEquals(200,committed.statusCode(),committed.body());
        var measurement=object(fixture.body(committed).get("measurement"));
        long uncertainty=countValue(measurement.get("uncertaintyMs"))+25;
        var teacher=fixture.login("teacher");
        var image=new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(1,1,BufferedImage.TYPE_INT_RGB),"jpeg",image));
        byte[] original=image.toByteArray();
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
        var scope=map("facilityId","facility","studentId","student","deviceId",student.device());
        var binding=map("facilityId","facility","studentId","student","deviceId",student.device(),
                "captureId","capture","evidenceId","evidence","contentHash",hash);
        var captureFixture=new ObservationIntakeHttpIntegrationTest();
        var capture=new LinkedHashMap<>(captureFixture.capture(student,"capture"));
        capture.put("imageRef",map("evidenceId","evidence","contentHash",hash));
        capture.put("captureStreamId",run.stream());
        capture.put("clockSyncId",measurement.get("clockSyncId"));
        capture.put("clockUncertaintyMs",uncertainty);
        // Keep both sides of the capture uncertainty interval inside the issued stream.
        Thread.sleep(uncertainty+20);
        var at=Instant.now();
        String capturedAt=ServiceTime.format(at);
        capture.put("capturedAt",capturedAt);
        Thread.sleep(uncertainty+20);
        var received=fixture.post(student.client(),"/api/observations/captures",capture);
        assertEquals(201,received.statusCode(),received.body());
        assertEquals("matched",object(fixture.body(received).get("record")).get("associationStatus"),received.body());
        var ref=new LinkedHashMap<>(binding);
        ref.putAll(map("schemaVersion",1L,"capturedAt",ServiceTime.format(at),"captureTimeTrust","unverified",
                "retentionAnchor",map("basis","device_storage","reason","unverified_capture_time","startedAt",ServiceTime.format(at)),
                "mimeType","image/jpeg","byteSize",original.length,"localState","stored","lastConfirmedAt",ServiceTime.format(at),
                "localExpiresAt",ServiceTime.format(at.plus(Duration.ofDays(7))),"retentionPolicyVersion","retention-test-v1"));
        var registered=fixture.post(student.client(),"/api/evidence/local",ref);
        assertEquals(200,registered.statusCode(),registered.body());
        var empty=fixture.post(student.client(),"/api/evidence/requests",scope);
        assertEquals(List.of(),fixture.body(empty).get("value"));

        for(String facility:List.of("facility","unconfigured")){
            var foreign=map("facilityId",facility,"studentId","other","deviceId",student.device());
            var foreignRef=new LinkedHashMap<>(ref);foreignRef.putAll(foreign);
            var foreignReceipt=new LinkedHashMap<>(foreign);foreignReceipt.put("requestId","foreign-request");
            assertEquals(403,fixture.post(student.client(),"/api/evidence/local",foreignRef).statusCode());
            assertEquals(403,fixture.post(student.client(),"/api/evidence/requests",foreign).statusCode());
            assertEquals(403,fixture.post(student.client(),"/api/evidence/receipt",foreignReceipt).statusCode());
            assertEquals(403,binary(student,"foreign-request",original,fixture.csrf(student.client()),facility,"other",student.device()).statusCode());
        }

        var unselected=fixture.post(teacher,"/api/test-fixture/evidence-selection",map("reportId","unselected","binding",binding));
        assertEquals("evidence_not_selected",fixture.body(unselected).get("reason"),unselected.body());
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_request",Long.class));

        var intent=publishSelection(binding,original.length);
        String teacherReadPath=teacherReadPath(intent);
        String differentHash="a".repeat(64);
        var exactReport=getEvidence(teacher.http(),teacherReportPath(intent));
        assertEquals(200,exactReport.statusCode());
        var document=rows(object(object(json(exactReport.body())).get("report")).get("reports")).getFirst();
        assertEquals(Set.of(hash,differentHash),new HashSet<>(rows(document.get("evidenceRefs")).stream()
                .filter(refEntry->"evidence".equals(refEntry.get("evidenceId"))).map(refEntry->refEntry.get("contentHash")).toList()));
        assertReadError(getEvidence(teacher.http(),teacherReadPath.replace(hash,differentHash)),404,"not_found");
        assertReadError(getEvidence(teacher.http(),teacherReadPath.replace(hash,"wrong-hash")),400,"invalid_request");
        assertReadError(getEvidence(teacher.http(),teacherReadPath),404,"not_found");
        var chosen=fixture.post(teacher,"/api/test-fixture/evidence-selection",map("reportId",intent.get("reportId"),"binding",binding));
        var chosenBody=fixture.body(chosen);
        assertEquals("ok",chosenBody.get("status"),chosen.body());
        String id=(String)EvidenceWire.request(chosenBody.get("value")).get("requestId");
        var poll=fixture.post(student.client(),"/api/evidence/requests",scope);
        assertEquals(200,poll.statusCode(),poll.body());
        assertEquals("private, no-store",poll.headers().firstValue("Cache-Control").orElseThrow());
        var selected=(List<?>)fixture.body(poll).get("value");
        assertEquals(1,selected.size());
        assertEquals(id,EvidenceWire.request(selected.getFirst()).get("requestId"));
        var receipt=map("facilityId","facility","studentId","student","deviceId",student.device(),"requestId",id);
        assertEquals(409,fixture.post(student.client(),"/api/evidence/receipt",receipt).statusCode());

        ref.put("localState","missing");
        String missingAt=ServiceTime.format(Instant.now());
        ref.put("lastConfirmedAt",missingAt);
        assertEquals(200,fixture.post(student.client(),"/api/evidence/local",ref).statusCode());
        assertEquals(410,binary(student,id,original,fixture.csrf(student.client()),student.device()).statusCode());
        assertEquals(List.of(),fixture.body(fixture.post(student.client(),"/api/evidence/requests",scope)).get("value"));
        ref.put("localState","stored");
        ref.put("lastConfirmedAt",ServiceTime.format(Instant.now()));
        assertEquals(200,fixture.post(student.client(),"/api/evidence/local",ref).statusCode());
        assertEquals(1,((List<?>)fixture.body(fixture.post(student.client(),"/api/evidence/requests",scope)).get("value")).size());

        assertEquals(403,binary(student,id,original,null,student.device()).statusCode());
        String csrf=fixture.csrf(student.client());
        assertEquals(403,binary(student,id,original,csrf,"wrong-device").statusCode());
        assertEquals(400,binary(student,id,Arrays.copyOf(original,original.length-1),csrf,student.device()).statusCode());
        byte[] corrupt=original.clone();corrupt[corrupt.length-1]^=1;
        assertEquals(400,binary(student,id,corrupt,csrf,student.device()).statusCode());
        assertNull(blobs.inspect(binding));

        var uploaded=binary(student,id,original,csrf,student.device());
        assertEquals(200,uploaded.statusCode(),uploaded.body());
        var ack=EvidenceWire.ack(fixture.body(uploaded).get("value"));
        assertEquals(id,ack.get("requestId"));
        assertEquals(hash,ack.get("contentHash"));
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_asset",Long.class));
        assertEquals(409,binary(student,id,original,csrf,student.device()).statusCode());
        var recovered=fixture.post(student.client(),"/api/evidence/receipt",receipt);
        assertEquals(200,recovered.statusCode(),recovered.body());
        assertEquals(ack,EvidenceWire.ack(fixture.body(recovered).get("value")));
        assertEquals(List.of(),fixture.body(fixture.post(student.client(),"/api/evidence/requests",scope)).get("value"));
        assertArrayEquals(original,readStored(binding));
        assertTrue(Files.isDirectory(temp.resolve("private-evidence")));

        assertTeacherRead(teacher,student.client(),intent,binding,original);

        var revoke=fixture.post(student.client(),"/api/student-devices/"+student.device()+"/revoke",
                map("facilityId","facility","studentId","student","requestId","revoke","expectedRegistrationRevision",1L));
        assertEquals(200,revoke.statusCode(),revoke.body());
        assertEquals(403,fixture.post(student.client(),"/api/evidence/receipt",receipt).statusCode());
        assertEquals(403,binary(student,id,original,fixture.csrf(student.client()),student.device()).statusCode());
    }

    private void assertTeacherRead(CaptureClockHttpIntegrationTest.Client teacher,
            CaptureClockHttpIntegrationTest.Client student,Map<String,Object> intent,Map<String,Object> binding,
            byte[] original) throws Exception {
        String path=teacherReadPath(intent);
        var success=getEvidence(teacher.http(),path,"Sec-Fetch-Site","same-origin");
        assertEquals(200,success.statusCode(),()->new String(success.body(),java.nio.charset.StandardCharsets.UTF_8));
        assertArrayEquals(original,success.body());
        assertEquals("image/jpeg",success.headers().firstValue("Content-Type").orElseThrow());
        assertEquals(original.length,success.headers().firstValueAsLong("Content-Length").orElseThrow());
        assertPrivateResponse(success);
        assertTrue(success.headers().firstValue("Location").isEmpty());
        assertTrue(success.headers().firstValue("ETag").isEmpty());
        assertTrue(success.headers().firstValue("Access-Control-Allow-Origin").isEmpty());

        var guest=getEvidence(HttpClient.newHttpClient(),path);
        assertEquals(401,guest.statusCode());
        assertEquals("unauthenticated",object(json(guest.body())).get("code"));
        assertTrue(guest.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        assertReadError(getEvidence(student.http(),path,"X-RHV-Authorized","true"),403,"forbidden");
        assertReadError(getEvidence(teacher.http(),path,"Sec-Fetch-Site","cross-site"),403,"forbidden");
        assertReadError(getEvidence(teacher.http(),path+"?contentHash="+binding.get("contentHash")
                +"&path=%2Ftmp%2Fimage&authorized=true"),400,"invalid_request");
        assertReadError(getEvidence(teacher.http(),path.replace("/revisions/1/","/revisions/0/")),400,"invalid_request");
        assertReadError(getEvidence(teacher.http(),path.replace("/revisions/1/","/revisions/9007199254740992/")),400,"invalid_request");
        assertReadError(getEvidence(teacher.http(),path.replace("/revisions/1/","/revisions/2/")),404,"not_found");
        assertReadError(getEvidence(teacher.http(),path.replace("/"+intent.get("serviceDate")+"/","/2026-11-01/")),404,"not_found");
        assertReadError(getEvidence(teacher.http(),path.replace("/"+intent.get("serviceDate")+"/","/2026-02-30/")),400,"invalid_request");
        assertReadError(getEvidence(teacher.http(),path.replace("/"+intent.get("reportId")+"/","/foreign-report/")),404,"not_found");
        assertReadError(getEvidence(teacher.http(),path.replace("/evidence/evidence","/evidence/other-evidence")),404,"not_found");
        assertReadError(getEvidence(teacher.http(),path.replace("/students/student/","/students/other/")),403,"forbidden");
        assertReadError(getEvidence(teacher.http(),path.replace("/reports/facility/","/reports/other-facility/")),403,"forbidden");

        // A corrupt selected intent fails closed even while the published reference and private asset exist.
        String reportPath=teacherReportPath(intent);
        var reportBefore=getEvidence(teacher.http(),reportPath);
        assertEquals(200,reportBefore.statusCode());
        assertEquals("available",object(json(reportBefore.body())).get("status"));
        assertEquals(1,jdbc.update("UPDATE rhv_report_evidence_intent SET content_hash=? WHERE intent_id=?",
                "0".repeat(64),intent.get("intentId")));
        try{
            var corruptReport=getEvidence(teacher.http(),reportPath);
            assertEquals(503,corruptReport.statusCode());
            assertEquals(map("status","retryable_error","reason","dependency_failure"),object(json(corruptReport.body())));
            assertTrue(corruptReport.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
            assertEquals("private, no-store",corruptReport.headers().firstValue("Cache-Control").orElseThrow());
            assertReadError(getEvidence(teacher.http(),path),503,"dependency_failure");
        }finally{
            assertEquals(1,jdbc.update("UPDATE rhv_report_evidence_intent SET content_hash=? WHERE intent_id=?",
                    binding.get("contentHash"),intent.get("intentId")));
        }
        var restoredReport=getEvidence(teacher.http(),reportPath);
        assertEquals(200,restoredReport.statusCode());
        assertEquals(json(reportBefore.body()),json(restoredReport.body()));
        var restoredPhoto=getEvidence(teacher.http(),path);
        assertEquals(200,restoredPhoto.statusCode());
        assertArrayEquals(original,restoredPhoto.body());

        assertEquals(1,jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE assignment_id='assignment'",
                Timestamp.from(Instant.now().minusSeconds(1))));
        try{
            assertReadError(getEvidence(teacher.http(),path),403,"forbidden");
        }finally{
            jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE assignment_id='assignment'");
        }
        assertArrayEquals(original,getEvidence(teacher.http(),path).body());

        // Another capture can legitimately contain identical bytes and reuse the opaque evidence ID.
        // It is not the physical binding selected by this report revision.
        storeSameReferenceForDifferentCapture(binding,original);
        var exactAfterCollision=getEvidence(teacher.http(),path);
        assertEquals(200,exactAfterCollision.statusCode());
        assertArrayEquals(original,exactAfterCollision.body());

        Path privateDir=temp.resolve("private-evidence").resolve(blobs.inspect(binding).storageKey());
        // Move only the test application clock. Reauthenticate at that instant so the GET
        // encounters the real expired asset with an authorized session and the file still on disk.
        CLOCK_OFFSET.set(Duration.ofDays(7).plusSeconds(1));
        try{
            var afterExpiry=fixture.login("teacher");
            assertTrue(Files.exists(privateDir.resolve("image.bin")));
            assertReadError(getEvidence(afterExpiry.http(),path),410,"asset_unavailable");
        }finally{
            CLOCK_OFFSET.set(Duration.ZERO);
        }
        Files.delete(privateDir.resolve("image.bin"));
        assertReadError(getEvidence(teacher.http(),path),410,"asset_unavailable");
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_request",Long.class));
        assertEquals(2L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_asset",Long.class));
    }

    private void storeSameReferenceForDifferentCapture(Map<String,Object> binding,byte[] original) throws Exception {
        var other=new LinkedHashMap<>(binding);
        other.put("captureId","other-capture");
        var blob=blobs.put(other,"image/jpeg",original,"server-test-v1",EvidenceBlobStore.SEVEN_DAYS_MS);
        var source=object(json(jdbc.queryForObject("SELECT record_json FROM rhv_evidence_asset",String.class)));
        var asset=new LinkedHashMap<>(source);
        asset.putAll(other);
        asset.putAll(map("assetId","other-asset","storedAt",blob.storedAt(),"serverExpiresAt",blob.serverExpiresAt(),
                "usageRefs",List.of(map("purpose","report_evidence","targetRef",map("kind","report","reportId","unrelated-report","revision",1L)))));
        var descriptor=map("storageKey",blob.storageKey(),"binding",blob.binding(),"mimeType",blob.mimeType(),"byteSize",blob.byteSize(),
                "storedAt",blob.storedAt(),"serverExpiresAt",blob.serverExpiresAt(),"serverRetentionPolicyVersion",blob.serverRetentionPolicyVersion(),"state",blob.state());
        String identity=encode(List.of(other.get("facilityId"),other.get("studentId"),other.get("deviceId"),
                other.get("captureId"),other.get("evidenceId"),other.get("contentHash")));
        String key=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals(1,jdbc.update("""
                INSERT INTO rhv_evidence_asset
                (binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,asset_id,storage_key,state,expires_at_ms,record_json,blob_json)
                VALUES (?,?,?,?,?,?,?,'other-asset',?,'available',?,?,?)
                """,key,other.get("facilityId"),other.get("studentId"),other.get("deviceId"),other.get("captureId"),
                other.get("evidenceId"),other.get("contentHash"),blob.storageKey(),Instant.parse(blob.serverExpiresAt()).toEpochMilli(),
                encode(EvidenceWire.asset(asset)),encode(descriptor)));
    }

    private HttpResponse<byte[]> getEvidence(HttpClient client,String path,String... headers) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15));
        if(headers.length>0)request.headers(headers);
        return client.send(request.GET().build(),HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void assertReadError(HttpResponse<byte[]> response,int status,String code) {
        assertEquals(status,response.statusCode(),()->new String(response.body(),java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(map("code",code),object(json(response.body())));
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        assertPrivateResponse(response);
    }

    private static void assertPrivateResponse(HttpResponse<?> response) {
        assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("nosniff",response.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertEquals("same-origin",response.headers().firstValue("Cross-Origin-Resource-Policy").orElseThrow());
    }

    private static String teacherReportPath(Map<String,Object> intent) {
        return "/api/reports/"+intent.get("facilityId")+"/"+intent.get("serviceDate")+"/students/"+intent.get("studentId")
                +"/"+intent.get("reportId")+"/revisions/"+intent.get("reportRevision");
    }

    private static String teacherReadPath(Map<String,Object> intent) {
        return teacherReportPath(intent)+"/evidence/"+intent.get("evidenceId")+"/"+intent.get("contentHash");
    }

    private Map<String,Object> publishSelection(Map<String,Object> binding,int byteSize) throws IOException {
        // Reuse a synthetic approved report input and publish it through the real MySQL ledger.
        Map<String,Object> trace;
        try(var resource=getClass().getResourceAsStream("/report-publication-golden.json")){
            assertNotNull(resource);
            var corpus=object(json(resource.readAllBytes()));
            trace=rows(corpus.get("cases")).stream().filter(row->Objects.equals(row.get("name"),"run-3")).findFirst().orElseThrow();
        }
        var substitutions=Map.of("facility-a","facility","student-a","student","fixture-device-a",binding.get("deviceId"),
                "capture-0","capture","evidence-0","evidence","c".repeat(64),binding.get("contentHash"));
        var template=object(((List<?>)trace.get("args")).getFirst());
        var schedule=adapt(template.get("schedule"),substitutions);
        var period=object(schedule.get("period"));
        var input=new LinkedHashMap<>(adapt(rows(trace.get("events")).stream().filter(row->Objects.equals(row.get("name"),"input"))
                .findFirst().orElseThrow().get("result"),substitutions));
        input.put("captures",rows(input.get("captures")).stream().map(record->{
            var submission=object(record.get("submission"));
            if(!"capture-1".equals(submission.get("captureId")))return record;
            var other=new LinkedHashMap<>(submission);
            other.put("imageRef",map("evidenceId",binding.get("evidenceId"),"contentHash","a".repeat(64)));
            var result=new LinkedHashMap<>(record);
            result.put("submission",other);
            return result;
        }).toList());
        var policy=new LinkedHashMap<>(object(template.get("evidencePolicy")));
        policy.put("maxBytesPerReport",8192L);
        policy.put("maxBytesPerImage",4096L);
        policy.put("metadataTimeoutMs",2000L);
        policy.put("dispatchTimeoutMs",2000L);
        String date=(String)period.get("serviceDate"), selectedAt=(String)schedule.get("firstDataCutoff");
        String policyHash=ReportPublicationEngine.policyHash(schedule,input.get("policy"),policy);
        var registry=new ReportJobRegistry("fixture-report-job",List.of(map("jobId","fixture-report-job",
                "facilityId","facility","serviceDate",date,"policyHash",policyHash,
                "validFrom","2026-11-03T12:00:00.000Z","validUntil","2026-11-03T14:00:00.000Z")));
        var clock=Clock.fixed(Instant.parse(selectedAt),ZoneOffset.UTC);
        var jobs=new ReportJobTransactions(jdbc,transactions,clock,()->registry);
        var repository=new MysqlReportPublicationRepository(jdbc,jobs);
        var metadata=new LinkedHashMap<>(binding);
        metadata.putAll(map("byteSize",byteSize,"mimeType","image/jpeg"));
        try(var calls=new ReportEvidenceCalls(1)){
            var evidence=new ReportPublicationEngine.Evidence(){
                public Object resolveMetadata(List<Map<String,Object>> candidates,ReportEvidenceCalls.Cancellation cancellation){
                    return candidates.stream().filter(row->pick(row,"facilityId","studentId","captureId","deviceId","evidenceId","contentHash")
                            .equals(binding)).map(row->metadata).toList();
                }
                public Object dispatch(List<Map<String,Object>> intents,ReportEvidenceCalls.Cancellation cancellation){return List.of();}
            };
            var engine=new ReportPublicationEngine(new ReportPublicationEngine.Ports(clock,request->input,repository,evidence),calls);
            var outcome=engine.run(map("schedule",schedule,"slot","first_22","evidencePolicy",policy));
            assertEquals("published",outcome.get("status"),()->encode(outcome));
        }
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_evidence_intent",Long.class));
        return repository.listPendingEvidence("facility",date).getFirst();
    }

    private static List<Map<String,Object>> rows(Object value) {
        return ((List<?>)value).stream().map(com.runnershigh.service.observations.ObservationValues::object).toList();
    }

    private static Map<String,Object> adapt(Object value,Map<String,Object> substitutions) {
        String fixture=encode(value);
        for(var entry:substitutions.entrySet())fixture=fixture.replace(encode(entry.getKey()),encode(entry.getValue()));
        return copy(json(fixture));
    }

    private byte[] readStored(Map<String,Object> binding) {
        try(var lease=blobs.open(blobs.inspect(binding))){return lease.bytes();}
    }

    private HttpResponse<String> binary(CaptureClockHttpIntegrationTest.Active student,String id,byte[] bytes,String csrf,String device)
            throws Exception {
        return binary(student,id,bytes,csrf,"facility","student",device);
    }

    private HttpResponse<String> binary(CaptureClockHttpIntegrationTest.Active student,String id,byte[] bytes,String csrf,
            String facility,String studentId,String device) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/evidence/content")).timeout(Duration.ofSeconds(15))
                .header("Content-Type","image/jpeg").header("X-RHV-Facility",facility).header("X-RHV-Student",studentId)
                .header("X-RHV-Device",device).header("X-RHV-Evidence-Request",id);
        if(csrf!=null)request.header("X-CSRF-TOKEN",csrf);
        return student.client().http().send(request.POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),HttpResponse.BodyHandlers.ofString());
    }
}
