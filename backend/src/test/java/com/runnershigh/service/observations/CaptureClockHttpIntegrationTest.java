package com.runnershigh.service.observations;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Actual MySQL/Security/HTTP regression source. Prepared offline; never invoked by the pure probe. */
@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.hikari.maximum-pool-size=2","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=2",
    "rhv.capture-clock.policy-version=clock-http-test-v1","rhv.capture-clock.max-concurrent-requests=16","rhv.capture-clock.request-timeout=5s",
    "rhv.capture-clock.max-round-trip-ms=10000","rhv.capture-clock.max-commit-delay-ms=10000","rhv.capture-clock.max-uncertainty-ms=10000"
})
class CaptureClockHttpIntegrationTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("capture_clock_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",MYSQL::getJdbcUrl);properties.add("spring.datasource.username",MYSQL::getUsername);properties.add("spring.datasource.password",MYSQL::getPassword);
    }
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    static String passwordHash;
    static final String PASSWORD="fixture-password-only";
    static final String PROBE="/api/observations/clock/probe",COMMIT="/api/observations/clock/commit";
    static final long MONO_ORIGIN=System.nanoTime();
    record Client(HttpClient http,CookieManager cookies) {}
    record Active(Client client,String device,String session) {}
    Client client() {var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);return new Client(HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build(),cookies);}
    HttpResponse<String> send(Client client,String method,String path,String body,String csrf,String type)throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15));
        if(csrf!=null)request.header("X-CSRF-TOKEN",csrf);if(type!=null)request.header("Content-Type",type);
        return client.http.send(request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    Map<String,Object> body(HttpResponse<String> response) {return object(json(response.body()));}
    String csrf(Client client)throws Exception {var response=send(client,"GET","/api/auth/csrf",null,null,null);assertEquals(200,response.statusCode());return (String)body(response).get("token");}
    Client login(String account)throws Exception {var client=client();assertEquals(204,send(client,"POST","/api/auth/login","username="+account+".login&password="+PASSWORD,csrf(client),"application/x-www-form-urlencoded").statusCode());return client;}
    HttpResponse<String> post(Client client,String path,Object value)throws Exception {return send(client,"POST",path,encode(value),csrf(client),"application/json");}
    Map<String,Object> command(String device,String id,String kind,long revision,String session) {
        return map("schemaVersion",1L,"facilityId","facility","studentId","student","deviceId",device,"clientInstanceId","tab","commandId",id,"kind",kind,"expectedRevision",revision,"sessionId",session);
    }
    Active active()throws Exception {
        var client=login("student");var registration=post(client,"/api/student-devices/register",map("facilityId","facility","studentId","student","requestId",UUID.randomUUID().toString()));
        assertTrue(registration.statusCode()==200||registration.statusCode()==201);String device=(String)body(registration).get("deviceId");
        assertEquals(200,post(client,"/api/student-devices/"+device+"/connect",map("facilityId","facility","studentId","student","requestId",UUID.randomUUID().toString(),"expectedRegistrationRevision",1L)).statusCode());
        var start=post(client,"/api/study/session/commands",command(device,"start","start",0,null));assertEquals(200,start.statusCode());
        return new Active(client,device,(String)body(start).get("sessionId"));
    }
    Map<String,Object> issue(Active active,String id) {return map("schemaVersion",1L,"requestId",id,"facilityId","facility","studentId","student","deviceId",active.device,"sessionId",active.session,"sessionRevision",1L,"clientInstanceId","tab");}
    long bindings(){return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_stream_binding",Long.class);}
    @BeforeEach void seed() {
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
        for(String table:List.of("rhv_capture_clock_exchange","rhv_capture_stream_binding","rhv_study_event","rhv_study_session",
                "rhv_device_receipt","rhv_device_connection_version","rhv_device_registration","rhv_device_enrollment",
                "rhv_roster_snapshot","SPRING_SESSION_ATTRIBUTES","SPRING_SESSION","rhv_access_grant WHERE grant_kind='student_assignment'","rhv_access_grant WHERE grant_kind='membership'","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");if(passwordHash==null)passwordHash=encoder.encode(PASSWORD);var before=Timestamp.from(Instant.now().minusSeconds(60));
        for(String account:List.of("student","other","teacher"))jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",account,account+".login",passwordHash,before);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active'),('other','facility','Other','active')");
        for(String account:List.of("student","other","teacher"))jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,?,?,?,NULL)","membership-"+account,account,"facility",account.equals("teacher")?"teacher":"student",account.equals("teacher")?null:account,before);
    }
    record ClockRun(Active active,String stream,Map<String,Object> probeRequest,Map<String,Object> challenge,String receivedWall,double receivedMono) {}
    String wall(){return com.runnershigh.service.shared.ServiceTime.format(Instant.now());}
    double mono(){return (System.nanoTime()-MONO_ORIGIN)/1_000_000.0;}
    String stream(Active active)throws Exception {
        var response=post(active.client,"/api/observations/capture-streams",issue(active,"stream-request"));assertEquals(200,response.statusCode());
        return (String)object(ObservationCaptureStreamWire.result(body(response)).get("binding")).get("captureStreamId");
    }
    Map<String,Object> probeRequest(Active active,String stream,String id){return map("schemaVersion",1L,"requestId",id,"facilityId","facility","studentId","student","deviceId",active.device,"captureStreamId",stream,"clientClockGeneration","generation","clientSentWallAt",wall(),"clientSentMonoMs",mono());}
    ClockRun clock()throws Exception {
        var active=active();String stream=stream(active);var input=probeRequest(active,stream,"probe-request");
        var response=post(active.client,PROBE,input);String received=wall();double receivedMono=mono();assertEquals(200,response.statusCode());
        var result=ObservationCaptureClockWire.probeResult(body(response));assertEquals("issued",result.get("status"));assertEquals(true,result.get("usable"));
        return new ClockRun(active,stream,input,object(result.get("challenge")),received,receivedMono);
    }
    Map<String,Object> commitRequest(ClockRun run,String id){return map("schemaVersion",1L,"requestId",id,"facilityId","facility","studentId","student","deviceId",run.active.device,"captureStreamId",run.stream,"challengeId",run.challenge.get("challengeId"),"nonce",run.challenge.get("nonce"),"clientClockGeneration","generation","clientReceivedWallAt",run.receivedWall,"clientReceivedMonoMs",run.receivedMono);}
    long challenges(){return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_clock_exchange",Long.class);}
    long receipts(){return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL",Long.class);}
    long profiles(){return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture_clock_exchange WHERE clock_sync_id IS NOT NULL",Long.class);}
    String storedReceipt(){return jdbc.queryForObject("SELECT receipt_record_json FROM rhv_capture_clock_exchange WHERE consumed_request_id IS NOT NULL",String.class);}
    private ClockRun clockAt(double sentMono, double receivedMono) throws Exception {
        var active=active();
        String stream=stream(active);
        var request=new LinkedHashMap<>(probeRequest(active,stream,"fixed-probe"));
        request.put("clientSentMonoMs",sentMono);
        var response=post(active.client,PROBE,request);
        assertEquals(200,response.statusCode(),response.body());
        assertEquals("issued",body(response).get("status"));
        var received=Instant.parse((String)request.get("clientSentWallAt")).plusMillis(Math.round(receivedMono-sentMono));
        return new ClockRun(active,stream,copy(request),object(body(response).get("challenge")),
                com.runnershigh.service.shared.ServiceTime.format(received),receivedMono);
    }
    @Test void fractionalClockRoundTripPreservesExactRetriesAndRejectsAdjacentDouble() throws Exception {
        var run=clockAt(1234.1000000238419,1547.6000000238419);
        var probeReplay=post(run.active.client,PROBE,run.probeRequest);
        assertEquals(200,probeReplay.statusCode(),probeReplay.body());
        assertEquals("duplicate",body(probeReplay).get("status"));
        assertEquals(run.challenge,body(probeReplay).get("challenge"));
        var changedProbe=new LinkedHashMap<>(run.probeRequest);
        changedProbe.put("clientSentMonoMs",Math.nextUp(((Number)run.probeRequest.get("clientSentMonoMs")).doubleValue()));
        assertEquals("idempotency_conflict",body(post(run.active.client,PROBE,changedProbe)).get("reason"));
        var commit=commitRequest(run,"fixed-commit");
        var first=post(run.active.client,COMMIT,commit);
        assertEquals(200,first.statusCode(),first.body());
        var measurement=object(body(first).get("measurement"));
        assertEquals(Double.doubleToRawLongBits(run.receivedMono),
                Double.doubleToRawLongBits(((Number)measurement.get("clientReceivedMonoMs")).doubleValue()));
        var replay=post(run.active.client,COMMIT,commit);
        assertEquals(200,replay.statusCode(),replay.body());
        assertEquals("duplicate",body(replay).get("status"));
        assertEquals(measurement,body(replay).get("measurement"));
        var changedCommit=new LinkedHashMap<>(commit);
        changedCommit.put("clientReceivedMonoMs",Math.nextUp(run.receivedMono));
        var conflict=post(run.active.client,COMMIT,changedCommit);
        assertEquals(409,conflict.statusCode(),conflict.body());
        assertEquals("idempotency_conflict",body(conflict).get("reason"));
        assertEquals(1,challenges());assertEquals(1,receipts());
    }
    @Test void existingNumericClockRowsStillReplayWithoutRewriting() throws Exception {
        var run=clockAt(2000.125,2400.125);
        var commit=commitRequest(run,"legacy-commit");
        var first=post(run.active.client,COMMIT,commit);
        assertEquals(200,first.statusCode(),first.body());
        jdbc.update("UPDATE rhv_capture_clock_exchange SET record_json=JSON_SET(record_json,'$.request.clientSentMonoMs',2000.125)");
        jdbc.update("UPDATE rhv_capture_clock_exchange SET receipt_record_json=JSON_SET(receipt_record_json,'$.request.clientReceivedMonoMs',2400.125,'$.measurement.clientReceivedMonoMs',2400.125)");
        String stored=storedReceipt();
        var probe=post(run.active.client,PROBE,run.probeRequest);
        assertEquals(200,probe.statusCode(),probe.body());
        assertEquals(run.challenge,body(probe).get("challenge"));
        var replay=post(run.active.client,COMMIT,commit);
        assertEquals(200,replay.statusCode(),replay.body());
        assertEquals(body(first).get("measurement"),body(replay).get("measurement"));
        assertEquals(stored,storedReceipt());
    }
    @Test void exactProbeAndCommitReplaysKeepNonceAndFirstProfileWithoutRecalculation()throws Exception {
        var run=clock();var replay=post(run.active.client,PROBE,run.probeRequest);assertEquals(200,replay.statusCode());
        var result=ObservationCaptureClockWire.probeResult(body(replay));assertEquals("duplicate",result.get("status"));
        assertTrue(run.challenge.equals(object(result.get("challenge"))),"original challenge changed");assertEquals(1,challenges());
        var request=commitRequest(run,"commit-request");var first=post(run.active.client,COMMIT,request);assertEquals(200,first.statusCode());
        var initial=ObservationCaptureClockWire.commitResult(body(first));assertEquals("recorded",initial.get("status"));assertEquals(true,initial.get("usable"));
        var profile=object(initial.get("measurement"));assertEquals("clock-http-test-v1",profile.get("policyVersion"));String stored=storedReceipt();
        var second=post(run.active.client,COMMIT,request);assertEquals(200,second.statusCode());var duplicate=ObservationCaptureClockWire.commitResult(body(second));
        assertEquals("duplicate",duplicate.get("status"));assertEquals(profile,object(duplicate.get("measurement")));assertTrue(stored.equals(storedReceipt()),"first receipt changed");
        assertEquals(1,receipts());assertEquals(1,profiles());assertEquals("private, no-store",first.headers().firstValue("Cache-Control").orElseThrow());
        var consumed=post(run.active.client,PROBE,run.probeRequest);assertEquals(200,consumed.statusCode());assertEquals(false,body(consumed).get("usable"));
    }
    @Test void wrongNonceGenerationAndPrivateClaimsCannotConsumeAuthenticatedChallenge()throws Exception {
        var run=clock();var request=commitRequest(run,"correct-request");var wrong=new LinkedHashMap<>(request);String nonce=(String)request.get("nonce");
        wrong.put("nonce",(nonce.charAt(0)=='A'?"B":"A")+nonce.substring(1));assertEquals(409,post(run.active.client,COMMIT,wrong).statusCode());assertEquals(0,receipts());
        wrong=new LinkedHashMap<>(request);wrong.put("clientClockGeneration","other-generation");assertEquals(409,post(run.active.client,COMMIT,wrong).statusCode());assertEquals(0,receipts());
        wrong=new LinkedHashMap<>(request);wrong.put("accountId","private-forgery");var denied=post(run.active.client,COMMIT,wrong);assertEquals(400,denied.statusCode());assertFalse(denied.body().contains(nonce));assertEquals(0,receipts());
        assertEquals(200,post(run.active.client,COMMIT,request).statusCode());assertEquals(1,profiles());
    }
    @Test void terminalInvalidMeasurementConsumesOnceAndExactFailureReplayStaysImmutable()throws Exception {
        var run=clock();var invalid=new LinkedHashMap<>(commitRequest(run,"invalid-commit"));
        invalid.put("clientReceivedWallAt",run.probeRequest.get("clientSentWallAt"));invalid.put("clientReceivedMonoMs",((Number)run.probeRequest.get("clientSentMonoMs")).doubleValue()+500);
        var first=post(run.active.client,COMMIT,invalid);assertEquals(400,first.statusCode());assertEquals("invalid_measurement",body(first).get("reason"));assertEquals(1,receipts());assertEquals(0,profiles());String stored=storedReceipt();
        var replay=post(run.active.client,COMMIT,invalid);assertEquals(400,replay.statusCode());assertEquals(body(first),body(replay));assertTrue(stored.equals(storedReceipt()),"terminal first receipt changed");
        var changed=new LinkedHashMap<>(commitRequest(run,"invalid-commit"));var conflict=post(run.active.client,COMMIT,changed);assertEquals(409,conflict.statusCode());assertEquals("idempotency_conflict",body(conflict).get("reason"));
        var reused=post(run.active.client,COMMIT,commitRequest(run,"different-request"));assertEquals(409,reused.statusCode());assertEquals("challenge_consumed",body(reused).get("reason"));assertEquals(1,receipts());
    }
    @Test void pausedStreamCommitsTerminalConflictWithoutMintingProfile()throws Exception {
        var run=clock();assertEquals(200,post(run.active.client,"/api/study/session/commands",command(run.active.device,"pause","pause",1,run.active.session)).statusCode());
        var request=commitRequest(run,"paused-commit");var response=post(run.active.client,COMMIT,request);assertEquals(409,response.statusCode());assertEquals("stream_inactive",body(response).get("reason"));assertEquals(1,receipts());assertEquals(0,profiles());
        String stored=storedReceipt();assertEquals(409,post(run.active.client,COMMIT,request).statusCode());assertTrue(stored.equals(storedReceipt()),"terminal stream receipt changed");
    }
    @Test void concurrentDifferentRequestsCanConsumeOneNonceOnlyOnce()throws Exception {
        var run=clock();String token=csrf(run.active.client);var pool=Executors.newFixedThreadPool(4);
        try {
            var futures=new ArrayList<Future<HttpResponse<String>>>();for(int i=0;i<8;i++){String payload=encode(commitRequest(run,"concurrent-"+i));futures.add(pool.submit(()->send(run.active.client,"POST",COMMIT,payload,token,"application/json")));}
            int recorded=0,consumed=0;for(var future:futures){var response=future.get(20,TimeUnit.SECONDS);if(response.statusCode()==200){assertEquals("recorded",body(response).get("status"));recorded++;}else{assertEquals(409,response.statusCode());assertEquals("challenge_consumed",body(response).get("reason"));consumed++;}}
            assertEquals(1,recorded);assertEquals(7,consumed);assertEquals(1,receipts());assertEquals(1,profiles());assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));
        }finally{pool.shutdownNow();}
    }
    @Test void currentAuthCsrfScopeAndProofAreRequiredBeforeProbeCreation()throws Exception {
        var active=active();String stream=stream(active);var request=probeRequest(active,stream,"forbidden");var anonymous=client();
        assertEquals(401,send(anonymous,"POST",PROBE,encode(request),csrf(anonymous),"application/json").statusCode());
        var noCsrf=send(active.client,"POST",PROBE,encode(request),null,"application/json");assertEquals(403,noCsrf.statusCode());assertEquals("csrf_rejected",body(noCsrf).get("code"));
        for(String who:List.of("teacher","other"))assertEquals(403,post(login(who),PROBE,request).statusCode());
        for(var cookie:List.copyOf(active.client.cookies.getCookieStore().getCookies()))if(cookie.getName().equals("RHV_DEVICE_LOCAL"))active.client.cookies.getCookieStore().remove(URI.create("http://127.0.0.1:"+port),cookie);
        var noProof=post(active.client,PROBE,request);assertEquals(403,noProof.statusCode());assertEquals("device_denied",body(noProof).get("reason"));assertEquals(0,challenges());
    }
    @Test void rawMalformedInputsCannotCreateProbeOrReceipt()throws Exception {
        var active=active();String stream=stream(active),token=csrf(active.client),valid=encode(probeRequest(active,stream,"malformed"));
        for(String invalid:List.of(valid+"{}",valid.replace("\"clientClockGeneration\":\"generation\"","\"clientClockGeneration\":\"generation\",\"clientClockGeneration\":\"generation\""),"null","[]","{}"))assertEquals(400,send(active.client,"POST",PROBE,invalid,token,"application/json").statusCode());
        for(String route:List.of(PROBE,COMMIT)){assertEquals(400,send(active.client,"POST",route+"?x=1",valid,token,"application/json").statusCode());assertEquals(415,send(active.client,"POST",route,valid,token,"text/plain").statusCode());assertEquals(413,send(active.client,"POST",route,"x".repeat(8193),token,"application/json").statusCode());}
        var bytes=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+PROBE)).timeout(Duration.ofSeconds(15)).header("X-CSRF-TOKEN",token).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{(byte)0xc3,0x28})).build();
        assertEquals(400,active.client.http.send(bytes,HttpResponse.BodyHandlers.ofString()).statusCode());assertEquals(0,challenges());assertEquals(0,receipts());
    }
    @Test void incompleteAndAbortedBodiesCannotMintNonceAndAdmissionRecovers()throws Exception {
        var active=active();String stream=stream(active),token=csrf(active.client);
        try(var socket=partial(active.client,token)){socket.setSoTimeout(8000);var input=socket.getInputStream();var headers=new StringBuilder();while(!headers.toString().endsWith("\r\n\r\n")&&headers.length()<8192){int next=input.read();assertTrue(next>=0);headers.append((char)next);}assertTrue(headers.toString().startsWith("HTTP/1.1 503"));assertEquals(0,challenges());}
        try(var aborted=partial(active.client,token)){/* Prepared actual socket test; not called by offline probes. */}
        assertEquals(200,post(active.client,PROBE,probeRequest(active,stream,"after-abort")).statusCode());assertEquals(1,challenges());
    }
    Socket partial(Client client,String token)throws Exception {
        var socket=new Socket("127.0.0.1",port);String cookie=client.cookies.getCookieStore().getCookies().stream().filter(value->!value.hasExpired()).map(value->value.getName()+"="+value.getValue()).collect(java.util.stream.Collectors.joining("; "));
        String headers="POST "+PROBE+" HTTP/1.1\r\nHost: 127.0.0.1:"+port+"\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: 100\r\nX-CSRF-TOKEN: "+token+"\r\nCookie: "+cookie+"\r\n\r\n{";
        socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));socket.getOutputStream().flush();return socket;
    }
}
