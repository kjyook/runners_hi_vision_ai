package com.runnershigh.service.study;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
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
import static com.runnershigh.service.study.StudyWire.*;

/** Real HTTP + Security + device authority + MySQL. Never substitutes a verified fixture bean. */
@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.hikari.maximum-pool-size=2","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=2",
    "rhv.study.max-concurrent-requests=8","rhv.study.request-timeout=500ms"
})
@org.springframework.context.annotation.Import(StudyHttpTest.ProbeConfiguration.class)
class StudyHttpTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("study_http").withUsername("test").withPassword("test").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    @DynamicPropertySource static void db(DynamicPropertyRegistry registry) { registry.add("spring.datasource.url",MYSQL::getJdbcUrl);registry.add("spring.datasource.username",MYSQL::getUsername);registry.add("spring.datasource.password",MYSQL::getPassword); }
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    static String passwordHash;
    static final String PASSWORD="fixture-password-only";
    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
    static class ProbeConfiguration {
        @org.springframework.context.annotation.Bean CommitProbe studyCommitProbe(JdbcTemplate jdbc,com.runnershigh.service.access.SessionBoundTransactions transactions,com.runnershigh.service.devices.DeviceService devices,com.runnershigh.service.devices.DevicePolicy policy) { return new CommitProbe(jdbc,transactions,devices,policy); }
    }
    @org.springframework.web.bind.annotation.RestController
    @org.springframework.boot.test.context.TestComponent
    static final class CommitProbe {
        final JdbcTemplate jdbc;final com.runnershigh.service.access.SessionBoundTransactions transactions;final com.runnershigh.service.devices.DeviceService devices;final com.runnershigh.service.devices.DevicePolicy policy;
        CommitProbe(JdbcTemplate jdbc,com.runnershigh.service.access.SessionBoundTransactions transactions,com.runnershigh.service.devices.DeviceService devices,com.runnershigh.service.devices.DevicePolicy policy){this.jdbc=jdbc;this.transactions=transactions;this.devices=devices;this.policy=policy;}
        @org.springframework.web.bind.annotation.PostMapping("/api/study/test-commit/{device}/{mode}") Object mutate(@org.springframework.security.core.annotation.AuthenticationPrincipal com.runnershigh.service.auth.AccountPrincipal actor,jakarta.servlet.http.HttpServletRequest request,@org.springframework.web.bind.annotation.PathVariable("device") String device,@org.springframework.web.bind.annotation.PathVariable("mode") String mode) {
            String proof=Arrays.stream(request.getCookies()).filter(cookie->cookie.getName().equals(policy.cookieName())).map(jakarta.servlet.http.Cookie::getValue).findFirst().orElse(null);
            var repository=new MysqlStudyRepository(jdbc,stage->{if(stage.equals("command"))switch(mode){
                case "grant"->jdbc.update("UPDATE rhv_device_connection_version SET expires_at=? WHERE device_id=? AND is_current",Timestamp.from(Instant.now()),device);
                case "membership"->jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND account_id=?",Timestamp.from(Instant.now()),actor.accountId());
                case "session"->jdbc.update("UPDATE SPRING_SESSION SET EXPIRY_TIME=0 WHERE PRINCIPAL_NAME=?",actor.accountId());
                default->throw new IllegalArgumentException("unknown_test_mode");
            }});
            return new StudyService(transactions,devices,repository).command(actor,request.getSession(false),proof,map("schemaVersion",1L,"facilityId","facility","studentId","student","deviceId",device,"clientInstanceId","tab","commandId","commit-expiry-"+mode,"kind","start","expectedRevision",0L,"sessionId",null));
        }
    }
    record Client(HttpClient http,CookieManager cookies) {}
    Client client() { var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);return new Client(HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build(),cookies); }
    HttpResponse<String> send(Client c,String method,String path,String body,String csrf,String contentType) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15));
        if(csrf!=null)request.header("X-CSRF-TOKEN",csrf);if(contentType!=null)request.header("Content-Type",contentType);
        return c.http.send(request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    Map<String,Object> body(HttpResponse<String> response) { return object(json(response.body())); }
    String csrf(Client c) throws Exception { var response=send(c,"GET","/api/auth/csrf",null,null,null);assertEquals(200,response.statusCode());return text(body(response),"token"); }
    Client login(String name) throws Exception { var c=client();assertEquals(204,send(c,"POST","/api/auth/login","username="+name+".login&password="+PASSWORD,csrf(c),"application/x-www-form-urlencoded").statusCode());return c; }
    HttpResponse<String> post(Client c,String path,Object data) throws Exception { return send(c,"POST",path,encode(data),csrf(c),"application/json"); }
    Map<String,Object> deviceScope(String request) { return map("facilityId","facility","studentId","student","requestId",request); }
    String register(Client c) throws Exception { var response=post(c,"/api/student-devices/register",deviceScope(UUID.randomUUID().toString()));assertTrue(response.statusCode()==201||response.statusCode()==200);return text(body(response),"deviceId"); }
    void connect(Client c,String device) throws Exception { assertEquals(200,post(c,"/api/student-devices/"+device+"/connect",map("facilityId","facility","studentId","student","requestId",UUID.randomUUID().toString(),"expectedRegistrationRevision",1L)).statusCode()); }
    Map<String,Object> query(String device) { return map("facilityId","facility","studentId","student","deviceId",device,"clientInstanceId","tab"); }
    Map<String,Object> command(String device,String command,String kind,long revision,String session) { var result=new LinkedHashMap<>(query(device));result.putAll(map("schemaVersion",1L,"commandId",command,"kind",kind,"expectedRevision",revision,"sessionId",session));return result; }
    long commands() { return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_event WHERE command_id IS NOT NULL",Long.class); }
    @BeforeEach void seed() {
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
        for(String table:List.of("rhv_study_event","rhv_study_session","rhv_device_receipt","rhv_device_connection_version","rhv_device_registration","rhv_device_enrollment","rhv_roster_snapshot","SPRING_SESSION_ATTRIBUTES","SPRING_SESSION","rhv_access_grant WHERE grant_kind='student_assignment'","rhv_access_grant WHERE grant_kind='membership'","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");if(passwordHash==null)passwordHash=encoder.encode(PASSWORD);Instant before=Instant.now().minusSeconds(60);
        for(String account:List.of("student","other","teacher","admin"))jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",account,account+".login",passwordHash,Timestamp.from(before));
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active'),('other','facility','Other','active')");
        for(String account:List.of("student","other","teacher","admin"))jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,?,?,?,NULL)","membership-"+account,account,"facility",account.equals("teacher")?"teacher":account.equals("admin")?"facility_admin":"student",account.equals("student")||account.equals("other")?account:null,Timestamp.from(before));
    }
    @Test void realCookieLifecycleAndDuplicateExposeCanonicalPublicWire() throws Exception {
        var c=login("student");String device=register(c);connect(c,device);var captured=new ArrayList<Map<String,Object>>();
        var read=post(c,"/api/study/session/read",query(device));assertEquals(200,read.statusCode());assertNull(object(body(read).get("snapshot")).get("session"));captured.add(map("kind","read","httpStatus",200,"value",body(read)));
        var first=command(device,"start","start",0,null);var start=post(c,"/api/study/session/commands",first);assertEquals(200,start.statusCode());String session=text(body(start),"sessionId");captured.add(map("kind","command","httpStatus",200,"value",body(start)));
        for(var step:List.of(new Object[]{"pause",1L},new Object[]{"resume",2L},new Object[]{"end",3L})) {
            var response=post(c,"/api/study/session/commands",command(device,(String)step[0],(String)step[0],(Long)step[1],session));assertEquals(200,response.statusCode());captured.add(map("kind","command","httpStatus",200,"value",body(response)));
        }
        var duplicate=post(c,"/api/study/session/commands",first);assertEquals("duplicate",body(duplicate).get("status"));assertEquals(body(start).get("eventId"),body(duplicate).get("eventId"));assertEquals("ended",object(object(body(duplicate).get("snapshot")).get("session")).get("state"));assertEquals(4,commands());
        captured.add(map("kind","command","httpStatus",200,"value",body(duplicate)));
        var events=jdbc.query("SELECT record_json FROM rhv_study_event ORDER BY occurred_at_ms,event_id",(r,n)->StudyWire.event(json(r.getString(1))));
        Path file=Path.of("build","test-fixtures","study-wire-responses.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file,encode(map("responses",captured,"events",events)));
        assertEquals(1L,jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class));
    }
    @Test void currentNewDeviceCanEndRevokedOldWriterWithoutChangingOriginalAttribution() throws Exception {
        var old=login("student");String firstDevice=register(old);connect(old,firstDevice);var start=post(old,"/api/study/session/commands",command(firstDevice,"start","start",0,null));assertEquals(200,start.statusCode());String session=text(body(start),"sessionId");
        var current=login("student");String newDevice=register(current);connect(current,newDevice);assertNotEquals(firstDevice,newDevice);
        assertEquals(403,post(current,"/api/study/session/read",query(firstDevice)).statusCode());
        assertEquals(200,post(old,"/api/student-devices/"+firstDevice+"/revoke",map("facilityId","facility","studentId","student","requestId","revoke","expectedRegistrationRevision",1L)).statusCode());
        var pause=post(current,"/api/study/session/commands",command(newDevice,"pause","pause",1,session));assertEquals(409,pause.statusCode());assertEquals("writer_conflict",body(pause).get("reason"));
        var end=post(current,"/api/study/session/commands",command(newDevice,"recover-end","end",1,session));assertEquals(200,end.statusCode());assertEquals(firstDevice,object(object(body(end).get("snapshot")).get("session")).get("deviceId"));
        assertEquals(firstDevice,jdbc.queryForObject("SELECT device_id FROM rhv_study_event WHERE sequence=2",String.class));assertEquals(newDevice,jdbc.queryForObject("SELECT command_device_id FROM rhv_study_event WHERE applied_revision=2",String.class));
    }
    @Test void authenticationCsrfRolesAndForeignStudentCannotAuthorizeReadOrWrites() throws Exception {
        var c=login("student");String device=register(c);connect(c,device);
        var anonymous=client();assertEquals(401,send(anonymous,"POST","/api/study/session/read",encode(query(device)),csrf(anonymous),"application/json").statusCode());
        var csrfFailure=send(c,"POST","/api/study/session/commands",encode(command(device,"bad","start",0,null)),null,"application/json");assertEquals(403,csrfFailure.statusCode());assertEquals("csrf_rejected",body(csrfFailure).get("code"));
        for(String who:List.of("teacher","admin","other"))assertEquals(403,post(login(who),"/api/study/session/read",query(device)).statusCode());
        var foreign=new LinkedHashMap<>(query(device));foreign.put("studentId","other");assertEquals(403,post(c,"/api/study/session/read",foreign).statusCode());assertEquals(0,commands());
    }
    @Test void strictBodyParsingRejectsMalformedTrailingDuplicateUtf8AndOversizedInputs() throws Exception {
        var c=login("student");String device=register(c);connect(c,device);String token=csrf(c);String valid=encode(query(device));
        for(String invalid:List.of(valid+"{}",valid.replace("\"studentId\":\"student\"","\"studentId\":\"student\",\"studentId\":\"student\""),"null","[]","{\"studentId\":1}"))assertEquals(400,send(c,"POST","/api/study/session/read",invalid,token,"application/json").statusCode());
        assertEquals(400,send(c,"POST","/api/study/session/read?unexpected=1",valid,token,"application/json").statusCode());assertEquals(415,send(c,"POST","/api/study/session/read",valid,token,"text/plain").statusCode());assertEquals(413,send(c,"POST","/api/study/session/read","x".repeat(8193),token,"application/json").statusCode());
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/study/session/read")).header("X-CSRF-TOKEN",token).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{(byte)0xc3,0x28})).build();assertEquals(400,c.http.send(request,HttpResponse.BodyHandlers.ofString()).statusCode());assertEquals(0,commands());
    }
    @Test void leaseExpiryAndActualSessionExpiryBlockBeforeAnyStudyWrite() throws Exception {
        var c=login("student");String device=register(c);connect(c,device);String token=csrf(c);
        jdbc.update("UPDATE rhv_device_connection_version SET expires_at=? WHERE is_current",Timestamp.from(Instant.now().minusMillis(1)));
        var expired=send(c,"POST","/api/study/session/commands",encode(command(device,"expired","start",0,null)),token,"application/json");assertEquals(403,expired.statusCode());assertEquals("device_denied",body(expired).get("reason"));assertEquals(0,commands());
        jdbc.update("UPDATE rhv_device_connection_version SET expires_at=? WHERE device_id=? AND is_current",Timestamp.from(Instant.now().plusSeconds(60)),device);
        assertEquals(1,jdbc.update("UPDATE SPRING_SESSION SET LAST_ACCESS_TIME=0,EXPIRY_TIME=0 WHERE PRINCIPAL_NAME='student'"));
        var rejected=send(c,"POST","/api/study/session/read",encode(query(device)),token,"application/json");assertTrue(rejected.statusCode()==401||rejected.statusCode()==403);
        String code=(String)body(rejected).get("code");assertTrue("unauthenticated".equals(code)||"csrf_rejected".equals(code),rejected::body);assertEquals(0,commands());
    }
    @Test void membershipRevocationAndDatabaseCorruptionAreNeverEmptySuccess() throws Exception {
        var c=login("student");String device=register(c);connect(c,device);String token=csrf(c);
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND account_id='student'",Timestamp.from(Instant.now().minusMillis(1)));
        assertEquals(403,send(c,"POST","/api/study/session/commands",encode(command(device,"revoked","start",0,null)),token,"application/json").statusCode());assertEquals(0,commands());
        jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE grant_kind='membership' AND account_id='student'");assertEquals(200,post(c,"/api/study/session/commands",command(device,"start","start",0,null)).statusCode());
        jdbc.update("UPDATE rhv_study_event SET record_json=JSON_SET(record_json,'$.reason.code','tampered')");var corrupted=post(c,"/api/study/session/read",query(device));assertEquals(503,corrupted.statusCode());assertEquals("dependency_failure",body(corrupted).get("reason"));assertEquals(1,commands());
    }
    @Test void concurrentSameCommandHasOneEventAndCurrentDuplicatesWithPoolTwo() throws Exception {
        var c=login("student");String device=register(c);connect(c,device);String token=csrf(c),payload=encode(command(device,"same","start",0,null));
        var pool=Executors.newFixedThreadPool(4);try {
            var futures=new ArrayList<Future<HttpResponse<String>>>();for(int i=0;i<8;i++)futures.add(pool.submit(()->send(c,"POST","/api/study/session/commands",payload,token,"application/json")));
            var statuses=new ArrayList<String>();for(var future:futures){var response=future.get(20,TimeUnit.SECONDS);assertEquals(200,response.statusCode());statuses.add(text(body(response),"status"));}
            assertEquals(1,Collections.frequency(statuses,"applied"));assertEquals(7,Collections.frequency(statuses,"duplicate"));assertEquals(1,commands());
        }finally{pool.shutdownNow();}
    }
    @Test void incompleteAndAbortedHttpBodiesDoNotCallStudyServiceOrLeakAdmission() throws Exception {
        var c=login("student");String device=register(c);connect(c,device);String token=csrf(c);
        try(Socket socket=partial(c,token)) {
            socket.setSoTimeout(5000);var input=socket.getInputStream();var header=new StringBuilder();
            while(!header.toString().endsWith("\r\n\r\n")&&header.length()<8192){int next=input.read();assertTrue(next>=0);header.append((char)next);}
            assertTrue(header.toString().startsWith("HTTP/1.1 503"));assertEquals(0,commands());
        }
        try(Socket aborted=partial(c,token)) { /* Closing a partial body is not an event. */ }
        var read=post(c,"/api/study/session/read",query(device));assertEquals(200,read.statusCode());assertEquals(0,commands());
    }
    @Test void commitTimeGrantMembershipAndActualSessionExpiryRollBackEveryStudyRow() throws Exception {
        var c=login("student");String device=register(c);connect(c,device);Timestamp original=jdbc.queryForObject("SELECT expires_at FROM rhv_device_connection_version WHERE device_id=? AND is_current",Timestamp.class,device);
        for(String mode:List.of("grant","membership","session")) {
            var response=post(c,"/api/study/test-commit/"+device+"/"+mode,map());assertEquals(mode.equals("session")?401:403,response.statusCode(),mode);
            for(String table:List.of("rhv_study_event","rhv_study_session"))assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class),mode+" "+table);
            assertEquals(original,jdbc.queryForObject("SELECT expires_at FROM rhv_device_connection_version WHERE device_id=? AND is_current",Timestamp.class,device));assertNull(jdbc.queryForObject("SELECT valid_until FROM rhv_access_grant WHERE grant_kind='membership' AND account_id='student'",Timestamp.class));
        }
    }
    Socket partial(Client c,String token) throws Exception {
        var socket=new Socket("127.0.0.1",port);String cookie=c.cookies.getCookieStore().getCookies().stream().filter(value->!value.hasExpired()).map(value->value.getName()+"="+value.getValue()).collect(java.util.stream.Collectors.joining("; "));
        String headers="POST /api/study/session/commands HTTP/1.1\r\nHost: 127.0.0.1:"+port+"\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: 100\r\nX-CSRF-TOKEN: "+token+"\r\nCookie: "+cookie+"\r\n\r\n{";socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));socket.getOutputStream().flush();return socket;
    }
}
