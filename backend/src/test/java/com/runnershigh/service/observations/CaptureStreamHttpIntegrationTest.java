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
    "rhv.capture-streams.max-concurrent-requests=16","rhv.capture-streams.request-timeout=5s"
})
class CaptureStreamHttpIntegrationTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("capture_stream_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",MYSQL::getJdbcUrl);properties.add("spring.datasource.username",MYSQL::getUsername);properties.add("spring.datasource.password",MYSQL::getPassword);
    }
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    static String passwordHash;
    static final String PASSWORD="fixture-password-only";
    static final String ROUTE="/api/observations/capture-streams";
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
        for(String table:List.of("rhv_capture_stream_binding","rhv_study_event","rhv_study_session",
                "rhv_device_receipt","rhv_device_connection_version","rhv_device_registration","rhv_device_enrollment",
                "rhv_roster_snapshot","SPRING_SESSION_ATTRIBUTES","SPRING_SESSION","rhv_access_grant WHERE grant_kind='student_assignment'","rhv_access_grant WHERE grant_kind='membership'","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");if(passwordHash==null)passwordHash=encoder.encode(PASSWORD);var before=Timestamp.from(Instant.now().minusSeconds(60));
        for(String account:List.of("student","other","teacher"))jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",account,account+".login",passwordHash,before);
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active'),('other','facility','Other','active')");
        for(String account:List.of("student","other","teacher"))jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,?,?,?,NULL)","membership-"+account,account,"facility",account.equals("teacher")?"teacher":"student",account.equals("teacher")?null:account,before);
    }
    @Test void realIssuanceExactRetryAndPausedDuplicateKeepCanonicalPublicBinding()throws Exception {
        var active=active();var request=issue(active,"stream-request");var first=post(active.client,ROUTE,request);assertEquals(200,first.statusCode());
        var result=ObservationCaptureStreamWire.result(body(first));assertEquals("issued",result.get("status"));assertEquals(true,result.get("usable"));var binding=object(result.get("binding"));
        assertEquals(active.device,binding.get("deviceId"));assertEquals(active.session,binding.get("sessionId"));
        var duplicate=post(active.client,ROUTE,request);assertEquals(200,duplicate.statusCode());assertEquals("duplicate",body(duplicate).get("status"));assertEquals(binding,ObservationCaptureStreamWire.result(body(duplicate)).get("binding"));assertEquals(1,bindings());
        var changed=new LinkedHashMap<>(request);changed.put("clientInstanceId","different-tab");var conflict=post(active.client,ROUTE,changed);assertEquals(409,conflict.statusCode());assertEquals("idempotency_conflict",body(conflict).get("reason"));
        assertEquals(200,post(active.client,"/api/study/session/commands",command(active.device,"pause","pause",1,active.session)).statusCode());
        var paused=post(active.client,ROUTE,request);assertEquals(200,paused.statusCode());assertEquals("duplicate",body(paused).get("status"));assertEquals(false,body(paused).get("usable"));assertEquals(binding,ObservationCaptureStreamWire.result(body(paused)).get("binding"));assertEquals(1,bindings());
        assertEquals("private, no-store",first.headers().firstValue("Cache-Control").orElseThrow());
    }
    @Test void currentAuthenticationCsrfRoleStudentScopeAndDeviceProofAreRequired()throws Exception {
        var active=active();var request=issue(active,"forbidden");var anonymous=client();
        assertEquals(401,send(anonymous,"POST",ROUTE,encode(request),csrf(anonymous),"application/json").statusCode());
        var noCsrf=send(active.client,"POST",ROUTE,encode(request),null,"application/json");assertEquals(403,noCsrf.statusCode());assertEquals("csrf_rejected",body(noCsrf).get("code"));
        for(String who:List.of("teacher","other"))assertEquals(403,post(login(who),ROUTE,request).statusCode());
        for(var cookie:List.copyOf(active.client.cookies.getCookieStore().getCookies()))if(cookie.getName().equals("RHV_DEVICE_LOCAL"))active.client.cookies.getCookieStore().remove(URI.create("http://127.0.0.1:"+port),cookie);
        var noProof=post(active.client,ROUTE,request);assertEquals(403,noProof.statusCode());assertEquals("device_denied",body(noProof).get("reason"));assertEquals(0,bindings());
    }
    @Test void rawMalformedPrivateDuplicateUtf8AndOversizedBodiesCannotIssue()throws Exception {
        var active=active();String token=csrf(active.client),valid=encode(issue(active,"malformed"));
        for(String invalid:List.of(valid+"{}",valid.replace("\"studentId\":\"student\"","\"studentId\":\"student\",\"studentId\":\"student\""),"null","[]","{}"))assertEquals(400,send(active.client,"POST",ROUTE,invalid,token,"application/json").statusCode());
        var privateClaim=new LinkedHashMap<>(issue(active,"private"));privateClaim.put("accountId","forged");assertEquals(400,post(active.client,ROUTE,privateClaim).statusCode());
        assertEquals(400,send(active.client,"POST",ROUTE+"?x=1",valid,token,"application/json").statusCode());assertEquals(415,send(active.client,"POST",ROUTE,valid,token,"text/plain").statusCode());
        assertEquals(413,send(active.client,"POST",ROUTE,"x".repeat(8193),token,"application/json").statusCode());
        var bytes=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+ROUTE)).timeout(Duration.ofSeconds(15)).header("X-CSRF-TOKEN",token).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{(byte)0xc3,0x28})).build();
        assertEquals(400,active.client.http.send(bytes,HttpResponse.BodyHandlers.ofString()).statusCode());assertEquals(0,bindings());
    }
    @Test void concurrentExactRequestHasOneIssueAndSevenCanonicalDuplicates()throws Exception {
        var active=active();String token=csrf(active.client),payload=encode(issue(active,"concurrent"));var pool=Executors.newFixedThreadPool(4);
        try {
            var futures=new ArrayList<Future<HttpResponse<String>>>();for(int i=0;i<8;i++)futures.add(pool.submit(()->send(active.client,"POST",ROUTE,payload,token,"application/json")));
            var statuses=new ArrayList<String>();var streamIds=new HashSet<String>();for(var future:futures){var response=future.get(20,TimeUnit.SECONDS);assertEquals(200,response.statusCode());var result=ObservationCaptureStreamWire.result(body(response));statuses.add((String)result.get("status"));streamIds.add((String)object(result.get("binding")).get("captureStreamId"));}
            assertEquals(1,Collections.frequency(statuses,"issued"));assertEquals(7,Collections.frequency(statuses,"duplicate"));assertEquals(1,streamIds.size());assertEquals(1,bindings());assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));
        }finally{pool.shutdownNow();}
    }
    @Test void actualLeaseAndSessionExpiryCannotCreateStreamRows()throws Exception {
        var active=active();String token=csrf(active.client),payload=encode(issue(active,"expired"));
        jdbc.update("UPDATE rhv_device_connection_version SET expires_at=? WHERE device_id=? AND is_current",Timestamp.from(Instant.now().minusMillis(1)),active.device);
        var expired=send(active.client,"POST",ROUTE,payload,token,"application/json");assertEquals(403,expired.statusCode());assertEquals("device_denied",body(expired).get("reason"));assertEquals(0,bindings());
        jdbc.update("UPDATE rhv_device_connection_version SET expires_at=? WHERE device_id=? AND is_current",Timestamp.from(Instant.now().plusSeconds(60)),active.device);
        assertEquals(1,jdbc.update("UPDATE SPRING_SESSION SET LAST_ACCESS_TIME=0,EXPIRY_TIME=0 WHERE PRINCIPAL_NAME='student'"));
        var denied=send(active.client,"POST",ROUTE,payload,token,"application/json");assertTrue(denied.statusCode()==401||denied.statusCode()==403);String code=(String)body(denied).get("code");assertTrue("unauthenticated".equals(code)||"csrf_rejected".equals(code),denied::body);assertEquals(0,bindings());
    }
    @Test void incompleteAndAbortedHttpBodiesCannotIssueAndAdmissionRecovers()throws Exception {
        var active=active();String token=csrf(active.client);
        try(var socket=partial(active.client,token)) {
            socket.setSoTimeout(8000);var input=socket.getInputStream();var headers=new StringBuilder();
            while(!headers.toString().endsWith("\r\n\r\n")&&headers.length()<8192){int next=input.read();assertTrue(next>=0);headers.append((char)next);}
            assertTrue(headers.toString().startsWith("HTTP/1.1 503"));assertEquals(0,bindings());
        }
        try(var aborted=partial(active.client,token)) { /* Only source preparation; never opened by the offline probe. */ }
        assertEquals(200,post(active.client,ROUTE,issue(active,"after-abort")).statusCode());assertEquals(1,bindings());
    }
    Socket partial(Client client,String token)throws Exception {
        var socket=new Socket("127.0.0.1",port);String cookie=client.cookies.getCookieStore().getCookies().stream().filter(value->!value.hasExpired()).map(value->value.getName()+"="+value.getValue()).collect(java.util.stream.Collectors.joining("; "));
        String headers="POST "+ROUTE+" HTTP/1.1\r\nHost: 127.0.0.1:"+port+"\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: 100\r\nX-CSRF-TOKEN: "+token+"\r\nCookie: "+cookie+"\r\n\r\n{";
        socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));socket.getOutputStream().flush();return socket;
    }
}
