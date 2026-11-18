package com.runnershigh.service.observations;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.evidence.*;
import com.runnershigh.service.intervals.*;
import com.runnershigh.service.reports.*;
import com.runnershigh.service.reports.bounded.*;
import com.runnershigh.service.roster.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.*;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.test.context.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Genuine clock/plan/start + interval ACK + sparse selection + actual private file/HTTP/MySQL.
 * The read fixture calls the real shared asset port without inventing a report/job/authority context. */
@Testcontainers
@Import({StudyIntervalHttpMysqlTest.Clocks.class,IntervalEvidenceHttpMysqlTest.Boundaries.class})
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.hikari.maximum-pool-size=5","server.servlet.session.timeout=72h","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=5",
    "rhv.devices.connection-lease=1h","rhv.capture-streams.binding-ttl=1h","rhv.capture-clock.profile-validity=1h",
    "rhv.capture-clock.max-round-trip-ms=10000","rhv.capture-clock.max-commit-delay-ms=10000","rhv.capture-clock.max-uncertainty-ms=10000",
    "rhv.observation-intake.max-uncertainty-ms=20000","rhv.observation-intake.frame-timing-budget-ms=10",
    "rhv.capture-plan-policies.enabled=true","rhv.capture-plan-policies.max-json-bytes=4096","rhv.capture-plan-policies.max-concurrent-requests=8",
    "rhv.capture-plan-policies.request-timeout=5s","rhv.capture-plan-policies.max-policies=100","rhv.capture-plan-policies.max-requests=100",
    "rhv.capture-plan-events.enabled=true","rhv.capture-plan-events.max-records=200","rhv.capture-plan-events.max-report-rows=200",
    "rhv.interval-evidence.enabled=true","rhv.evidence.enabled=true","rhv.evidence.max-image-bytes=4096","rhv.evidence.max-concurrent-uploads=2","rhv.evidence.request-timeout=5s","rhv.evidence.max-metadata-bytes=8192","rhv.evidence.max-concurrent-metadata-requests=4","rhv.evidence.server-retention-policy-version=interval-server-fixture-v1","rhv.evidence.request-ttl=1h",
    "rhv.study-intervals.enabled=true","rhv.study-intervals.max-json-bytes=1048576","rhv.study-intervals.max-concurrent-requests=8","rhv.study-intervals.request-timeout=5s",
    "rhv.study-intervals.max-intervals-per-day=500","rhv.study-intervals.max-revisions-per-interval=10","rhv.study-intervals.max-stored-bytes-per-day=8000000",
    "rhv.study-intervals.max-read-rows=500","rhv.study-intervals.max-read-bytes=8000000","rhv.study-intervals.max-recent-receipts-per-day=500"
})
class IntervalEvidenceHttpMysqlTest {
 @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("interval_evidence_http").withUsername("test").withPassword("fixture-only").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
 @TempDir static Path root;
 static final byte[] IMAGE={(byte)255,(byte)216,(byte)255,(byte)255,(byte)217};
 static final AtomicInteger OPENS=new AtomicInteger(),READ_OPENS=new AtomicInteger();static final AtomicReference<String> OPEN_FAILURE=new AtomicReference<>();static final AtomicReference<Runnable> AFTER_PUT=new AtomicReference<>(()->{}),AFTER_READ=new AtomicReference<>(()->{}),AFTER_INSPECT=new AtomicReference<>(()->{}),BEFORE_RESPONSE_WRITE=new AtomicReference<>(()->{});
 static Map<String,Object> registry(){var doc=StudyIntervalHttpMysqlTest.mutable(StudyIntervalHttpMysqlTest.registry());var entry=records(doc.get("entries")).getFirst();var recent=object(entry.get("recentAnalysisPolicy"));recent.put("qualityApproved",true);var rule=map("minObservations",2,"minSpanMs",60000,"prolongedSpanMs",900000,"minEpisodesForRepeat",2,"minPeriodsForRepeat",2);recent.put("attention",map("version","interval-attention-fixture-v1","rules",map("absence_observed",rule,"phone_interaction_observed",rule,"desk_resting_observed",rule),"stableMinJointObservations",2,"stableMinJointRatio",0.8,"stableMinPresenceRatio",0.8));return doc;}
 @DynamicPropertySource static void properties(DynamicPropertyRegistry r){
  // Spring Session uses wall time while this explicit seven-day fixture advances the service clock.
  // Only this opt-in experiment uses a 14d idle budget; fresh login and 12h absolute auth remain required.
  if("1".equals(System.getenv("RHV_INTERVAL_EVIDENCE_THREE_CHROME")))r.add("server.servlet.session.timeout",()->"14d");
  r.add("spring.datasource.url",MYSQL::getJdbcUrl);r.add("spring.datasource.username",MYSQL::getUsername);r.add("spring.datasource.password",MYSQL::getPassword);r.add("rhv.study-intervals.policy-registry-json",()->encode(registry()));r.add("rhv.observation-intake.model-registry-json",()->encode(map("schemaVersion",1,"registryVersion","http-model-registry-v1","entries",List.of(map("model",StudyIntervalHttpMysqlTest.MODEL,"compatibility","compatible")))));r.add("rhv.evidence.private-root",()->{try{return root.toRealPath().resolve("photos").toString();}catch(IOException bad){throw new IllegalStateException("fixture_root");}});}
 @TestConfiguration(proxyBeanMethods=false) static class Boundaries {
  @Bean @Primary EvidenceBlobStore checkedBlobs(@Qualifier("studentEvidenceBlobStore") EvidenceBlobStore delegate){return new EvidenceBlobStore(){
   void outside(){assertFalse(TransactionSynchronizationManager.isActualTransactionActive(),"file IO outside DB locks");}
   public Descriptor put(Map<String,Object> b,String m,byte[] bytes,String p,long ttl){outside();var result=delegate.put(b,m,bytes,p,ttl);AFTER_PUT.getAndSet(()->{}).run();return result;}
   public Descriptor inspect(Map<String,Object> b){outside();var result=delegate.inspect(b);AFTER_INSPECT.getAndSet(()->{}).run();return result;}
   public boolean deleteExpired(Descriptor d){outside();return delegate.deleteExpired(d);}
   public ReadLease open(Descriptor d){outside();READ_OPENS.incrementAndGet();String injected=OPEN_FAILURE.getAndSet(null);if(injected!=null)throw new EvidenceBlobStore.Failure(injected);var lease=delegate.open(d);return new ReadLease(){public Descriptor descriptor(){outside();return lease.descriptor();}public byte[] bytes(){outside();var b=lease.bytes();AFTER_READ.getAndSet(()->{}).run();return b;}public void verify(){outside();lease.verify();}public void close(){outside();lease.close();}};}
  };}
  @Bean ReadFixture intervalEvidenceReadFixture(StudyIntervalEvidenceService service){return new ReadFixture(service);}
  @Bean FilterRegistrationBean<Filter> countBodyOpens(){Filter filter=(incoming,outgoing,chain)->{
   var request=(HttpServletRequest)incoming;
   if(request.getRequestURI().equals("/api/interval-evidence/content")){chain.doFilter(new HttpServletRequestWrapper(request){@Override public ServletInputStream getInputStream()throws IOException{OPENS.incrementAndGet();return super.getInputStream();}},outgoing);return;}
   if((request.getRequestURI().startsWith("/api/interval-evidence/")||request.getRequestURI().startsWith("/api/reports/"))&&request.getRequestURI().contains("/assets/")){
    chain.doFilter(incoming,new HttpServletResponseWrapper((HttpServletResponse)outgoing){
     private ServletOutputStream stream;
     @Override public ServletOutputStream getOutputStream()throws IOException {if(stream!=null)return stream;var actual=super.getOutputStream();var first=new AtomicBoolean();stream=new ServletOutputStream(){
      private void before(){if(first.compareAndSet(false,true)){assertFalse(TransactionSynchronizationManager.isActualTransactionActive());BEFORE_RESPONSE_WRITE.getAndSet(()->{}).run();}}
      @Override public boolean isReady(){return actual.isReady();}@Override public void setWriteListener(WriteListener listener){actual.setWriteListener(listener);}
      @Override public void write(int value)throws IOException{before();actual.write(value);}@Override public void write(byte[] value,int offset,int count)throws IOException{before();actual.write(value,offset,count);}
     };return stream;}
    });return;
   }
   chain.doFilter(incoming,outgoing);
  };var bean=new FilterRegistrationBean<>(filter);bean.setOrder(Ordered.LOWEST_PRECEDENCE-101);bean.setAsyncSupported(true);return bean;}
 }
 @RestController static class ReadFixture {
  final StudyIntervalEvidenceService service;ReadFixture(StudyIntervalEvidenceService service){this.service=service;}
  @GetMapping("/api/fixture/interval-evidence/{asset}/{evidence}/{hash}") ResponseEntity<?> read(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,@PathVariable("asset")String asset,@PathVariable("evidence")String evidence,@PathVariable("hash")String hash){try{var result=service.readAsset(actor,request.getSession(false),"facility","student",asset,evidence,hash);if(result.get("value") instanceof EvidenceAcquisitionKernel.ReadValue photo)return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(photo.body());return ResponseEntity.status("not_found".equals(result.get("code"))?404:410).body(result);}catch(AuthenticationException denied){return ResponseEntity.status(401).build();}catch(AccessDeniedException denied){return ResponseEntity.status(403).build();}}
 }
 @Value("${local.server.port}")int port;@Autowired JdbcTemplate jdbc;@Autowired PasswordEncoder encoder;@Autowired StudyIntervalHttpMysqlTest.OffsetClock clock;@Autowired EvidenceBlobStore blobs;
 @MockitoSpyBean SessionBoundTransactions transactions;@MockitoSpyBean StudyIntervalEvidenceService evidenceService;
 @MockitoSpyBean TeacherEvidenceReadController legacyEvidenceController;@MockitoSpyBean IntervalEvidenceLineageReader lineageReader;
 @Autowired PlatformTransactionManager transactionManager;@Autowired MysqlObservationRepository observations;@Autowired MysqlStudyIntervalRepository intervals;@Autowired MysqlCapturePlanEventRepository planEvents;
 StudyIntervalHttpMysqlTest support;CaptureClockHttpIntegrationTest http;
 @BeforeEach void seed(){AFTER_PUT.set(()->{});AFTER_READ.set(()->{});AFTER_INSPECT.set(()->{});BEFORE_RESPONSE_WRITE.set(()->{});OPEN_FAILURE.set(null);READ_OPENS.set(0);OPENS.set(0);for(String table:List.of("rhv_report_confirmation","rhv_report_publication_member","rhv_report_publication_job","rhv_report_evidence_intent","rhv_report_evidence_selection","rhv_report_slot","rhv_report_student","rhv_report_bundle","rhv_report_day","rhv_interval_evidence_selection","rhv_interval_evidence_day","rhv_evidence_request","rhv_evidence_local","rhv_evidence_asset"))jdbc.update("DELETE FROM "+table);support=new StudyIntervalHttpMysqlTest();support.jdbc=jdbc;support.encoder=encoder;support.clock=clock;support.port=port;support.seed();http=support.http;}
 static String digest(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception impossible){throw new IllegalStateException();}}
 record Selected(StudyIntervalHttpMysqlTest.Run run,Map<String,Object> batch,Map<String,Object> selection,Map<String,Object> permit){}
 Selected selected(int count)throws Exception {return selected(count,IMAGE);}
 Selected selected(int count,byte[] image)throws Exception {
  var run=support.run(count*20000L);long end=run.anchor()+count*20000;var batch=StudyIntervalHttpMysqlTest.mutable(support.batch(run,"evidence",run.anchor(),end));var rows=records(batch.get("runs"));
  long phoneCode=java.util.stream.LongStream.range(0,243).filter(n->{var f=StudyIntervalWire.factors(n);return Objects.equals(f.get("person_visible"),"yes")&&Objects.equals(f.get("phone_interaction"),"yes")&&Objects.equals(f.get("reading_or_writing"),"no")&&Objects.equals(f.get("head_down"),"no")&&Objects.equals(f.get("desk_resting"),"no");}).findFirst().orElseThrow();
  rows.getFirst().put("code",phoneCode);batch.put("summary",IntervalEvidenceFixtureSummary.summarize(batch,rows));String reason="phone_interaction_observed";String episode=StudyIntervalAggregation.episodeKey(object(batch.get("scope")),reason,0);
  batch.put("candidates",List.of(map("captureId","selected-capture","evidenceId","selected-evidence","contentHash",digest(image),"mimeType","image/jpeg","byteSize",image.length,"capturedAt",iso(run.anchor()),"reason",reason,"episodeKey",episode)));batch=StudyIntervalWire.batch(batch);clock.advanceTo(end+100);
  var ack=support.post(run,"/api/study-intervals",batch);assertEquals(201,ack.statusCode(),ack.body());var selection=map("schemaVersion",1,"scope",pick(object(batch.get("scope")),"facilityId","studentId","deviceId"),"source",pick(object(http.body(ack).get("receipt")),"intervalId","revision","batchId","contentHash"),"evidenceId","selected-evidence");
  var result=http.post(run.active().client(),"/api/interval-evidence/select",selection);assertEquals(count>=4?200:409,result.statusCode(),result.body());return new Selected(run,batch,selection,count>=4?object(http.body(result).get("permit")):null);
 }
 @Test void eightySecondSelectionAndReplacementKeepWholeWindowsNearQuarterEnd()throws Exception {
  long previousOffset=clock.offset;
  try {
   long start=ms(StudyIntervalHttpMysqlTest.period().get("start"));long edge=start+((clock.instant().toEpochMilli()-start)/900000+1)*900000;clock.advanceTo(edge-40000);
   var selected=selected(4);var window=object(selected.batch.get("window"));assertEquals(80000,ms(window.get("end"))-ms(window.get("start")));assertTrue((ms(window.get("start"))-start)/900000==(ms(window.get("end"))-1-start)/900000);assertNotNull(selected.permit);
   edge=start+((clock.instant().toEpochMilli()-start)/900000+1)*900000;clock.advanceTo(edge-40000);var replacement=replacementSource(selected);assertNotNull(replacement.selection);
   var rows=jdbc.queryForList("SELECT window_start_ms,window_end_ms FROM rhv_study_interval_revision ORDER BY row_id");assertEquals(2,rows.size());
   for(var row:rows){long left=countValue(row.get("window_start_ms")),right=countValue(row.get("window_end_ms"));assertEquals(80000,right-left);assertEquals((left-start)/900000,(right-1-start)/900000);}
   support.rawZero();
  } finally {clock.offset=previousOffset;}
 }
 record Replacement(CaptureClockHttpIntegrationTest.Active active,Map<String,Object> selection){}
 Replacement replacementSource(Selected original)throws Exception {
  var client=http.login("student");String nonce=UUID.randomUUID().toString();
  var registration=http.post(client,"/api/student-devices/register",map("facilityId","facility","studentId","student","requestId",nonce+"-register"));assertEquals(201,registration.statusCode(),registration.body());String device=(String)http.body(registration).get("deviceId");assertNotEquals(original.run.active().device(),device);
  assertEquals(200,http.post(client,"/api/student-devices/"+device+"/connect",map("facilityId","facility","studentId","student","requestId",nonce+"-connect","expectedRegistrationRevision",1)).statusCode());
  var ended=http.post(client,"/api/study/session/commands",http.command(device,nonce+"-end","end",1,original.run.active().session()));assertEquals(200,ended.statusCode(),ended.body());
  var started=http.post(client,"/api/study/session/commands",http.command(device,nonce+"-start","start",2,null));assertEquals(200,started.statusCode(),started.body());String session=(String)http.body(started).get("sessionId");
  var active=new CaptureClockHttpIntegrationTest.Active(client,device,session);
  var issued=http.post(client,"/api/observations/capture-streams",map("schemaVersion",1,"requestId",nonce+"-stream","facilityId","facility","studentId","student","deviceId",device,"sessionId",session,"sessionRevision",3,"clientInstanceId","tab"));assertEquals(200,issued.statusCode(),issued.body());String stream=(String)object(ObservationCaptureStreamWire.result(http.body(issued)).get("binding")).get("captureStreamId");
  var input=http.probeRequest(active,stream,nonce+"-probe");var probed=http.post(client,CaptureClockHttpIntegrationTest.PROBE,input);String received=http.wall();double mono=http.mono();assertEquals(200,probed.statusCode(),probed.body());var challenge=object(ObservationCaptureClockWire.probeResult(http.body(probed)).get("challenge"));
  var probe=new CaptureClockHttpIntegrationTest.ClockRun(active,stream,input,challenge,received,mono);var committed=http.post(client,CaptureClockHttpIntegrationTest.COMMIT,http.commitRequest(probe,nonce+"-commit"));assertEquals(200,committed.statusCode(),committed.body());var measured=object(ObservationCaptureClockWire.commitResult(http.body(committed)).get("measurement"));
  var policyResult=http.post(client,"/api/observations/capture-plan-policies",map("schemaVersion",1,"requestId",nonce+"-policy","facilityId","facility","studentId","student","deviceId",device,"captureStreamId",stream));assertEquals(200,policyResult.statusCode(),policyResult.body());var policy=object(CapturePlanPolicyWire.result(http.body(policyResult)).get("policy"));
  long uncertainty=countValue(measured.get("uncertaintyMs"))+1000,earliest=Math.max(ms(measured.get("validFrom")),ms(policy.get("issuedAt")))+uncertainty+25;
  long validUntil=Math.min(ms(StudyIntervalHttpMysqlTest.period().get("end")),Math.min(ms(measured.get("validUntil")),ms(policy.get("validUntil"))));
  long anchor=StudyIntervalHttpMysqlTest.shortWindowAnchor(ms(StudyIntervalHttpMysqlTest.period().get("start")),earliest,validUntil,80000);clock.advanceTo(anchor+100);
  var reading=map("capturedAt",iso(anchor),"generation",measured.get("clientClockGeneration"),"observedMonotonicMs",((Number)measured.get("clientReceivedMonoMs")).doubleValue()+anchor-ms(measured.get("estimatedServerAtClientReceive")),"clockSyncId",measured.get("clockSyncId"),"clockUncertaintyMs",uncertainty);
  String plan=nonce+"-plan";var event=new LinkedHashMap<>(pick(policy,"schemaVersion","facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId","captureStreamId","bindingRevision","settingsVersion","policyReceiptId","policyHash"));var capture=object(policy.get("capture"));event.putAll(map("planId",plan,"kind","start","samplingPolicyVersion",capture.get("version"),"analysisScheduleVersion",capture.get("analysisScheduleVersion"),"cadenceMs",capture.get("cadenceMs"),"reading",reading));
  var planStarted=http.post(client,"/api/observations/capture-plan-events",event);assertEquals(201,planStarted.statusCode(),planStarted.body());assertEquals("verified",object(CapturePlanEventWire.result(http.body(planStarted)).get("receipt")).get("verification"));
  var run=new StudyIntervalHttpMysqlTest.Run(active,policy,measured,anchor,uncertainty);var batch=StudyIntervalHttpMysqlTest.mutable(support.batch(run,nonce,anchor,anchor+80000));object(batch.get("scope")).put("planId",plan);batch=StudyIntervalWire.batch(batch);clock.advanceTo(anchor+80100);
  var ack=http.post(client,"/api/study-intervals",batch);assertEquals(201,ack.statusCode(),ack.body());
  return new Replacement(active,map("schemaVersion",1,"scope",pick(object(batch.get("scope")),"facilityId","studentId","deviceId"),"source",pick(object(http.body(ack).get("receipt")),"intervalId","revision","batchId","contentHash"),"evidenceId","not-selected-on-replacement"));
 }
 HttpResponse<byte[]> upload(Selected selected,Map<String,Object> permit,boolean csrf,byte[] bytes)throws Exception {var client=selected.run.active().client();var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/interval-evidence/content")).header("Content-Type","image/jpeg").header("X-RHV-Facility","facility").header("X-RHV-Student","student").header("X-RHV-Device",(String)permit.get("deviceId")).header("X-RHV-Evidence-Permit",(String)permit.get("permitId")).header("X-RHV-Evidence-Fence",permit.get("fence").toString());if(csrf)request.header("X-CSRF-TOKEN",http.csrf(client));return client.http().send(request.POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),HttpResponse.BodyHandlers.ofByteArray());}
 Map<String,Object> ack(HttpResponse<byte[]> response){return object(object(json(response.body())).get("ack"));}
 @Test void acknowledgedIntervalSelectsOnlyOnePhotoAndOriginalAckSurvivesResponseLoss()throws Exception {
  var s=selected(4);OPENS.set(0);var stored=upload(s,s.permit,true,IMAGE);assertEquals(200,stored.statusCode(),new String(stored.body()));assertEquals(1,OPENS.get());var original=ack(stored);
  var receipt=http.post(s.run.active().client(),"/api/interval-evidence/receipt",StudyIntervalEvidenceService.commandFor(s.permit));assertEquals(200,receipt.statusCode(),receipt.body());assertEquals(original,http.body(receipt).get("ack"));OPENS.set(0);assertEquals(409,upload(s,s.permit,true,IMAGE).statusCode());assertEquals(0,OPENS.get());
  assertEquals(1,support.rows("rhv_interval_evidence_selection"));assertEquals(1,support.rows("rhv_evidence_asset"));assertEquals(0,support.rows("rhv_evidence_local"));support.rawZero();
 }
 @Test void lonePhoneAndForgedCandidateCannotObtainAnyUploadPermit()throws Exception {var s=selected(1);var bad=StudyIntervalHttpMysqlTest.mutable(s.selection);bad.put("evidenceId","unselected-file");assertEquals(409,http.post(s.run.active().client(),"/api/interval-evidence/select",bad).statusCode());object(bad.get("source")).put("contentHash","a".repeat(64));assertEquals(409,http.post(s.run.active().client(),"/api/interval-evidence/select",bad).statusCode());assertEquals(0,support.rows("rhv_interval_evidence_selection"));support.rawZero();}
 @Test void csrfForeignDeviceAndRevokedMembershipAreRejectedBeforeBinaryBody()throws Exception {var s=selected(4);OPENS.set(0);assertEquals(403,upload(s,s.permit,false,IMAGE).statusCode());assertEquals(0,OPENS.get());var forged=StudyIntervalHttpMysqlTest.mutable(s.permit);forged.put("deviceId","other-device");assertEquals(403,upload(s,forged,true,IMAGE).statusCode());assertEquals(0,OPENS.get());jdbc.update("UPDATE rhv_membership SET valid_until=? WHERE membership_id='membership-student'",Timestamp.from(clock.instant().minusMillis(1)));assertEquals(403,upload(s,s.permit,true,IMAGE).statusCode());assertEquals(0,OPENS.get());assertEquals(0,support.rows("rhv_evidence_asset"));support.rawZero();}
 @Test void permissionRevocationAfterFilePublicationDeniesAckThenOriginalReceiptRecovers()throws Exception {var s=selected(4);AFTER_PUT.set(()->jdbc.update("UPDATE rhv_membership SET valid_until=? WHERE membership_id='membership-student'",Timestamp.from(clock.instant().minusMillis(1))));assertEquals(403,upload(s,s.permit,true,IMAGE).statusCode());assertEquals(0,support.rows("rhv_evidence_asset"));assertEquals("uploading",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection",String.class));jdbc.update("UPDATE rhv_membership SET valid_until=NULL WHERE membership_id='membership-student'");var recovered=http.post(s.run.active().client(),"/api/interval-evidence/receipt",StudyIntervalEvidenceService.commandFor(s.permit));assertEquals(200,recovered.statusCode(),recovered.body());assertEquals("stored",http.body(recovered).get("status"));assertEquals(1,support.rows("rhv_evidence_asset"));support.rawZero();}
 @Test void sharedAssetPortRequiresCurrentTeacherAssignmentOrAdminAndRechecksAfterFileRead()throws Exception {var s=selected(4);var stored=upload(s,s.permit,true,IMAGE);assertEquals(200,stored.statusCode());var ack=ack(stored);String route="/api/fixture/interval-evidence/"+ack.get("assetId")+"/selected-evidence/"+digest(IMAGE);var teacher=http.login("teacher");assertEquals(403,http.send(teacher,"GET",route,null,null,null).statusCode());assertEquals(403,http.send(s.run.active().client(),"GET",route,null,null,null).statusCode());jdbc.update("INSERT INTO rhv_teacher_assignment VALUES('assignment','teacher','facility','student',?,NULL)",Timestamp.from(clock.instant().minusSeconds(1)));assertEquals(200,http.send(teacher,"GET",route,null,null,null).statusCode());
  jdbc.update("INSERT INTO rhv_account VALUES('admin','admin.login',?,'active',1,?)",encoder.encode(CaptureClockHttpIntegrationTest.PASSWORD),Timestamp.from(clock.instant()));jdbc.update("INSERT INTO rhv_membership VALUES('membership-admin','admin','facility','facility_admin',NULL,?,NULL)",Timestamp.from(clock.instant().minusSeconds(1)));assertEquals(200,http.send(http.login("admin"),"GET",route,null,null,null).statusCode());
  AFTER_READ.set(()->jdbc.update("UPDATE rhv_teacher_assignment SET valid_until=? WHERE assignment_id='assignment'",Timestamp.from(clock.instant().minusMillis(1))));assertEquals(403,http.send(teacher,"GET",route,null,null,null).statusCode());support.rawZero();
 }
 @Test void revokedOriginalDeviceDurablePutIsReleasedOnlyAfterExpiryAndFreshReplacementAuthority()throws Exception {
  var original=selected(4);var binding=pick(original.permit,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash");
  var published=new CountDownLatch(1);var continueOriginal=new CountDownLatch(1);var executor=Executors.newSingleThreadExecutor();
  AFTER_PUT.set(()->{published.countDown();try{if(!continueOriginal.await(20,TimeUnit.SECONDS))throw new IllegalStateException("fixture_wait_expired");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("fixture_interrupted");}});
  var originalUpload=executor.submit(()->upload(original,original.permit,true,IMAGE));
  try {
   assertTrue(published.await(10,TimeUnit.SECONDS));var receipt=blobs.inspect(binding);assertNotNull(receipt);assertEquals(604800000,ms(receipt.serverExpiresAt())-ms(receipt.storedAt()));
   var revoked=http.post(original.run.active().client(),"/api/student-devices/"+original.run.active().device()+"/revoke",map("facilityId","facility","studentId","student","requestId",UUID.randomUUID().toString(),"expectedRegistrationRevision",1));assertEquals(200,revoked.statusCode(),revoked.body());assertEquals("revoked",http.body(revoked).get("status"));
   var replacement=replacementSource(original);assertTrue(clock.instant().toEpochMilli()<ms(original.permit.get("expiresAt")),"fixture must reach pre-expiry boundary");
   var before=http.post(replacement.active.client(),"/api/interval-evidence/select",replacement.selection);assertEquals(409,before.statusCode(),before.body());assertEquals("uploading",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection WHERE permit_id=?",String.class,original.permit.get("permitId")));
   clock.advanceTo(ms(original.permit.get("expiresAt")));
   AFTER_INSPECT.set(()->jdbc.update("UPDATE rhv_membership SET valid_until=? WHERE membership_id='membership-student'",Timestamp.from(clock.instant().minusMillis(1))));
   var denied=http.post(replacement.active.client(),"/api/interval-evidence/select",replacement.selection);assertEquals(403,denied.statusCode(),denied.body());assertEquals("uploading",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection WHERE permit_id=?",String.class,original.permit.get("permitId")));
   jdbc.update("UPDATE rhv_membership SET valid_until=NULL WHERE membership_id='membership-student'");var recovered=http.post(replacement.active.client(),"/api/interval-evidence/select",replacement.selection);assertEquals(409,recovered.statusCode(),recovered.body());assertEquals("candidate_unavailable",http.body(recovered).get("reason"));
   assertEquals("released",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection WHERE permit_id=?",String.class,original.permit.get("permitId")));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state<>'released'",Integer.class));assertEquals(0,support.rows("rhv_evidence_asset"));
   assertEquals(receipt,blobs.inspect(binding));continueOriginal.countDown();assertEquals(403,originalUpload.get(10,TimeUnit.SECONDS).statusCode());
   OPENS.set(0);assertEquals(403,upload(original,original.permit,true,IMAGE).statusCode());assertEquals(0,OPENS.get());
   assertEquals(receipt,blobs.inspect(binding));assertEquals(0,support.rows("rhv_evidence_asset"));support.rawZero();
  } finally {continueOriginal.countDown();executor.shutdownNow();}
 }
 @Test void originalDeviceExpiredUploadRecoversItsFirstReceiptInsteadOfRefundingOrExtendingTtl()throws Exception {
  var original=selected(4);AFTER_PUT.set(()->{throw new IllegalStateException("fixture_after_durable_publication");});assertEquals(503,upload(original,original.permit,true,IMAGE).statusCode());
  var binding=pick(original.permit,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash");var receipt=blobs.inspect(binding);assertNotNull(receipt);
  clock.advanceTo(ms(original.permit.get("expiresAt")));var selectedAgain=http.post(original.run.active().client(),"/api/interval-evidence/select",original.selection);assertEquals(200,selectedAgain.statusCode(),selectedAgain.body());var ack=object(http.body(selectedAgain).get("ack"));assertEquals(receipt.storedAt(),ack.get("storedAt"));assertEquals(receipt.serverExpiresAt(),ack.get("serverExpiresAt"));
  assertEquals("succeeded",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection WHERE permit_id=?",String.class,original.permit.get("permitId")));assertEquals(1,support.rows("rhv_evidence_asset"));assertEquals(receipt,blobs.inspect(binding));support.rawZero();
 }

 String productionRoot(String date,String student){return "/api/interval-evidence/facility/"+date+"/students/"+student;}
 String productionRoot(){return productionRoot(StudyIntervalHttpMysqlTest.DATE.toString(),"student");}
 String productionAsset(Map<String,Object> ack){return productionRoot()+"/assets/"+ack.get("assetId")+"?evidenceId=selected-evidence&contentHash="+digest(IMAGE);}
 CaptureClockHttpIntegrationTest.Client assignedTeacher()throws Exception {jdbc.update("INSERT INTO rhv_teacher_assignment VALUES('assignment','teacher','facility','student',?,NULL)",Timestamp.from(clock.instant().minusSeconds(1)));return http.login("teacher");}
 CaptureClockHttpIntegrationTest.Client admin()throws Exception {jdbc.update("INSERT INTO rhv_account VALUES('admin','admin.login',?,'active',1,?)",encoder.encode(CaptureClockHttpIntegrationTest.PASSWORD),Timestamp.from(clock.instant()));jdbc.update("INSERT INTO rhv_membership VALUES('membership-admin','admin','facility','facility_admin',NULL,?,NULL)",Timestamp.from(clock.instant().minusSeconds(1)));return http.login("admin");}
 HttpResponse<byte[]> binaryGet(CaptureClockHttpIntegrationTest.Client client,String route)throws Exception {return client.http().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+route)).GET().build(),HttpResponse.BodyHandlers.ofByteArray());}
 void readHeaders(HttpResponse<?> response){assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());assertEquals("nosniff",response.headers().firstValue("X-Content-Type-Options").orElseThrow());assertEquals("same-origin",response.headers().firstValue("Cross-Origin-Resource-Policy").orElseThrow());}
 void futureTeacherSession(){jdbc.update("UPDATE SPRING_SESSION SET LAST_ACCESS_TIME=?,EXPIRY_TIME=? WHERE PRINCIPAL_NAME='teacher'",clock.instant().toEpochMilli(),clock.instant().plusSeconds(3600).toEpochMilli());}
 @Test void productionListAndBinaryGetExposeOnlyCurrentTeacherOrAdminSuccessfulSparseAssets()throws Exception {
  var s=selected(4);var stored=upload(s,s.permit,true,IMAGE);assertEquals(200,stored.statusCode());var ack=ack(stored);var teacher=http.login("teacher");
  assertEquals(401,http.send(http.client(),"GET",productionRoot(),null,null,null).statusCode());assertEquals(403,http.send(teacher,"GET",productionRoot(),null,null,null).statusCode());assertEquals(403,http.send(s.run.active().client(),"GET",productionRoot(),null,null,null).statusCode());assertEquals(403,binaryGet(teacher,productionAsset(ack)).statusCode());
  jdbc.update("INSERT INTO rhv_teacher_assignment VALUES('assignment','teacher','facility','student',?,NULL)",Timestamp.from(clock.instant().minusSeconds(1)));
  var response=http.send(teacher,"GET",productionRoot(),null,null,null);assertEquals(200,response.statusCode(),response.body());readHeaders(response);var body=http.body(response);assertTrue(keys(body,"schemaVersion","status","target","directoryVersion","refs"));assertEquals("available",body.get("status"));assertEquals(map("facilityId","facility","serviceDate",StudyIntervalHttpMysqlTest.DATE.toString(),"studentId","student"),body.get("target"));assertEquals(body.get("directoryVersion"),response.headers().firstValue("X-RHV-Directory-Version").orElseThrow());
  var refs=records(body.get("refs"));assertEquals(1,refs.size());var ref=refs.getFirst();assertTrue(keys(ref,"assetId","evidenceId","contentHash","capturedAt","expiresAt"));assertEquals(ack.get("assetId"),ref.get("assetId"));assertEquals(ack.get("serverExpiresAt"),ref.get("expiresAt"));assertEquals(s.permit.get("capturedAt"),ref.get("capturedAt"));
  var image=binaryGet(teacher,productionAsset(ack));assertEquals(200,image.statusCode(),new String(image.body()));readHeaders(image);assertEquals("image/jpeg",image.headers().firstValue("Content-Type").orElseThrow());assertArrayEquals(IMAGE,image.body());assertTrue(image.headers().firstValue("X-RHV-Directory-Version").orElseThrow().matches("directory-v[1-9][0-9]*"));
  var admin=admin();assertEquals(200,http.send(admin,"GET",productionRoot(),null,null,null).statusCode());assertEquals(200,binaryGet(admin,productionAsset(ack)).statusCode());support.rawZero();
 }
 @Test void productionExactDayStudentIdentityAndStrictGetQueriesRejectForeignOrMalformedLocators()throws Exception {
  var s=selected(4);var stored=upload(s,s.permit,true,IMAGE);var ack=ack(stored);var teacher=assignedTeacher();var admin=admin();String nextDay=StudyIntervalHttpMysqlTest.DATE.plusDays(1).toString();
  for(String emptyRoot:List.of(productionRoot(nextDay,"student"),productionRoot(StudyIntervalHttpMysqlTest.DATE.toString(),"other"))){var response=http.send(admin,"GET",emptyRoot,null,null,null);assertEquals(200,response.statusCode(),response.body());assertEquals(List.of(),http.body(response).get("refs"));assertEquals(404,binaryGet(admin,emptyRoot+"/assets/"+ack.get("assetId")+"?evidenceId=selected-evidence&contentHash="+digest(IMAGE)).statusCode());}
  assertEquals(403,http.send(teacher,"GET",productionRoot(StudyIntervalHttpMysqlTest.DATE.toString(),"other"),null,null,null).statusCode());
  assertEquals(404,binaryGet(teacher,productionAsset(ack).replace(digest(IMAGE),"a".repeat(64))).statusCode());assertEquals(404,binaryGet(teacher,productionAsset(ack).replace("evidenceId=selected-evidence","evidenceId=other")).statusCode());assertEquals(404,binaryGet(teacher,productionAsset(ack).replace((String)ack.get("assetId"),"missing-asset")).statusCode());
  for(String route:List.of(productionRoot()+"?x=1",productionAsset(ack)+"&x=1",productionAsset(ack)+"&evidenceId=selected-evidence",productionRoot()+"/assets/"+ack.get("assetId"),productionRoot()+"/assets/"+ack.get("assetId")+"?evidenceId=selected-evidence",productionRoot("2026-02-30","student"))){var response=http.send(teacher,"GET",route,null,null,null);assertEquals(400,response.statusCode(),route+" "+response.body());readHeaders(response);assertEquals(map("code","invalid_request"),http.body(response));}
  var crossSite=teacher.http().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+productionRoot())).header("Sec-Fetch-Site","cross-site").GET().build(),HttpResponse.BodyHandlers.ofString());assertEquals(403,crossSite.statusCode());support.rawZero();
 }
 @Test void productionListRetainsSuccessfulRefWithoutClaimingMissingPhysicalFileAvailability()throws Exception {
  var s=selected(4);var stored=upload(s,s.permit,true,IMAGE);var ack=ack(stored);var teacher=assignedTeacher();var binding=pick(s.permit,"facilityId","studentId","deviceId","captureId","evidenceId","contentHash");var descriptor=blobs.inspect(binding);assertNotNull(descriptor);
  Files.delete(root.toRealPath().resolve("photos").resolve(descriptor.storageKey()).resolve("image.bin"));
  var listing=http.send(teacher,"GET",productionRoot(),null,null,null);assertEquals(200,listing.statusCode());assertEquals(1,records(http.body(listing).get("refs")).size());var image=binaryGet(teacher,productionAsset(ack));assertEquals(404,image.statusCode(),new String(image.body()));readHeaders(image);assertEquals(map("code","not_found"),object(json(image.body())));
  assertEquals("succeeded",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection",String.class));var receipt=http.post(s.run.active().client(),"/api/interval-evidence/receipt",StudyIntervalEvidenceService.commandFor(s.permit));assertEquals(ack,http.body(receipt).get("ack"));support.rawZero();
 }
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 void productionExpiredAssetReturns410UsingOriginalFirstServerExpiryWithoutChangingSuccessQuota()throws Exception {
  // Seven-day expiry gets a disposable application context; never rewind a live login limiter.
  long previousOffset=clock.offset;
  try {
   var s=selected(4);var stored=upload(s,s.permit,true,IMAGE);var ack=ack(stored);assignedTeacher();clock.advanceTo(ms(ack.get("serverExpiresAt")));var teacher=http.login("teacher");futureTeacherSession();
   var listing=http.send(teacher,"GET",productionRoot(),null,null,null);assertEquals(200,listing.statusCode(),listing.body());assertEquals(ack.get("serverExpiresAt"),records(http.body(listing).get("refs")).getFirst().get("expiresAt"));futureTeacherSession();
   var expired=binaryGet(teacher,productionAsset(ack));assertEquals(410,expired.statusCode(),new String(expired.body()));assertEquals(map("code","expired"),object(json(expired.body())));readHeaders(expired);assertEquals("succeeded",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection",String.class));support.rawZero();
  } finally {clock.offset=previousOffset;}
 }
 @Test void productionImageUsesGenuineConcurrentReadBoundaryAndFinalDirectoryProofThenDeniesMidReadRevocation()throws Exception {
  var s=selected(4);var stored=upload(s,s.permit,true,IMAGE);var ack=ack(stored);var teacher=assignedTeacher();clearInvocations(transactions);
  AFTER_READ.set(()->jdbc.update("UPDATE rhv_directory_version SET revision=revision+1"));var image=binaryGet(teacher,productionAsset(ack));assertEquals(200,image.statusCode(),new String(image.body()));assertArrayEquals(IMAGE,image.body());assertEquals("directory-v2",image.headers().firstValue("X-RHV-Directory-Version").orElseThrow());
  verify(transactions,atLeast(3)).executeConcurrent(any(AccountPrincipal.class),any(HttpSession.class),eq("evidence.read"),eq("facility"),eq("student"),any());verify(transactions,never()).execute(any(AccountPrincipal.class),any(HttpSession.class),eq("evidence.read"),anyString(),anyString(),any());
  AFTER_READ.set(()->jdbc.update("UPDATE rhv_teacher_assignment SET valid_until=? WHERE assignment_id='assignment'",Timestamp.from(clock.instant().minusMillis(1))));var denied=binaryGet(teacher,productionAsset(ack));assertEquals(403,denied.statusCode(),new String(denied.body()));assertEquals(map("code","forbidden"),object(json(denied.body())));support.rawZero();
 }
 @Test void productionReadBudgetCoversMetadataAndHoldsImageSlotThroughActualResponseWriter()throws Exception {
  var s=selected(4);var stored=upload(s,s.permit,true,IMAGE);var ack=ack(stored);var teacher=assignedTeacher();var admin=admin();
  var writerEntered=new CountDownLatch(1);var writerContinue=new CountDownLatch(1);var metadataEntered=new CountDownLatch(1);var metadataContinue=new CountDownLatch(1);var executor=Executors.newFixedThreadPool(3);
  BEFORE_RESPONSE_WRITE.set(()->{writerEntered.countDown();try{if(!writerContinue.await(10,TimeUnit.SECONDS))throw new IllegalStateException("fixture_writer_timeout");}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("fixture_interrupted");}});
  try {
   var first=executor.submit(()->binaryGet(teacher,productionAsset(ack)));assertTrue(writerEntered.await(5,TimeUnit.SECONDS));
   doAnswer(invocation->{var ctx=(SessionBoundTransactions.Context)invocation.getArgument(0);if(ctx.authorization().accountId().equals("admin")){metadataEntered.countDown();assertTrue(metadataContinue.await(5,TimeUnit.SECONDS));}return invocation.callRealMethod();}).when(evidenceService).selections(any(SessionBoundTransactions.Context.class),eq("facility"),eq("student"),anyString());
   var second=executor.submit(()->http.send(admin,"GET",productionRoot(),null,null,null));assertTrue(metadataEntered.await(5,TimeUnit.SECONDS));
   // The real asset read must coexist with this other session's live metadata SHARE transaction; X would block.
   var concurrentAsset=executor.submit(()->http.send(teacher,"GET","/api/fixture/interval-evidence/"+ack.get("assetId")+"/selected-evidence/"+digest(IMAGE),null,null,null));assertEquals(200,concurrentAsset.get(2,TimeUnit.SECONDS).statusCode());
   var overloaded=http.send(teacher,"GET",productionRoot(),null,null,null);assertEquals(503,overloaded.statusCode(),overloaded.body());assertEquals(map("code","dependency_failure"),http.body(overloaded));readHeaders(overloaded);
   metadataContinue.countDown();assertEquals(200,second.get(5,TimeUnit.SECONDS).statusCode());assertEquals(200,http.send(teacher,"GET",productionRoot(),null,null,null).statusCode());
   writerContinue.countDown();assertEquals(200,first.get(5,TimeUnit.SECONDS).statusCode());assertEquals(200,http.send(teacher,"GET",productionRoot(),null,null,null).statusCode());
  } finally {writerContinue.countDown();metadataContinue.countDown();executor.shutdownNow();}
 }

 @Test void productionImageByteBudgetRejectsBeforeFileReadAndTransientStorageFailureIs503WithoutSlotLeak()throws Exception {
  var s=selected(4);var stored=upload(s,s.permit,true,IMAGE);var ack=ack(stored);var teacher=assignedTeacher();String asset=(String)ack.get("assetId");
  var original=jdbc.queryForMap("SELECT record_json,blob_json FROM rhv_evidence_asset WHERE asset_id=?",asset);
  jdbc.update("UPDATE rhv_evidence_asset SET record_json=JSON_SET(record_json,'$.byteSize',4097),blob_json=JSON_SET(blob_json,'$.byteSize',4097) WHERE asset_id=?",asset);
  READ_OPENS.set(0);var overBudget=binaryGet(teacher,productionAsset(ack));assertEquals(503,overBudget.statusCode(),new String(overBudget.body()));assertEquals(0,READ_OPENS.get());readHeaders(overBudget);
  jdbc.update("UPDATE rhv_evidence_asset SET record_json=?,blob_json=? WHERE asset_id=?",original.get("record_json"),original.get("blob_json"),asset);
  OPEN_FAILURE.set("storage_unavailable");var failed=binaryGet(teacher,productionAsset(ack));assertEquals(503,failed.statusCode(),new String(failed.body()));assertEquals(map("code","dependency_failure"),object(json(failed.body())));assertEquals(1,READ_OPENS.get());
  assertEquals(200,binaryGet(teacher,productionAsset(ack)).statusCode());assertEquals(2,READ_OPENS.get());assertEquals("succeeded",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection",String.class));support.rawZero();
 }

 // These fixtures configure a real internal job grant and use the production source adapter/history.
 // They never fabricate report rows, source manifests, capture rows or SessionBoundTransactions contexts.
 record ReportFixture(Selected selected,CaptureClockHttpIntegrationTest.Client teacher,CaptureClockHttpIntegrationTest.Client admin,ReportInputConfiguration configuration,MysqlBoundedReportStore store){}
 ReportFixture reportFixture()throws Exception {return reportFixture(IMAGE);}
 ReportFixture reportFixture(byte[] image)throws Exception {
  var configuration=new StudyIntervalPolicyRegistry(encode(registry())).forPeriod(StudyIntervalHttpMysqlTest.period()).report();
  clock.advanceTo(ms(configuration.schedule().get("firstDataCutoff"))-120000);
  var selected=selected(4,image);var teacher=assignedTeacher();var admin=admin();
  var configured=new ReportJobRegistry("interval-evidence-report-fixture-v1",List.of(map("jobId","interval-report-evidence-fixture","facilityId","facility","serviceDate",StudyIntervalHttpMysqlTest.DATE.toString(),"policyHash",configuration.policyHash(),"validFrom",configuration.period().get("start"),"validUntil",iso(ms(configuration.period().get("end"))+86400000))));
  var jobs=new ReportJobTransactions(jdbc,transactionManager,clock,()->configured);
  jobs.execute("facility",StudyIntervalHttpMysqlTest.DATE.toString(),ctx->{new MysqlRosterHistoryRepository(jdbc).anchorForJob(ctx);return null;});
  var sources=new MysqlBoundedReportSources(jdbc,observations,intervals,new MysqlBoundedRosterHistory(jdbc,new MysqlBoundedRosterHistory.Limits(100,1000000,8000000,1000)),planEvents,new MysqlObservationRepository.BatchLimits(100,100,1000),(String)configuration.period().get("start"));
  var store=new MysqlBoundedReportStore(jdbc,jobs,sources,new BoundedReportPorts.Limits(2,10,2000000,2,5,60000));
  clock.advanceTo(ms(configuration.schedule().get("firstDataCutoff")));
  assertEquals("published",new BoundedReportPublication(store).run(new BoundedReportPorts.Request("interval-report-evidence-fixture",configuration,"first_22"),30).get("status"));
  var fixture=new ReportFixture(selected,teacher,admin,configuration,store);
  assertEquals("interval-v1",object(reportDocument("student",1)).get("sourceKind"));
  assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student",Integer.class));
  return fixture;
 }
 Map<String,Object> reportDocument(String student,long revision){return object(json(jdbc.queryForObject("SELECT record_json FROM rhv_report_student WHERE student_id=? AND revision=?",String.class,student,revision)));}
 Map<String,Object> reportTarget(String student,long revision){return object(reportDocument(student,revision).get("target"));}
 String reportRoot(Map<String,Object> target){return "/api/reports/"+target.get("facilityId")+"/"+target.get("serviceDate")+"/students/"+target.get("studentId")+"/"+target.get("reportId")+"/revisions/"+target.get("revision")+"/evidence";}
 String reportList(Map<String,Object> target){return reportRoot(target)+"?facilityRevision="+target.get("facilityRevision");}
 String reportAsset(Map<String,Object> target,Map<String,Object> ref){return reportRoot(target)+"/assets/"+ref.get("assetId")+"?facilityRevision="+target.get("facilityRevision")+"&evidenceId="+ref.get("evidenceId")+"&contentHash="+ref.get("contentHash");}
 Map<String,Object> reportListing(CaptureClockHttpIntegrationTest.Client client,Map<String,Object> target)throws Exception {
  var response=http.send(client,"GET",reportList(target),null,null,null);assertEquals(200,response.statusCode(),response.body());readHeaders(response);var body=http.body(response);assertEquals(canonical(target),canonical(body.get("target")));assertEquals(body.get("directoryVersion"),response.headers().firstValue("X-RHV-Directory-Version").orElseThrow());return body;
 }
 String confirmation(Map<String,Object> target){return "/api/reports/"+target.get("facilityId")+"/students/"+target.get("studentId")+"/"+target.get("reportId")+"/revisions/"+target.get("revision")+"/confirmation";}
 Selected changedSource(Selected old,byte[] bytes)throws Exception {
  var batch=StudyIntervalHttpMysqlTest.mutable(old.batch);batch.put("batchId","batch-evidence-corrected");batch.put("revision",2);batch.put("previousRevisionHash",StudyIntervalWire.contentHash(old.batch));
  long code=java.util.stream.LongStream.range(0,243).filter(n->{var f=StudyIntervalWire.factors(n);return Objects.equals(f.get("person_visible"),"yes")&&Objects.equals(f.get("phone_interaction"),"no")&&Objects.equals(f.get("reading_or_writing"),"no")&&Objects.equals(f.get("head_down"),"yes")&&Objects.equals(f.get("desk_resting"),"yes");}).findFirst().orElseThrow();
  records(batch.get("runs")).getFirst().put("code",code);batch.put("summary",IntervalEvidenceFixtureSummary.summarize(batch,records(batch.get("runs"))));String reason="desk_resting_observed";
  batch.put("candidates",List.of(map("captureId","corrected-capture","evidenceId","corrected-evidence","contentHash",digest(bytes),"mimeType","image/jpeg","byteSize",bytes.length,"capturedAt",object(batch.get("window")).get("start"),"reason",reason,"episodeKey",StudyIntervalAggregation.episodeKey(object(batch.get("scope")),reason,0))));batch=StudyIntervalWire.batch(batch);
  var received=support.post(old.run,"/api/study-intervals",batch);assertEquals(201,received.statusCode(),received.body());
  var selection=map("schemaVersion",1,"scope",pick(object(batch.get("scope")),"facilityId","studentId","deviceId"),"source",pick(object(http.body(received).get("receipt")),"intervalId","revision","batchId","contentHash"),"evidenceId","corrected-evidence");
  var selected=http.post(old.run.active().client(),"/api/interval-evidence/select",selection);assertEquals(200,selected.statusCode(),selected.body());return new Selected(old.run,batch,selection,object(http.body(selected).get("permit")));
 }
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 void reportFrozenManifestKeepsOldPhotoBindingAndConfirmationWhenLateAssetAndChanged02Arrive()throws Exception {
  long previousOffset=clock.offset;
  try {
   var f=reportFixture();var oldTarget=reportTarget("student",1);String oldDocument=canonical(reportDocument("student",1));
   assertEquals(List.of(),reportListing(f.teacher,oldTarget).get("refs"));
   var confirmed=http.send(f.teacher,"POST",confirmation(oldTarget),null,http.csrf(f.teacher),null);assertEquals(200,confirmed.statusCode(),confirmed.body());String originalConfirmation=canonical(http.body(confirmed));
   var firstUpload=upload(f.selected,f.selected.permit,true,IMAGE);assertEquals(200,firstUpload.statusCode(),new String(firstUpload.body()));var firstAck=ack(firstUpload);
   var oldRefs=records(reportListing(f.teacher,oldTarget).get("refs"));assertEquals(1,oldRefs.size());var oldRef=oldRefs.getFirst();assertEquals(firstAck.get("serverExpiresAt"),oldRef.get("expiresAt"));assertArrayEquals(IMAGE,binaryGet(f.teacher,reportAsset(oldTarget,oldRef)).body());
   assertEquals(oldDocument,canonical(reportDocument("student",1)));assertEquals(originalConfirmation,canonical(http.body(http.send(f.teacher,"GET",confirmation(oldTarget),null,null,null))));
   byte[] secondImage={(byte)255,(byte)216,(byte)255,0,(byte)255,(byte)217};var changed=changedSource(f.selected,secondImage);var secondUpload=upload(changed,changed.permit,true,secondImage);assertEquals(200,secondUpload.statusCode(),new String(secondUpload.body()));
   assertEquals(2,records(http.body(http.send(f.teacher,"GET",productionRoot(),null,null,null)).get("refs")).size());assertEquals(canonical(oldRefs),canonical(reportListing(f.teacher,oldTarget).get("refs")));
   var secondAck=ack(secondUpload);var secondRef=map("assetId",secondAck.get("assetId"),"evidenceId","corrected-evidence","contentHash",digest(secondImage));assertEquals(404,binaryGet(f.teacher,reportAsset(oldTarget,secondRef)).statusCode());
   clock.advanceTo(ms(f.configuration.schedule().get("supplementDataCutoff")));
   assertEquals("published",new BoundedReportPublication(f.store).run(new BoundedReportPorts.Request("interval-report-evidence-fixture",f.configuration,"supplement_02"),30).get("status"));
   var newTarget=reportTarget("student",2);assertNotEquals(oldTarget.get("facilityRevision"),newTarget.get("facilityRevision"));var newRefs=records(reportListing(f.teacher,newTarget).get("refs"));assertEquals(1,newRefs.size());assertEquals(secondAck.get("assetId"),newRefs.getFirst().get("assetId"));assertArrayEquals(secondImage,binaryGet(f.teacher,reportAsset(newTarget,newRefs.getFirst())).body());
   assertEquals(404,binaryGet(f.teacher,reportAsset(newTarget,oldRef)).statusCode());assertEquals(canonical(oldRefs),canonical(reportListing(f.teacher,oldTarget).get("refs")));assertEquals(oldDocument,canonical(reportDocument("student",1)));assertEquals(originalConfirmation,canonical(http.body(http.send(f.teacher,"GET",confirmation(oldTarget),null,null,null))));support.rawZero();
  } finally {clock.offset=previousOffset;}
 }
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 void reportFullTargetQueriesCurrentAuthorityAndLegacyMappingAreIndependentAndFailClosed()throws Exception {
  long previousOffset=clock.offset;
  try {
   var f=reportFixture();var stored=upload(f.selected,f.selected.permit,true,IMAGE);assertEquals(200,stored.statusCode());var target=reportTarget("student",1);var ref=records(reportListing(f.teacher,target).get("refs")).getFirst();
   assertEquals(401,http.send(http.client(),"GET",reportList(target),null,null,null).statusCode());assertEquals(403,http.send(f.selected.run.active().client(),"GET",reportList(target),null,null,null).statusCode());
   assertEquals(List.of(),reportListing(f.admin,reportTarget("other",1)).get("refs"));assertEquals(403,http.send(f.teacher,"GET",reportList(reportTarget("other",1)),null,null,null).statusCode());
   var wrong=StudyIntervalHttpMysqlTest.mutable(target);wrong.put("facilityRevision",2);assertEquals(404,http.send(f.teacher,"GET",reportList(wrong),null,null,null).statusCode());
   wrong=StudyIntervalHttpMysqlTest.mutable(target);String foreignDate=StudyIntervalHttpMysqlTest.DATE.plusDays(1).toString();wrong.put("serviceDate",foreignDate);wrong.put("reportId",BoundedReportPreparation.reportId("facility",foreignDate,"student"));assertEquals(404,binaryGet(f.teacher,reportAsset(wrong,ref)).statusCode());
   assertEquals(404,binaryGet(f.admin,reportAsset(reportTarget("other",1),ref)).statusCode());assertEquals(404,binaryGet(f.teacher,reportAsset(target,ref).replace(digest(IMAGE),"a".repeat(64))).statusCode());
   for(String route:List.of(reportRoot(target),reportList(target)+"&x=1",reportList(target)+"&facilityRevision=1",reportRoot(target)+"?facilityRevision=0",reportAsset(target,ref)+"&x=1",reportAsset(target,ref)+"&evidenceId=selected-evidence")){var bad=http.send(f.teacher,"GET",route,null,null,null);assertEquals(400,bad.statusCode(),route+" "+bad.body());readHeaders(bad);}
   clearInvocations(legacyEvidenceController);String rawAssets=reportRoot(target)+"/assets/"+digest(IMAGE),rawOther=reportRoot(target)+"/legacy-evidence/"+digest(IMAGE);
   // Dispatch proof only: the legacy full-JSON reader rejects these bounded documents as 503.
   // No legacy raw byte success is claimed by this deliberately incompatible report fixture.
   for(String oldRoute:List.of(rawAssets,rawOther)){var old=http.send(f.teacher,"GET",oldRoute,null,null,null);assertEquals(503,old.statusCode(),old.body());assertEquals(map("code","dependency_failure"),http.body(old));readHeaders(old);}
   verify(legacyEvidenceController).read(any(),any(),eq("facility"),eq(StudyIntervalHttpMysqlTest.DATE.toString()),eq("student"),eq((String)target.get("reportId")),eq("1"),eq("assets"),eq(digest(IMAGE)));
   verify(legacyEvidenceController).read(any(),any(),eq("facility"),eq(StudyIntervalHttpMysqlTest.DATE.toString()),eq("student"),eq((String)target.get("reportId")),eq("1"),eq("legacy-evidence"),eq(digest(IMAGE)));
   clearInvocations(transactions);AFTER_READ.set(()->jdbc.update("UPDATE rhv_directory_version SET revision=revision+1"));var image=binaryGet(f.teacher,reportAsset(target,ref));assertEquals(200,image.statusCode(),new String(image.body()));assertEquals("directory-v2",image.headers().firstValue("X-RHV-Directory-Version").orElseThrow());
   verify(transactions,atLeast(2)).executeConcurrent(any(AccountPrincipal.class),any(HttpSession.class),eq("evidence.read"),eq("facility"),eq("student"),any());verify(transactions,atLeast(4)).executeConcurrent(any(AccountPrincipal.class),any(HttpSession.class),eq("report.read"),eq("facility"),eq("student"),any());
   AFTER_READ.set(()->jdbc.update("UPDATE rhv_teacher_assignment SET valid_until=? WHERE assignment_id='assignment'",Timestamp.from(clock.instant().minusMillis(1))));assertEquals(403,binaryGet(f.teacher,reportAsset(target,ref)).statusCode());assertEquals(403,http.send(f.teacher,"GET",reportList(target),null,null,null).statusCode());support.rawZero();
  } finally {clock.offset=previousOffset;}
 }
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 void reportImageSharesPreReportReadBudgetThroughWriterAndSevenDayExpiryNeverChangesPublishedJson()throws Exception {
  long previousOffset=clock.offset;
  try {
   var f=reportFixture();var stored=upload(f.selected,f.selected.permit,true,IMAGE);assertEquals(200,stored.statusCode());var ack=ack(stored);var target=reportTarget("student",1);var ref=records(reportListing(f.teacher,target).get("refs")).getFirst();String published=canonical(reportDocument("student",1));
   var writerEntered=new CountDownLatch(1);var writerContinue=new CountDownLatch(1);var metadataEntered=new CountDownLatch(1);var metadataContinue=new CountDownLatch(1);var executor=Executors.newFixedThreadPool(2);
   BEFORE_RESPONSE_WRITE.set(()->{writerEntered.countDown();try{assertTrue(writerContinue.await(10,TimeUnit.SECONDS));}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}});
   try {
    var first=executor.submit(()->binaryGet(f.teacher,reportAsset(target,ref)));assertTrue(writerEntered.await(5,TimeUnit.SECONDS));
    doAnswer(invocation->{var ctx=(SessionBoundTransactions.Context)invocation.getArgument(0);if(ctx.authorization().accountId().equals("admin")){metadataEntered.countDown();assertTrue(metadataContinue.await(5,TimeUnit.SECONDS));}return invocation.callRealMethod();}).when(evidenceService).selections(any(SessionBoundTransactions.Context.class),eq("facility"),eq("student"),anyString());
    var second=executor.submit(()->http.send(f.admin,"GET",productionRoot(),null,null,null));assertTrue(metadataEntered.await(5,TimeUnit.SECONDS));
    var third=http.send(f.teacher,"GET",reportList(target),null,null,null);assertEquals(503,third.statusCode(),third.body());assertEquals(map("code","dependency_failure"),http.body(third));readHeaders(third);
    metadataContinue.countDown();assertEquals(200,second.get(5,TimeUnit.SECONDS).statusCode());assertEquals(200,http.send(f.teacher,"GET",reportList(target),null,null,null).statusCode());writerContinue.countDown();assertEquals(200,first.get(5,TimeUnit.SECONDS).statusCode());
   } finally {writerContinue.countDown();metadataContinue.countDown();executor.shutdownNow();}
   clock.advanceTo(ms(ack.get("serverExpiresAt")));var teacher=http.login("teacher");futureTeacherSession();assertEquals(canonical(List.of(ref)),canonical(reportListing(teacher,target).get("refs")));futureTeacherSession();
   var expired=binaryGet(teacher,reportAsset(target,ref));assertEquals(410,expired.statusCode(),new String(expired.body()));assertEquals(map("code","expired"),object(json(expired.body())));readHeaders(expired);assertEquals(published,canonical(reportDocument("student",1)));assertEquals("succeeded",jdbc.queryForObject("SELECT state FROM rhv_interval_evidence_selection",String.class));support.rawZero();
  } finally {clock.offset=previousOffset;}
 }
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 void sameCandidateCorrectionReusesOriginalSuccessfulAssetOnlyWithinVerifiedFrozenIntervalLineage()throws Exception {
  long previousOffset=clock.offset;
  try {
   var f=reportFixture();var firstUpload=upload(f.selected,f.selected.permit,true,IMAGE);assertEquals(200,firstUpload.statusCode());var originalAck=ack(firstUpload);var firstTarget=reportTarget("student",1);String originalDocument=canonical(reportDocument("student",1));var originalRefs=records(reportListing(f.teacher,firstTarget).get("refs"));
   var confirmed=http.send(f.teacher,"POST",confirmation(firstTarget),null,http.csrf(f.teacher),null);assertEquals(200,confirmed.statusCode(),confirmed.body());String originalConfirmation=canonical(http.body(confirmed));
   var correction=StudyIntervalHttpMysqlTest.mutable(f.selected.batch);correction.put("batchId","batch-same-candidate-r2");correction.put("revision",2);correction.put("previousRevisionHash",StudyIntervalWire.contentHash(f.selected.batch));
   long code=java.util.stream.LongStream.range(0,243).filter(n->{var factors=StudyIntervalWire.factors(n);return Objects.equals(factors.get("person_visible"),"yes")&&Objects.equals(factors.get("phone_interaction"),"yes")&&Objects.equals(factors.get("reading_or_writing"),"no")&&Objects.equals(factors.get("head_down"),"yes")&&Objects.equals(factors.get("desk_resting"),"no");}).findFirst().orElseThrow();records(correction.get("runs")).getFirst().put("code",code);correction.put("summary",IntervalEvidenceFixtureSummary.summarize(correction,records(correction.get("runs"))));correction=StudyIntervalWire.batch(correction);
   assertEquals(canonical(f.selected.batch.get("candidates")),canonical(correction.get("candidates")));var accepted=support.post(f.selected.run,"/api/study-intervals",correction);assertEquals(201,accepted.statusCode(),accepted.body());
   var selection=StudyIntervalHttpMysqlTest.mutable(f.selected.selection);selection.put("source",pick(object(http.body(accepted).get("receipt")),"intervalId","revision","batchId","contentHash"));var reused=http.post(f.selected.run.active().client(),"/api/interval-evidence/select",selection);assertEquals(200,reused.statusCode(),reused.body());assertEquals("stored",http.body(reused).get("status"));assertEquals(canonical(originalAck),canonical(http.body(reused).get("ack")));assertEquals(1,support.rows("rhv_evidence_asset"));assertEquals(1,support.rows("rhv_interval_evidence_selection"));
   clock.advanceTo(ms(f.configuration.schedule().get("supplementDataCutoff")));assertEquals("published",new BoundedReportPublication(f.store).run(new BoundedReportPorts.Request("interval-report-evidence-fixture",f.configuration,"supplement_02"),30).get("status"));var correctedTarget=reportTarget("student",2);
   // Red before the fix: source r2 legitimately froze the identical candidate, while asset ACK remains r1.
   assertEquals(canonical(originalRefs),canonical(reportListing(f.teacher,correctedTarget).get("refs")));var ref=originalRefs.getFirst();var bytes=binaryGet(f.teacher,reportAsset(correctedTarget,ref));assertEquals(200,bytes.statusCode(),new String(bytes.body()));assertArrayEquals(IMAGE,bytes.body());assertEquals(originalAck.get("serverExpiresAt"),ref.get("expiresAt"));
   assertEquals(canonical(originalRefs),canonical(reportListing(f.teacher,firstTarget).get("refs")));assertEquals(originalDocument,canonical(reportDocument("student",1)));assertEquals(originalConfirmation,canonical(http.body(http.send(f.teacher,"GET",confirmation(firstTarget),null,null,null))));assertEquals(1,support.rows("rhv_report_confirmation"));
   var boundedJdbc=spy(jdbc);
   doAnswer(call->new IntervalEvidenceLineageReader(boundedJdbc,500,8000000,10).compatible(call.getArgument(0),call.getArgument(1),call.getArgument(2))).when(lineageReader).compatible(any(),anyMap(),anyList());
   assertEquals(canonical(originalRefs),canonical(reportListing(f.teacher,correctedTarget).get("refs")));
   var queries=mockingDetails(boundedJdbc).getInvocations().stream().filter(call->call.getMethod().getName().equals("queryForList")).map(call->(String)call.getArgument(0)).toList();assertEquals(3,queries.size());assertTrue(queries.getLast().startsWith("SELECT row_id,canonical_bytes,content_hash,packed_payload"));
   clearInvocations(boundedJdbc);doAnswer(call->new IntervalEvidenceLineageReader(boundedJdbc,1,8000000,10).compatible(call.getArgument(0),call.getArgument(1),call.getArgument(2))).when(lineageReader).compatible(any(),anyMap(),anyList());
   var tooMany=http.send(f.teacher,"GET",reportList(correctedTarget),null,null,null);assertEquals(503,tooMany.statusCode(),tooMany.body());assertTrue(mockingDetails(boundedJdbc).getInvocations().stream().noneMatch(call->call.getMethod().getName().equals("queryForList")),"row limit must fail before even metadata IO");
   clearInvocations(boundedJdbc);doAnswer(call->new IntervalEvidenceLineageReader(boundedJdbc,500,1,10).compatible(call.getArgument(0),call.getArgument(1),call.getArgument(2))).when(lineageReader).compatible(any(),anyMap(),anyList());
   var tooLarge=http.send(f.teacher,"GET",reportList(correctedTarget),null,null,null);assertEquals(503,tooLarge.statusCode(),tooLarge.body());var byteQueries=mockingDetails(boundedJdbc).getInvocations().stream().filter(call->call.getMethod().getName().equals("queryForList")).map(call->(String)call.getArgument(0)).toList();assertEquals(2,byteQueries.size());assertTrue(byteQueries.stream().noneMatch(sql->sql.startsWith("SELECT row_id,canonical_bytes,content_hash,packed_payload")),"aggregate byte limit must precede payload IO");
   doCallRealMethod().when(lineageReader).compatible(any(),anyMap(),anyList());
   jdbc.update("UPDATE rhv_study_interval_revision SET account_id='other' WHERE interval_revision=1");var wrongOwner=http.send(f.teacher,"GET",reportList(correctedTarget),null,null,null);assertEquals(503,wrongOwner.statusCode(),wrongOwner.body());jdbc.update("UPDATE rhv_study_interval_revision SET account_id='student' WHERE interval_revision=1");
   var originalMetadata=jdbc.queryForMap("SELECT canonical_bytes FROM rhv_study_interval_revision WHERE interval_revision=1");jdbc.update("UPDATE rhv_study_interval_revision SET canonical_bytes=? WHERE interval_revision=1",StudyIntervalWire.MAX_BYTES);var oversized=http.send(f.teacher,"GET",reportList(correctedTarget),null,null,null);assertEquals(503,oversized.statusCode(),oversized.body());jdbc.update("UPDATE rhv_study_interval_revision SET canonical_bytes=? WHERE interval_revision=1",originalMetadata.get("canonical_bytes"));
   assertEquals(canonical(originalRefs),canonical(reportListing(f.teacher,correctedTarget).get("refs")));assertEquals(1,support.rows("rhv_evidence_asset"));assertEquals(1,support.rows("rhv_interval_evidence_selection"));support.rawZero();
  } finally {clock.offset=previousOffset;}
 }
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 void successfulPhotoFirstSelectedFromR2CannotFlowBackIntoOlderR1EvenWithIdenticalCandidate()throws Exception {
  long previousOffset=clock.offset;
  try {
   var f=reportFixture();var oldTarget=reportTarget("student",1);String oldDocument=canonical(reportDocument("student",1));
   assertEquals(200,http.post(f.selected.run.active().client(),"/api/interval-evidence/release",StudyIntervalEvidenceService.commandFor(f.selected.permit)).statusCode());
   var next=StudyIntervalHttpMysqlTest.mutable(f.selected.batch);next.put("batchId","batch-future-candidate-r2");next.put("revision",2);next.put("previousRevisionHash",StudyIntervalWire.contentHash(f.selected.batch));
   // A normal semantic correction with the exact same candidate; no local quality bypass.
   records(next.get("runs")).getFirst().put("code",java.util.stream.LongStream.range(0,243).filter(n->{var factors=StudyIntervalWire.factors(n);return Objects.equals(factors.get("person_visible"),"yes")&&Objects.equals(factors.get("phone_interaction"),"yes")&&Objects.equals(factors.get("head_down"),"yes")&&Objects.equals(factors.get("reading_or_writing"),"no")&&Objects.equals(factors.get("desk_resting"),"no");}).findFirst().orElseThrow());next.put("summary",IntervalEvidenceFixtureSummary.summarize(next,records(next.get("runs"))));next=StudyIntervalWire.batch(next);var accepted=support.post(f.selected.run,"/api/study-intervals",next);assertEquals(201,accepted.statusCode(),accepted.body());
   var selection=StudyIntervalHttpMysqlTest.mutable(f.selected.selection);selection.put("source",pick(object(http.body(accepted).get("receipt")),"intervalId","revision","batchId","contentHash"));var chosen=http.post(f.selected.run.active().client(),"/api/interval-evidence/select",selection);assertEquals(200,chosen.statusCode(),chosen.body());assertEquals("permitted",http.body(chosen).get("status"));var selected=new Selected(f.selected.run,next,selection,object(http.body(chosen).get("permit")));var stored=upload(selected,selected.permit,true,IMAGE);assertEquals(200,stored.statusCode());var original=ack(stored);
   assertEquals(List.of(),reportListing(f.teacher,oldTarget).get("refs"));var identity=map("assetId",original.get("assetId"),"evidenceId","selected-evidence","contentHash",digest(IMAGE));assertEquals(404,binaryGet(f.teacher,reportAsset(oldTarget,identity)).statusCode());
   clock.advanceTo(ms(f.configuration.schedule().get("supplementDataCutoff")));assertEquals("published",new BoundedReportPublication(f.store).run(new BoundedReportPorts.Request("interval-report-evidence-fixture",f.configuration,"supplement_02"),30).get("status"));var target=reportTarget("student",2);var refs=records(reportListing(f.teacher,target).get("refs"));assertEquals(1,refs.size());assertEquals(original.get("assetId"),refs.getFirst().get("assetId"));assertEquals(200,binaryGet(f.teacher,reportAsset(target,refs.getFirst())).statusCode());assertEquals(List.of(),reportListing(f.teacher,oldTarget).get("refs"));assertEquals(oldDocument,canonical(reportDocument("student",1)));support.rawZero();
  } finally {clock.offset=previousOffset;}
 }
 /** Opt-in native App/module boundary. Camera/model accuracy and OS folder picker are explicitly excluded. */
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RHV_INTERVAL_EVIDENCE_CHROME",matches="1")
 void nativeChromeDisplaysLateExactReportPhotosAndRecoversNativeJournalBeforeJournaledRevocation()throws Exception {
  long previousOffset=clock.offset;Process process=null;
  try {
   byte[] imageA=syntheticJpeg(0x2468a8,"SYNTH A"),imageB=syntheticJpeg(0xb86824,"SYNTH B");assertNotEquals(digest(imageA),digest(imageB));assertTrue(imageA.length<=4096&&imageB.length<=4096);
   var f=reportFixture(imageA);var targetA=reportTarget("student",1);String originalDocument=canonical(reportDocument("student",1));
   var output=Path.of(Objects.requireNonNull(System.getenv("RHV_INTERVAL_EVIDENCE_CHROME_OUTPUT"))).toAbsolutePath().normalize();Files.createDirectories(output);
   for(String file:List.of("asset-a-stored","source-b.json","asset-b-stored","second-published.json","revoke-request","revoke-complete","result.json"))Files.deleteIfExists(output.resolve(file));
   Files.writeString(output.resolve("fixture.json"),encode(map("schemaVersion",1,"day",StudyIntervalHttpMysqlTest.DATE.toString(),"targetA",targetA,"sourceA",nativeSource(f.selected,imageA),"scope","Explicit synthetic JPEG and compact observations; genuine actual intake/history/publication; no camera, inference accuracy or OS folder picker claim")));
   var repo=Path.of("..").toAbsolutePath().normalize();var builder=new ProcessBuilder(Objects.requireNonNull(System.getenv("RHV_CHROME_NODE")),repo.resolve("backend/src/test/browser/interval-evidence-chrome.mjs").toString(),repo.resolve("frontend").toString(),Integer.toString(port),output.toString());
   builder.environment().put("RHV_BROWSER_FIXTURE_PASSWORD",CaptureClockHttpIntegrationTest.PASSWORD);
   // Only the genuine test login's ephemeral session is reused for production student module requests.
   // Session cookie values are never written to fixture/result/log files or returned by the probe.
   var cookies=f.selected.run.active().client().cookies().getCookieStore().getCookies().stream().map(c->map("name",c.getName(),"value",c.getValue(),"httpOnly",c.isHttpOnly())).toList();assertFalse(cookies.isEmpty());builder.environment().put("RHV_BROWSER_FIXTURE_COOKIES",encode(cookies));
   builder.redirectErrorStream(true).redirectOutput(output.resolve("process.log").toFile());process=builder.start();boolean a=false,b=false,revoked=false;String originalConfirmation=null;long deadline=System.nanoTime()+Duration.ofMinutes(4).toNanos();
   while(process.isAlive()&&System.nanoTime()<deadline){
    if(!a&&Files.exists(output.resolve("asset-a-stored"))){
     assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded'",Integer.class));assertEquals(originalDocument,canonical(reportDocument("student",1)));originalConfirmation=canonical(jdbc.queryForMap("SELECT confirmation_id,confirmed_at_ms FROM rhv_report_confirmation WHERE report_id=? AND report_revision=1",targetA.get("reportId")));
     var sourceB=changedSource(f.selected,imageB);nativeControl(output,"source-b.json",nativeSource(sourceB,imageB));a=true;
    }
    if(a&&!b&&Files.exists(output.resolve("asset-b-stored"))){
     assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded'",Integer.class));assertEquals(originalDocument,canonical(reportDocument("student",1)));assertEquals(originalConfirmation,canonical(jdbc.queryForMap("SELECT confirmation_id,confirmed_at_ms FROM rhv_report_confirmation WHERE report_id=? AND report_revision=1",targetA.get("reportId"))));
     clock.advanceTo(ms(f.configuration.schedule().get("supplementDataCutoff")));assertEquals("published",new BoundedReportPublication(f.store).run(new BoundedReportPorts.Request("interval-report-evidence-fixture",f.configuration,"supplement_02"),30).get("status"));nativeControl(output,"second-published.json",map("targetB",reportTarget("student",2)));b=true;
    }
    if(b&&!revoked&&Files.exists(output.resolve("revoke-request"))){
     new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx->{long revision=jdbc.queryForObject("SELECT revision FROM rhv_directory_version WHERE singleton=1 FOR UPDATE",Long.class);var history=new MysqlRosterHistoryRepository(jdbc);history.beforeMutation(revision,clock.instant());assertEquals(1,jdbc.update("DELETE FROM rhv_teacher_assignment WHERE assignment_id='assignment'"));jdbc.update("UPDATE rhv_directory_version SET revision=revision+1 WHERE singleton=1");history.afterMutation(revision+1,clock.instant());});Files.writeString(output.resolve("revoke-complete"),"committed\n");revoked=true;
    }
    Thread.sleep(50);
   }
   assertFalse(process.isAlive(),"native Chrome evidence probe timed out");assertEquals(0,process.exitValue(),"Inspect native result.json/process.log");assertTrue(a&&b&&revoked);assertEquals("pass",object(json(Files.readString(output.resolve("result.json")))).get("status"));assertEquals(originalDocument,canonical(reportDocument("student",1)));assertEquals(originalConfirmation,canonical(jdbc.queryForMap("SELECT confirmation_id,confirmed_at_ms FROM rhv_report_confirmation WHERE report_id=? AND report_revision=1",targetA.get("reportId"))));assertEquals(1,support.rows("rhv_report_confirmation"));assertEquals(2,support.rows("rhv_study_interval_revision"));support.rawZero();
  } finally {
   if(process!=null&&process.isAlive()){process.descendants().forEach(ProcessHandle::destroy);process.destroy();if(!process.waitFor(5,TimeUnit.SECONDS)){process.descendants().forEach(ProcessHandle::destroyForcibly);process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);}}
   clock.offset=previousOffset;
  }
 }
 static void nativeControl(Path output,String name,Object value)throws Exception {var temp=output.resolve(name+".tmp");Files.writeString(temp,encode(value));Files.move(temp,output.resolve(name),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
 static byte[] syntheticJpeg(int rgb,String label)throws Exception {
  var image=new java.awt.image.BufferedImage(32,24,java.awt.image.BufferedImage.TYPE_INT_RGB);var graphics=image.createGraphics();try{graphics.setColor(new java.awt.Color(rgb));graphics.fillRect(0,0,32,24);graphics.setColor(java.awt.Color.WHITE);graphics.setFont(new java.awt.Font("Dialog",java.awt.Font.PLAIN,5));graphics.drawString(label,1,13);}finally{graphics.dispose();}
  var output=new java.io.ByteArrayOutputStream();assertTrue(javax.imageio.ImageIO.write(image,"jpeg",output));var bytes=output.toByteArray();assertNotNull(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes)));return bytes;
 }
 Map<String,Object> nativeSource(Selected selected,byte[] bytes)throws Exception {
  var duplicate=support.post(selected.run,"/api/study-intervals",selected.batch);assertEquals(200,duplicate.statusCode(),duplicate.body());var result=StudyIntervalWire.result(http.body(duplicate));assertEquals("duplicate",result.get("status"));var candidate=records(selected.batch.get("candidates")).getFirst();
  var capture=StudyIntervalHttpMysqlTest.mutable(support.rawCapture(selected.run,(String)candidate.get("captureId")));capture.put("capturedAt",candidate.get("capturedAt"));capture.put("imageRef",pick(candidate,"evidenceId","contentHash"));
  return map("batch",selected.batch,"summaryAck",result,"capture",capture,"base64",Base64.getEncoder().encodeToString(bytes),"now",iso(clock.instant().toEpochMilli()),"clockOffsetMs",clock.offset);
 }
 @Test void releasedMissingPreferredPhotoLetsActualAlternateUploadAndLaterTransientRetrySucceed()throws Exception {
  byte[] firstImage=syntheticJpeg(0x2875b6,"FIRST"),secondImage=syntheticJpeg(0xb67528,"SECOND");var run=support.run(80000);var batch=StudyIntervalHttpMysqlTest.mutable(support.batch(run,"fallback-candidates",run.anchor(),run.anchor()+80000));
  long code=java.util.stream.LongStream.range(0,243).filter(n->{var f=StudyIntervalWire.factors(n);return Objects.equals(f.get("person_visible"),"yes")&&Objects.equals(f.get("phone_interaction"),"yes")&&Objects.equals(f.get("reading_or_writing"),"no")&&Objects.equals(f.get("head_down"),"yes")&&Objects.equals(f.get("desk_resting"),"yes");}).findFirst().orElseThrow();records(batch.get("runs")).getFirst().put("code",code);batch.put("summary",IntervalEvidenceFixtureSummary.summarize(batch,records(batch.get("runs"))));
  var scope=object(batch.get("scope"));batch.put("candidates",List.of(map("captureId","fallback-first","evidenceId","fallback-first-image","contentHash",digest(firstImage),"capturedAt",iso(run.anchor()),"reason","phone_interaction_observed","episodeKey",StudyIntervalAggregation.episodeKey(scope,"phone_interaction_observed",0),"mimeType","image/jpeg","byteSize",firstImage.length),map("captureId","fallback-second","evidenceId","fallback-second-image","contentHash",digest(secondImage),"capturedAt",iso(run.anchor()+20000),"reason","desk_resting_observed","episodeKey",StudyIntervalAggregation.episodeKey(scope,"desk_resting_observed",0),"mimeType","image/jpeg","byteSize",secondImage.length)));batch=StudyIntervalWire.batch(batch);clock.advanceTo(run.anchor()+80100);
  var accepted=support.post(run,"/api/study-intervals",batch);assertEquals(201,accepted.statusCode(),accepted.body());String summaryAck=canonical(http.body(accepted));var firstSelection=map("schemaVersion",1,"scope",pick(scope,"facilityId","studentId","deviceId"),"source",pick(object(http.body(accepted).get("receipt")),"intervalId","revision","batchId","contentHash"),"evidenceId","fallback-first-image");var secondSelection=StudyIntervalHttpMysqlTest.mutable(firstSelection);secondSelection.put("evidenceId","fallback-second-image");
  var premature=http.post(run.active().client(),"/api/interval-evidence/select",secondSelection);assertEquals(409,premature.statusCode(),premature.body());assertEquals("other_candidate_preferred",http.body(premature).get("reason"));var granted=http.post(run.active().client(),"/api/interval-evidence/select",firstSelection);assertEquals(200,granted.statusCode(),granted.body());var firstPermit=object(http.body(granted).get("permit"));
  // Explicit synthetic client-side missing-file boundary; actual coordinator/OS picker is not claimed.
  var clientFolder=Files.createDirectory(root.resolve("client-fallback-"+UUID.randomUUID()));var clientFile=clientFolder.resolve("first.jpg");assertThrows(NoSuchFileException.class,()->Files.readAllBytes(clientFile));var released=http.post(run.active().client(),"/api/interval-evidence/release",StudyIntervalEvidenceService.commandFor(firstPermit));assertEquals(200,released.statusCode(),released.body());assertEquals("released",http.body(released).get("status"));
  var fallback=http.post(run.active().client(),"/api/interval-evidence/select",secondSelection);assertEquals(200,fallback.statusCode(),fallback.body());assertEquals("permitted",http.body(fallback).get("status"));var secondPermit=object(http.body(fallback).get("permit"));var storedB=upload(new Selected(run,batch,secondSelection,secondPermit),secondPermit,true,secondImage);assertEquals(200,storedB.statusCode(),new String(storedB.body()));var originalB=ack(storedB);
  // Reopen the actual HTTP transport using the same genuine authenticated/device cookies.
  var old=run.active();old.client().http().close();var reopened=new CaptureClockHttpIntegrationTest.Client(HttpClient.newBuilder().cookieHandler(old.client().cookies()).build(),old.client().cookies());var active=new CaptureClockHttpIntegrationTest.Active(reopened,old.device(),old.session());var resumed=new StudyIntervalHttpMysqlTest.Run(active,run.policy(),run.clock(),run.anchor(),run.uncertainty());
  var receipt=http.post(reopened,"/api/interval-evidence/receipt",StudyIntervalEvidenceService.commandFor(secondPermit));assertEquals(200,receipt.statusCode(),receipt.body());assertEquals(canonical(originalB),canonical(http.body(receipt).get("ack")));var duplicate=http.post(reopened,"/api/interval-evidence/select",secondSelection);assertEquals(200,duplicate.statusCode(),duplicate.body());assertEquals(canonical(originalB),canonical(http.body(duplicate).get("ack")));
  var retry=http.post(reopened,"/api/interval-evidence/select",firstSelection);assertEquals(200,retry.statusCode(),retry.body());var retryPermit=object(http.body(retry).get("permit"));assertEquals(firstPermit.get("permitId"),retryPermit.get("permitId"));assertEquals(2,countValue(retryPermit.get("fence")));OPENS.set(0);assertEquals(403,upload(new Selected(resumed,batch,firstSelection,retryPermit),firstPermit,true,firstImage).statusCode());assertEquals(0,OPENS.get());
  Files.write(clientFile,firstImage);var storedA=upload(new Selected(resumed,batch,firstSelection,retryPermit),retryPermit,true,Files.readAllBytes(clientFile));assertEquals(200,storedA.statusCode(),new String(storedA.body()));assertEquals(2,support.rows("rhv_evidence_asset"));assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded'",Integer.class));var sourceAgain=support.post(resumed,"/api/study-intervals",batch);assertEquals(200,sourceAgain.statusCode(),sourceAgain.body());assertEquals(canonical(object(json(summaryAck)).get("receipt")),canonical(http.body(sourceAgain).get("receipt")));assertEquals(canonical(originalB),canonical(http.body(http.post(reopened,"/api/interval-evidence/receipt",StudyIntervalEvidenceService.commandFor(secondPermit))).get("ack")));Files.delete(clientFile);Files.delete(clientFolder);support.rawZero();
 }
 /** WI06-only opt-in. Original WI05 fixtures/assertions above are byte-for-byte unchanged. */
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RHV_TEACHER_INTERVAL_EVIDENCE_CHROME",matches="1")
 void nativeChromeTeacherObservationsAndExactDailyPhotoShareCurrentEvidenceAndClearTransitions()throws Exception {
  long previousOffset=clock.offset;Process process=null;
  try {
   var f=teacherEvidenceFixture(syntheticJpeg(0x3969a6,"SYNTH 06"));var selected=f.report.selected;var target=reportTarget("student",1);String storedReport=canonical(reportDocument("student",1));
   var actualPage=http.send(f.report.teacher,"GET",teacherObservationPath()+"?queryVersion=1",null,null,null);assertEquals(200,actualPage.statusCode(),actualPage.body());assertEquals("available",http.body(actualPage).get("status"));assertEquals(2,records(http.body(actualPage).get("students")).size());
   var actualDetail=http.send(f.report.teacher,"GET",teacherObservationPath()+"/students/student?queryVersion=1",null,null,null);assertEquals(200,actualDetail.statusCode(),actualDetail.body());var before=object(http.body(actualDetail).get("observation"));assertEquals("received",before.get("baseStatus"));assertEquals("available",object(before.get("recent")).get("status"));assertEquals(false,object(before.get("recent")).get("sourceStale"));assertNull(before.get("focusValue"));
   var output=Path.of(Objects.requireNonNull(System.getenv("RHV_TEACHER_INTERVAL_EVIDENCE_CHROME_OUTPUT"))).toAbsolutePath().normalize();Files.createDirectories(output);for(String file:List.of("photo-ready","fixture-checked","revoke-request","revoke-complete","result.json"))Files.deleteIfExists(output.resolve(file));
   Files.writeString(output.resolve("fixture.json"),encode(map("schemaVersion",1,"day",StudyIntervalHttpMysqlTest.DATE.toString(),"target",target,"source",nativeSource(selected,f.jpeg),"recentReceipt",f.recent.get("receipt"),"scope","WI06 actual App/pre-report + immutable daily bridge; synthetic JPEG/observations and OPFS; no camera/model accuracy/OS picker/automatic producer claim")));
   var repo=Path.of("..").toAbsolutePath().normalize();var builder=new ProcessBuilder(Objects.requireNonNull(System.getenv("RHV_CHROME_NODE")),repo.resolve("backend/src/test/browser/teacher-interval-evidence-chrome.mjs").toString(),repo.resolve("frontend").toString(),Integer.toString(port),output.toString());builder.environment().put("RHV_BROWSER_FIXTURE_PASSWORD",CaptureClockHttpIntegrationTest.PASSWORD);
   var cookies=selected.run.active().client().cookies().getCookieStore().getCookies().stream().map(cookie->map("name",cookie.getName(),"value",cookie.getValue(),"httpOnly",cookie.isHttpOnly())).toList();assertFalse(cookies.isEmpty());builder.environment().put("RHV_BROWSER_FIXTURE_COOKIES",encode(cookies));builder.redirectErrorStream(true).redirectOutput(output.resolve("process.log").toFile());process=builder.start();boolean checked=false,revoked=false;String confirmation=null;long deadline=System.nanoTime()+Duration.ofMinutes(4).toNanos();
   while(process.isAlive()&&System.nanoTime()<deadline){
    if(!checked&&Files.exists(output.resolve("photo-ready"))){
     assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded'",Integer.class));assertEquals(storedReport,canonical(reportDocument("student",1)));confirmation=canonical(jdbc.queryForMap("SELECT confirmation_id,confirmed_at_ms FROM rhv_report_confirmation WHERE report_id=? AND report_revision=1",target.get("reportId")));
     var detail=http.send(f.report.teacher,"GET",teacherObservationPath()+"/students/student?queryVersion=1",null,null,null);assertEquals(200,detail.statusCode(),detail.body());var after=object(http.body(detail).get("observation"));assertEquals(canonical(before.get("analysis")),canonical(after.get("analysis")));assertEquals(canonical(object(before.get("recent")).get("snapshot")),canonical(object(after.get("recent")).get("snapshot")));assertEquals(canonical(object(before.get("recent")).get("receipt")),canonical(object(after.get("recent")).get("receipt")));nativeControl(output,"fixture-checked",map("status","unchanged"));checked=true;
    }
    if(checked&&!revoked&&Files.exists(output.resolve("revoke-request"))){
     new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx->{long revision=jdbc.queryForObject("SELECT revision FROM rhv_directory_version WHERE singleton=1 FOR UPDATE",Long.class);var history=new MysqlRosterHistoryRepository(jdbc);history.beforeMutation(revision,clock.instant());assertEquals(1,jdbc.update("DELETE FROM rhv_teacher_assignment WHERE assignment_id='assignment'"));jdbc.update("UPDATE rhv_directory_version SET revision=revision+1 WHERE singleton=1");history.afterMutation(revision+1,clock.instant());});Files.writeString(output.resolve("revoke-complete"),"committed\n");revoked=true;
    }
    Thread.sleep(50);
   }
   assertFalse(process.isAlive(),"WI06 native photo probe timed out");assertEquals(0,process.exitValue(),"Inspect WI06 native result.json/process.log");assertTrue(checked&&revoked);assertEquals("pass",object(json(Files.readString(output.resolve("result.json")))).get("status"));assertEquals(storedReport,canonical(reportDocument("student",1)));assertEquals(confirmation,canonical(jdbc.queryForMap("SELECT confirmation_id,confirmed_at_ms FROM rhv_report_confirmation WHERE report_id=? AND report_revision=1",target.get("reportId"))));assertEquals(1,support.rows("rhv_report_confirmation"));assertEquals(1,support.rows("rhv_study_interval_revision"));assertEquals(1,support.rows("rhv_study_recent_receipt"));support.rawZero();
  } finally {if(process!=null&&process.isAlive()){process.descendants().forEach(ProcessHandle::destroy);process.destroy();if(!process.waitFor(5,TimeUnit.SECONDS)){process.descendants().forEach(ProcessHandle::destroyForcibly);process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);}}clock.offset=previousOffset;}
 }
 /** Small actual-App read regression: synthetic compact input/JPEGs, not camera/A/OS-folder evidence. */
 @Test @DirtiesContext(methodMode=DirtiesContext.MethodMode.AFTER_METHOD)
 @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RHV_INTERVAL_EVIDENCE_THREE_CHROME",matches="1")
 void nativeChromeThreeExactPhotosDecodeConfirmAndExpireWithoutRefundOrReportMutation()throws Exception {
  long previousOffset=clock.offset;Process process=null;
  try {
   var output=Path.of(Objects.requireNonNull(System.getenv("RHV_INTERVAL_EVIDENCE_THREE_OUTPUT"))).toAbsolutePath().normalize();Files.createDirectories(output);
   assertFalse(Files.exists(output.resolve("fixture.json")),"use a fresh output directory");
   var configuration=new StudyIntervalPolicyRegistry(encode(registry())).forPeriod(StudyIntervalHttpMysqlTest.period()).report();
   clock.advanceTo(ms(configuration.schedule().get("firstDataCutoff"))-600000);
   var run=support.run(280000);var batch=StudyIntervalHttpMysqlTest.mutable(support.batch(run,"three-read",run.anchor(),run.anchor()+280000));
   var prototype=records(batch.get("runs")).getFirst();var runs=new ArrayList<Map<String,Object>>();var candidates=new ArrayList<Map<String,Object>>();
   var images=List.of(syntheticJpeg(0x2468a8,"PHONE A"),syntheticJpeg(0xb86824,"PHONE B"),syntheticJpeg(0x24a868,"REST"));
   assertEquals(3,images.stream().map(IntervalEvidenceHttpMysqlTest::digest).distinct().count());
   var reasons=List.of("phone_interaction_observed","phone_interaction_observed","desk_resting_observed");
   var wanted=List.of(map("person_visible","yes","phone_interaction","yes","head_down","no","reading_or_writing","no","desk_resting","no"),
       map("person_visible","yes","phone_interaction","no","head_down","no","reading_or_writing","yes","desk_resting","no"),
       map("person_visible","yes","phone_interaction","no","head_down","yes","reading_or_writing","no","desk_resting","yes"));
   var scope=object(batch.get("scope"));
   long ordinal=0;
   for(int segmentIndex=0;segmentIndex<5;segmentIndex++){
    int factorIndex=segmentIndex==4?2:segmentIndex%2;var factors=wanted.get(factorIndex);long code=java.util.stream.LongStream.range(0,243).filter(n->StudyIntervalWire.factors(n).equals(factors)).findFirst().orElseThrow();
    long count=segmentIndex%2==0?4:1,at=run.anchor()+ordinal*20000;var segment=StudyIntervalHttpMysqlTest.mutable(prototype);
    segment.putAll(map("firstAt",iso(at),"firstSlotOrdinal",ordinal,"count",count,"stepMs",count==1?0:20000,"code",code,"contiguousToPrevious",segmentIndex>0,"historyOriginKnown",segmentIndex==0));runs.add(segment);
    if(segmentIndex%2==0){int i=segmentIndex/2;var image=images.get(i);assertTrue(image.length<=4096);candidates.add(map("captureId","three-capture-"+i,"evidenceId","three-evidence-"+i,"contentHash",digest(image),"capturedAt",iso(at),"reason",reasons.get(i),"episodeKey",StudyIntervalAggregation.episodeKey(scope,reasons.get(i),ordinal),"mimeType","image/jpeg","byteSize",image.length));}
    ordinal+=count;
   }
   assertEquals(14,ordinal);batch.put("runs",runs);batch.put("summary",IntervalEvidenceFixtureSummary.summarize(batch,runs));batch.put("candidates",candidates);batch=StudyIntervalWire.batch(batch);clock.advanceTo(run.anchor()+280100);
   var analysis=StudyIntervalAggregation.merge(List.of(batch),new StudyIntervalPolicyRegistry(encode(registry())).forPeriod(StudyIntervalHttpMysqlTest.period()).recentAnalysisPolicy());assertEquals("sufficient",analysis.get("quality"),encode(analysis));assertEquals(List.of(),analysis.get("limitations"));
   var episodes=records(analysis.get("episodes"));assertEquals(3,episodes.size());for(var candidate:candidates){var episode=episodes.stream().filter(e->Objects.equals(e.get("episodeKey"),candidate.get("episodeKey"))).findFirst().orElseThrow();assertEquals("candidate",episode.get("status"));assertEquals(4,countValue(episode.get("observationCount")));assertEquals(60000,ms(episode.get("lastObservedAt"))-ms(episode.get("firstObservedAt")));}
   nativeControl(output,"candidate-proof.json",map("batch",batch,"analysis",analysis,"selectionOrder",List.of(0,2,1)));
   var accepted=support.post(run,"/api/study-intervals",batch);assertEquals(201,accepted.statusCode(),accepted.body());var summaryReceipt=object(http.body(accepted).get("receipt"));
   var acks=new ArrayList<Map<String,Object>>();var descriptors=new ArrayList<EvidenceBlobStore.Descriptor>();
   // The real ranker prefers a new reason (rest) before the second phone episode.
   for(int i:new int[]{0,2,1}){
    var candidate=candidates.get(i);var selection=map("schemaVersion",1,"scope",pick(scope,"facilityId","studentId","deviceId"),"source",pick(summaryReceipt,"intervalId","revision","batchId","contentHash"),"evidenceId",candidate.get("evidenceId"));
    var selected=http.post(run.active().client(),"/api/interval-evidence/select",selection);assertEquals(200,selected.statusCode(),selected.body());assertEquals("permitted",http.body(selected).get("status"));var permit=object(http.body(selected).get("permit"));
    var uploaded=upload(new Selected(run,batch,selection,permit),permit,true,images.get(i));assertEquals(200,uploaded.statusCode(),new String(uploaded.body()));var ack=ack(uploaded);acks.add(ack);
    var descriptor=blobs.inspect(map("facilityId","facility","studentId","student","deviceId",scope.get("deviceId"),"captureId",candidate.get("captureId"),"evidenceId",candidate.get("evidenceId"),"contentHash",candidate.get("contentHash")));assertNotNull(descriptor);assertEquals(EvidenceBlobStore.SEVEN_DAYS_MS,ms(ack.get("serverExpiresAt"))-ms(ack.get("storedAt")));assertFalse(blobs.deleteExpired(descriptor));descriptors.add(descriptor);
   }
   var teacher=assignedTeacher();var configured=new ReportJobRegistry("three-read-report-fixture-v1",List.of(map("jobId","three-read-report-fixture","facilityId","facility","serviceDate",StudyIntervalHttpMysqlTest.DATE.toString(),"policyHash",configuration.policyHash(),"validFrom",configuration.period().get("start"),"validUntil",iso(ms(configuration.period().get("end"))+86400000))));
   var jobs=new ReportJobTransactions(jdbc,transactionManager,clock,()->configured);jobs.execute("facility",StudyIntervalHttpMysqlTest.DATE.toString(),ctx->{new MysqlRosterHistoryRepository(jdbc).anchorForJob(ctx);return null;});
   var sources=new MysqlBoundedReportSources(jdbc,observations,intervals,new MysqlBoundedRosterHistory(jdbc,new MysqlBoundedRosterHistory.Limits(100,1000000,8000000,1000)),planEvents,new MysqlObservationRepository.BatchLimits(100,100,1000),(String)configuration.period().get("start"));var store=new MysqlBoundedReportStore(jdbc,jobs,sources,new BoundedReportPorts.Limits(2,10,2000000,2,5,60000));
   clock.advanceTo(ms(configuration.schedule().get("firstDataCutoff")));assertEquals("published",new BoundedReportPublication(store).run(new BoundedReportPorts.Request("three-read-report-fixture",configuration,"first_22"),30).get("status"));
   var target=reportTarget("student",1);String originalDocument=canonical(reportDocument("student",1));var refs=records(reportListing(teacher,target).get("refs"));assertEquals(3,refs.size());
   Files.writeString(output.resolve("fixture.json"),encode(map("schemaVersion",1,"day",StudyIntervalHttpMysqlTest.DATE.toString(),"target",target,"refs",refs,"acks",acks,"clockOffsetMs",clock.offset,"readCapacity",2,"scope","Synthetic compact episodes and normal JPEGs; actual App/Spring/MySQL. No camera/A/OS-folder/full rehearsal claim.")));
   var repo=Path.of("..").toAbsolutePath().normalize();var builder=new ProcessBuilder(Objects.requireNonNull(System.getenv("RHV_CHROME_NODE")),repo.resolve("backend/src/test/browser/interval-evidence-three-chrome.mjs").toString(),repo.resolve("frontend").toString(),Integer.toString(port),output.toString());builder.environment().put("RHV_BROWSER_FIXTURE_PASSWORD",CaptureClockHttpIntegrationTest.PASSWORD);builder.redirectErrorStream(true).redirectOutput(output.resolve("process.log").toFile());process=builder.start();
   boolean expired=false;String originalConfirmation=null;long deadline=System.nanoTime()+Duration.ofMinutes(3).toNanos();
   while(process.isAlive()&&System.nanoTime()<deadline){
    if(!expired&&Files.exists(output.resolve("three-checked.json"))){
     originalConfirmation=canonical(http.body(http.send(teacher,"GET",confirmation(target),null,null,null)));assertEquals(1,support.rows("rhv_report_confirmation"));assertEquals(originalDocument,canonical(reportDocument("student",1)));
     long expiry=acks.stream().mapToLong(a->ms(a.get("serverExpiresAt"))).max().orElseThrow();clock.advanceTo(expiry+1);nativeControl(output,"expiry.json",map("serverNow",clock.instant().toEpochMilli(),"clockOffsetMs",clock.offset));expired=true;
    }
    Thread.sleep(25);
   }
   assertFalse(process.isAlive(),"three-image Chrome probe timed out; inspect its diagnostics");assertEquals(0,process.exitValue(),"inspect result.json/process.log");assertTrue(expired);assertEquals("pass",object(json(Files.readString(output.resolve("result.json")))).get("status"));
   var fresh=http.login("teacher");futureTeacherSession();assertEquals(originalConfirmation,canonical(http.body(http.send(fresh,"GET",confirmation(target),null,null,null))));
   assertEquals(originalDocument,canonical(reportDocument("student",1)));assertEquals(3,records(reportListing(fresh,target).get("refs")).size());
   for(var ref:refs)assertEquals(410,binaryGet(fresh,reportAsset(target,ref)).statusCode());
   for(var descriptor:descriptors){assertTrue(blobs.deleteExpired(descriptor));var deleted=blobs.inspect(descriptor.binding());assertEquals("deleted",deleted.state());assertEquals(descriptor.storedAt(),deleted.storedAt());assertEquals(descriptor.serverExpiresAt(),deleted.serverExpiresAt());assertFalse(Files.exists(root.resolve("photos").resolve(descriptor.storageKey()).resolve("image.bin")));}
   assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_interval_evidence_selection WHERE state='succeeded'",Integer.class));assertEquals(3,support.rows("rhv_evidence_asset"));assertEquals(originalDocument,canonical(reportDocument("student",1)));assertEquals(originalConfirmation,canonical(http.body(http.send(fresh,"GET",confirmation(target),null,null,null))));support.rawZero();
   nativeControl(output,"server-result.json",map("status","pass","successQuota",3,"firstStoredAtAndSevenDayExpiryPreserved",true,"reportAndConfirmationUnchanged",true,"physicalDeletionMode","direct existing TTL-aware EvidenceBlobStore.deleteExpired for these three owned blobs; not the scheduled GC worker"));
  } finally {
   if(process!=null&&process.isAlive()){process.descendants().forEach(ProcessHandle::destroy);process.destroy();if(!process.waitFor(5,TimeUnit.SECONDS)){process.descendants().forEach(ProcessHandle::destroyForcibly);process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);}}
   clock.offset=previousOffset;
  }
 }

 record TeacherEvidenceFixture(ReportFixture report,byte[] jpeg,Map<String,Object> recent){}
 String teacherObservationPath(){return "/api/study-observations/facility/"+StudyIntervalHttpMysqlTest.DATE;}
 TeacherEvidenceFixture teacherEvidenceFixture(byte[] image)throws Exception {
  // Same real source/job adapters as WI05, with an actual recent ACK before the22 cutoff.
  var configuration=new StudyIntervalPolicyRegistry(encode(registry())).forFacilityDate("facility",StudyIntervalHttpMysqlTest.DATE.toString()).report();clock.advanceTo(ms(configuration.schedule().get("firstDataCutoff"))-120000);var selected=selected(4,image);var teacher=assignedTeacher();var admin=admin();
  jdbc.update("INSERT INTO rhv_teacher_assignment VALUES('assignment-other','teacher','facility','other',?,NULL)",Timestamp.from(clock.instant().minusSeconds(1)));jdbc.update("INSERT INTO rhv_facility VALUES('facility-transition','Synthetic transition facility','active')");jdbc.update("INSERT INTO rhv_membership VALUES('membership-transition','teacher','facility-transition','teacher',NULL,?,NULL)",Timestamp.from(clock.instant().minusSeconds(1)));
  var prepared=support.prepare(selected.run,StudyIntervalHttpMysqlTest.MODEL);var synced=support.sync(selected.run,support.envelope(selected.run,selected.batch,List.of(selected.batch),prepared,"wi06-photo-recent"),200);assertEquals("duplicate",object(synced.get("batch")).get("status"));var recent=object(synced.get("recentState"));assertEquals("accepted",recent.get("status"));
  var configured=new ReportJobRegistry("wi06-evidence-report-fixture-v1",List.of(map("jobId","wi06-evidence-report-fixture","facilityId","facility","serviceDate",StudyIntervalHttpMysqlTest.DATE.toString(),"policyHash",configuration.policyHash(),"validFrom",configuration.period().get("start"),"validUntil",iso(ms(configuration.period().get("end"))+86400000))));var jobs=new ReportJobTransactions(jdbc,transactionManager,clock,()->configured);jobs.execute("facility",StudyIntervalHttpMysqlTest.DATE.toString(),ctx->{new MysqlRosterHistoryRepository(jdbc).anchorForJob(ctx);return null;});
  var sources=new MysqlBoundedReportSources(jdbc,observations,intervals,new MysqlBoundedRosterHistory(jdbc,new MysqlBoundedRosterHistory.Limits(100,1000000,8000000,1000)),planEvents,new MysqlObservationRepository.BatchLimits(100,100,1000),(String)configuration.period().get("start"));var store=new MysqlBoundedReportStore(jdbc,jobs,sources,new BoundedReportPorts.Limits(2,10,2000000,2,5,60000));clock.advanceTo(ms(configuration.schedule().get("firstDataCutoff")));assertEquals("published",new BoundedReportPublication(store).run(new BoundedReportPorts.Request("wi06-evidence-report-fixture",configuration,"first_22"),30).get("status"));
  return new TeacherEvidenceFixture(new ReportFixture(selected,teacher,admin,configuration,store),image.clone(),recent);
 }
}
