package com.runnershigh.service.devices;
import static org.assertj.core.api.Assertions.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.ObjectMapper;
@Testcontainers
// A generous test-only idle period separates Spring Session wall time from the advancing device clock.
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.hikari.maximum-pool-size=2","server.servlet.session.timeout=2d","rhv.auth.absolute-timeout=3d","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false","rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=2"
}
)
@Import(DeviceIntegrationTest.Configuration.class)
class DeviceIntegrationTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("device_http").withUsername("test").withPassword("test").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    @DynamicPropertySource static void db(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",MYSQL::getJdbcUrl);
        r.add("spring.datasource.username",MYSQL::getUsername);
        r.add("spring.datasource.password",MYSQL::getPassword);
    }
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired MutableClock clock;
    @Autowired DeviceService service;
    @Autowired DevicePolicy policy;
    @Autowired com.runnershigh.service.access.SessionBoundTransactions tx;
    static String hash;
    static final String PASSWORD="fixture-password-only";
    final ObjectMapper json=new ObjectMapper();
    @TestConfiguration(proxyBeanMethods=false)static class Configuration{
        @Bean @Primary MutableClock deviceClock(){
            return new MutableClock();
        }
        @Bean LimitProbe limitProbe(JdbcTemplate jdbc,com.runnershigh.service.access.SessionBoundTransactions tx,DevicePolicy policy){return new LimitProbe(jdbc,tx,policy);}
        @Bean Probe deviceProbe(DeviceService service,com.runnershigh.service.access.SessionBoundTransactions tx,MutableClock clock,JdbcTemplate jdbc,DevicePolicy policy){
            return new Probe(service,tx,clock,jdbc,policy);
        }
    }
    @org.springframework.web.bind.annotation.RestController @org.springframework.boot.test.context.TestComponent static final class Probe{
        final DeviceService service;
        final com.runnershigh.service.access.SessionBoundTransactions tx;
        final MutableClock clock;
        final JdbcTemplate jdbc;
        final DevicePolicy policy;
        Probe(DeviceService s,com.runnershigh.service.access.SessionBoundTransactions t,MutableClock c,JdbcTemplate j,DevicePolicy p){
            service=s;
            tx=t;
            clock=c;
            jdbc=j;
            policy=p;
        }
        @org.springframework.web.bind.annotation.PostMapping("/api/student-devices/test-authority/{device}/{mode}") Object verify(@org.springframework.security.core.annotation.AuthenticationPrincipal com.runnershigh.service.auth.AccountPrincipal actor,jakarta.servlet.http.HttpServletRequest request,@org.springframework.web.bind.annotation.PathVariable String device,@org.springframework.web.bind.annotation.PathVariable String mode){
            String proof=Arrays.stream(request.getCookies()).filter(c->c.getName().equals(policy.cookieName())).map(jakarta.servlet.http.Cookie::getValue).findFirst().orElse(null);
            String action=mode.startsWith("roster")?"roster.read":mode.startsWith("observation")?"observation.write":"study.write";
            return tx.execute(actor,request.getSession(false),action,"facility-a","student-a",ctx->{
                if(mode.equals("roster-only"))return Map.of("allowed",true);
                var selected=mode.equals("recreated")?new DeviceService(jdbc,tx,policy):service;
                boolean observation=mode.equals("observation")||mode.equals("observation-cross")||mode.equals("study-observation")||mode.equals("roster-observation");
                var verified=observation?selected.authorizeObservation(ctx,"facility-a","student-a",device,proof)
                        :selected.authorizeCurrent(ctx,"facility-a","student-a",device,proof);
                if(mode.equals("cross")||mode.equals("observation-cross")){
                    jdbc.update("UPDATE rhv_device_registration SET revision=revision+1 WHERE device_id=?",device);
                    clock.advance(Duration.ofMinutes(10));
                }
                return verified;
            }
            );
        }
    }
    @org.springframework.web.bind.annotation.RestController @org.springframework.boot.test.context.TestComponent static final class LimitProbe {
        final JdbcTemplate jdbc; final com.runnershigh.service.access.SessionBoundTransactions tx; final DevicePolicy policy;
        LimitProbe(JdbcTemplate j,com.runnershigh.service.access.SessionBoundTransactions t,DevicePolicy p){jdbc=j;tx=t;policy=p;}
        @org.springframework.web.bind.annotation.PostMapping("/api/student-devices/test-limits/{device}/{kind}") Object limited(@org.springframework.security.core.annotation.AuthenticationPrincipal com.runnershigh.service.auth.AccountPrincipal actor,jakarta.servlet.http.HttpServletRequest request,@org.springframework.web.bind.annotation.PathVariable String device,@org.springframework.web.bind.annotation.PathVariable String kind){
            var limited=new DevicePolicy(policy.enrollmentTtl(),policy.connectionLease(),policy.receiptTtl(),policy.maxActivePerAccount(),kind.equals("records")?1:policy.maxRecords(),kind.equals("connections")?1:policy.maxConnections(),Set.of("receipts","renewal-receipts").contains(kind)?1:policy.maxReceipts(),policy.maxJsonBytes(),policy.cookieName(),policy.cookieSecure());
            var service=new DeviceService(jdbc,tx,limited);String proof=Arrays.stream(request.getCookies()).filter(c->c.getName().equals(policy.cookieName())).map(jakarta.servlet.http.Cookie::getValue).findFirst().orElse(null);
            if(kind.equals("records"))return service.register(actor,request.getSession(false),proof,"facility-a","student-a",UUID.randomUUID().toString()).view();
            return service.connect(actor,request.getSession(false),proof,"facility-a","student-a",device,UUID.randomUUID().toString(),1,kind.equals("renewal-receipts")?1L:null);
        }
    }
    static final class MutableClock extends Clock{
        volatile Instant value=Instant.now().truncatedTo(ChronoUnit.MILLIS);
        void reset(){
            // Keep the login limiter clock monotonic across tests that advance lease time.
            Instant real=Instant.now().truncatedTo(ChronoUnit.MILLIS);
            value=(value.isAfter(real)?value:real).plusSeconds(61).truncatedTo(ChronoUnit.MILLIS);
        }
        void advance(Duration d){
            value=value.plus(d);
        }
        @Override public Instant instant(){
            return value;
        }
        @Override public ZoneId getZone(){
            return ZoneOffset.UTC;
        }
        @Override public Clock withZone(ZoneId z){
            return this;
        }
    }
    record Client(HttpClient http,CookieManager cookies){
    }
    Client client(){
        var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);
        return new Client(HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build(),cookies);
    }
    HttpResponse<String> request(Client c,String method,String path,String data,String token,String content)throws Exception{
        var b=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15));
        if(token!=null)b.header("X-CSRF-TOKEN",token);
        if(content!=null)b.header("Content-Type",content);
        return c.http.send(b.method(method,data==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(data)).build(),HttpResponse.BodyHandlers.ofString());
    }
    @SuppressWarnings("unchecked")Map<String,Object> body(HttpResponse<String>r)throws Exception{
        return json.readValue(r.body(),Map.class);
    }
    String csrf(Client c)throws Exception{
        var r=request(c,"GET","/api/auth/csrf",null,null,null);
        assertThat(r.statusCode()).isEqualTo(200);
        return(String)body(r).get("token");
    }
    Client login(String who)throws Exception{
        var c=client();
        login(c,who);
        return c;
    }
    void login(Client c,String who)throws Exception{
        var r=request(c,"POST","/api/auth/login","username="+who+".login&password="+URLEncoder.encode(PASSWORD,StandardCharsets.UTF_8),csrf(c),"application/x-www-form-urlencoded");
        assertThat(r.statusCode()).isEqualTo(204);
        csrf(c);
    }
    HttpResponse<String> post(Client c,String path,Map<String,Object>b)throws Exception{
        return request(c,"POST",path,json.writeValueAsString(b),csrf(c),"application/json");
    }
    Map<String,Object> scope(String request){
        return new LinkedHashMap<>(Map.of("facilityId","facility-a","studentId","student-a","requestId",request));
    }
    Map<String,Object> mutation(String request,long revision){
        var b=scope(request);
        b.put("expectedRegistrationRevision",revision);
        return b;
    }
    Map<String,Object> renewal(String request,Object revision){
        var b=mutation(request,1);
        b.put("renewalOfConnectionRevision",revision);
        return b;
    }
    int renewalCount(){
        return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_connection_version WHERE renewed_at_ms IS NOT NULL",Integer.class);
    }
    String register(Client c,String request)throws Exception{
        var r=post(c,"/api/student-devices/register",scope(request));
        assertThat(r.statusCode()).isIn(200,201);
        return(String)body(r).get("deviceId");
    }
    String path(String id,String op){
        return"/api/student-devices/"+id+"/"+op;
    }
    @BeforeEach void seed(){
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
        clock.reset();
        for(String table:List.of("rhv_device_receipt","rhv_device_connection_version","rhv_device_registration","rhv_device_enrollment","rhv_roster_snapshot","SPRING_SESSION_ATTRIBUTES","SPRING_SESSION","rhv_access_grant WHERE grant_kind='student_assignment'","rhv_access_grant WHERE grant_kind='membership'","rhv_student","rhv_facility","rhv_account"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");
        if(hash==null)hash=encoder.encode(PASSWORD);
        for(String account:List.of("student","other","teacher","admin"))jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",account,account+".login",hash,Timestamp.from(clock.instant().minusSeconds(10)));
        for(String f:List.of("facility-a","facility-b"))jdbc.update("INSERT INTO rhv_facility VALUES (?,?,'active')",f,f);
        jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','Student A','active'),('student-b','facility-b','Student B','active')");
        for(String[]m:List.of(new String[]{
            "student","facility-a","student","student-a"
        }
        ,new String[]{
            "other","facility-b","student","student-b"
        }
        ,new String[]{
            "teacher","facility-a","teacher",null
        }
        ,new String[]{
            "admin","facility-a","facility_admin",null
        }
        ))jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,?,?,?,NULL)","m-"+m[0],m[0],m[1],m[2],m[3],Timestamp.from(clock.instant().minusSeconds(5)));
    }
    @Test void registerConnectReplayDisconnectRevokeAndPublicWire()throws Exception{
        var c=login("student");
        var reg=post(c,"/api/student-devices/register",scope("register-one"));
        assertThat(reg.statusCode()).isEqualTo(201);
        String id=(String)body(reg).get("deviceId");
        String header=reg.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(header.contains("HttpOnly")&&header.contains("Path=/")&&header.contains("SameSite=Lax")&&!header.contains("Domain=")).isTrue();
        assertThat(body(reg).keySet()).containsExactlyInAnyOrder("schemaVersion","deviceId","facilityId","studentId","registrationRevision","registeredAt","expiresAt","revokedAt","checkedAt","status");
        assertThat(jdbc.queryForObject("SELECT secret_digest FROM rhv_device_enrollment",String.class).matches("[0-9a-f]{64}")).isTrue();
        var same=post(c,"/api/student-devices/register",scope("register-one"));
        assertThat(same.statusCode()).isEqualTo(200);
        assertThat(body(same).get("deviceId")).isEqualTo(id);
        assertThat(same.headers().allValues("Set-Cookie")).isEmpty();
        var conn=post(c,path(id,"connect"),mutation("connect-one",1));
        assertThat(conn.statusCode()).isEqualTo(200);
        assertThat(body(conn).get("connectionRevision")).isEqualTo(1);
        assertThat(body(post(c,path(id,"connect"),mutation("connect-one",1))).get("connectionRevision")).isEqualTo(1);
        var get=request(c,"GET",path(id,"connection")+"?facilityId=facility-a&studentId=student-a",null,null,null);
        assertThat(get.statusCode()).isEqualTo(200);
        var d=mutation("disconnect-one",1);
        d.put("expectedConnectionRevision",1);
        var disconnected=post(c,path(id,"disconnect"),d);
        assertThat(disconnected.statusCode()).isEqualTo(200);
        assertThat(body(disconnected).get("status")).isEqualTo("disconnected");
        assertThat(body(post(c,path(id,"disconnect"),d)).get("connectionRevision")).isEqualTo(2);
        assertThat(post(c,path(id,"connect"),mutation("connect-two",1)).statusCode()).isEqualTo(200);
        var revoked=post(c,path(id,"revoke"),mutation("revoke-one",1));
        assertThat(revoked.statusCode()).isEqualTo(200);
        assertThat(body(revoked).get("status")).isEqualTo("revoked");
        assertThat(post(c,path(id,"connect"),mutation("after-revoke",2)).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class)).isEqualTo(1L);
        var captures=List.of(Map.of("kind","registration","data",body(reg)),Map.of("kind","connection","data",body(conn)),Map.of("kind","connection","data",body(disconnected)),Map.of("kind","registration","data",body(revoked)));
        Path output=Path.of("build","test-fixtures","device-wire-responses.json");
        Files.createDirectories(output.getParent());
        Files.writeString(output,json.writeValueAsString(captures));
    }
    @Test void automaticRenewalArchivesAnActiveRevisionAndReplaysWithoutASecondMarker()throws Exception{
        var c=login("student");
        String id=register(c,"renewal-register");
        assertThat(post(c,path(id,"connect"),mutation("plain-connect",1)).statusCode()).isEqualTo(200);
        assertThat(renewalCount()).isZero();
        clock.advance(policy.connectionLease().dividedBy(2));
        var automatic=renewal("automatic",1);
        var renewed=post(c,path(id,"connect"),automatic);
        assertThat(renewed.statusCode()).isEqualTo(200);
        assertThat(body(renewed)).containsEntry("connectionRevision",2).doesNotContainKey("renewalOfConnectionRevision");
        var replay=post(c,path(id,"connect"),automatic);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(body(replay)).isEqualTo(body(renewed));
        assertThat(renewalCount()).isEqualTo(1);
        assertThat(jdbc.queryForMap("""
                SELECT revision AS from_revision, revision+1 AS to_revision, renewed_at_ms,closed_at_ms
                FROM rhv_device_connection_version WHERE renewed_at_ms IS NOT NULL
                """)).containsEntry("from_revision",1L).containsEntry("to_revision",2L)
                        .containsEntry("renewed_at_ms",clock.instant().toEpochMilli())
                        .containsEntry("closed_at_ms",clock.instant().toEpochMilli());
        assertThat(body(post(c,path(id,"connect"),renewal("automatic",2))).get("code")).isEqualTo("request_conflict");
        assertThat(body(post(c,path(id,"connect"),mutation("automatic",1))).get("code")).isEqualTo("request_conflict");
        assertThat(body(post(c,path(id,"connect"),renewal("plain-connect",2))).get("code")).isEqualTo("request_conflict");
        clock.advance(Duration.ofSeconds(1));
        var current = post(c,path(id,"connect"),automatic);
        assertThat(current.statusCode()).isEqualTo(200);
        assertThat(body(current)).containsEntry("connectionRevision",2);
        assertThat(body(current).get("checkedAt")).isNotEqualTo(body(renewed).get("checkedAt"));
        var manual = post(c,path(id,"connect"),mutation("plain-next",1));
        assertThat(manual.statusCode()).isEqualTo(200);
        var superseded = post(c,path(id,"connect"),automatic);
        assertThat(superseded.statusCode()).isEqualTo(200);
        assertThat(body(superseded)).isEqualTo(body(manual)).containsEntry("connectionRevision",3);
        assertThat(renewalCount()).isEqualTo(1);
    }
    @Test void renewalRequiresTheCurrentUnexpiredConnectionAndStrictInput()throws Exception{
        var c=login("student");
        String id=register(c,"renewal-input");
        String connect=path(id,"connect");
        String disconnect=path(id,"disconnect");
        assertThat(body(post(c,connect,renewal("no-connection",1))).get("code")).isEqualTo("not_connected");
        assertThat(post(c,connect,mutation("connect-for-renewal",1)).statusCode()).isEqualTo(200);
        for(Object invalid:Arrays.asList(null,"1",true,0,-1,1.5,9007199254740992L)){
            assertThat(post(c,connect,renewal("invalid-input",invalid)).statusCode()).isEqualTo(400);
        }
        var extra=renewal("extra-key",1);
        extra.put("future",true);
        assertThat(post(c,connect,extra).statusCode()).isEqualTo(400);
        var otherAction=renewal("wrong-action",1);
        otherAction.put("expectedConnectionRevision",1);
        assertThat(post(c,disconnect,otherAction).statusCode()).isEqualTo(400);
        assertThat(body(post(c,connect,renewal("future-revision",2))).get("code")).isEqualTo("version_conflict");
        var stop=mutation("disconnect-for-renewal",1);
        stop.put("expectedConnectionRevision",1);
        assertThat(post(c,disconnect,stop).statusCode()).isEqualTo(200);
        assertThat(post(c,connect,renewal("disconnected-grant",2)).statusCode()).isEqualTo(403);
        assertThat(body(post(c,connect,mutation("manual-reconnect",1))).get("connectionRevision")).isEqualTo(3);
        assertThat(body(post(c,connect,renewal("stale-revision",2))).get("code")).isEqualTo("version_conflict");
        clock.advance(policy.connectionLease());
        assertThat(post(c,connect,renewal("expired-grant",3)).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(3L);
        assertThat(renewalCount()).isZero();
    }
    @Test void competingRenewalsCanAdvanceOnlyOneConnectionRevision()throws Exception{
        var c=login("student");
        String id=register(c,"competing-renewals");
        String connect=path(id,"connect");
        assertThat(post(c,connect,mutation("begin",1)).statusCode()).isEqualTo(200);
        String token=csrf(c);
        String aBody=json.writeValueAsString(renewal("renewal-a",1));
        String bBody=json.writeValueAsString(renewal("renewal-b",1));
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var a=executor.submit(()->request(c,"POST",connect,aBody,token,"application/json").statusCode());
            var b=executor.submit(()->request(c,"POST",connect,bBody,token,"application/json").statusCode());
            assertThat(List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS))).containsExactlyInAnyOrder(200,409);
        }
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(2L);
        assertThat(renewalCount()).isEqualTo(1);
    }
    @Test void sameStudentOtherBrowserAndForeignActorsCannotClaimDevice()throws Exception{
        var owner=login("student");
        String id=register(owner,"owner");
        assertThat(post(owner,path(id,"connect"),mutation("owner-connect",1)).statusCode()).isEqualTo(200);
        var otherBrowser=login("student");
        assertThat(post(otherBrowser,path(id,"connect"),mutation("stolen",1)).statusCode()).isEqualTo(403);
        for(String who:List.of("teacher","admin","other")){
            var c=login(who);
            assertThat(post(c,"/api/student-devices/register",scope("forged-"+who)).statusCode()).isEqualTo(403);
        }
        assertThat(post(owner,path(id,"connect"),Map.of("facilityId","facility-b","studentId","student-b","requestId","foreign","expectedRegistrationRevision",1)).statusCode()).isEqualTo(403);
        String second=register(otherBrowser,"separate-browser");
        assertThat(second).isNotEqualTo(id);
    }
    @Test void lostCookieAndReloginDoNotReplayPastAuthority()throws Exception{
        var c=login("student");
        String id=register(c,"lost");
        assertThat(post(c,path(id,"connect"),mutation("old-connect",1)).statusCode()).isEqualTo(200);
        var lost=login("student");
        assertThat(post(lost,"/api/student-devices/register",scope("lost")).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_enrollment",Integer.class)).isEqualTo(1);
        assertThat(request(c,"POST","/api/auth/logout","",csrf(c),"application/x-www-form-urlencoded").statusCode()).isEqualTo(204);
        login(c,"student");
        assertThat(request(c,"GET",path(id,"connection")+"?facilityId=facility-a&studentId=student-a",null,null,null).statusCode()).isEqualTo(409);
        assertThat(post(c,path(id,"connect"),mutation("old-connect",1)).statusCode()).isEqualTo(409);
        assertThat(post(c,path(id,"connect"),mutation("new-connect",1)).statusCode()).isEqualTo(200);
    }
    @Test void expirationAndProofCorruptionNeverBecomeVerified()throws Exception{
        var c=login("student");
        String id=register(c,"expire");
        assertThat(post(c,path(id,"connect"),mutation("connect",1)).statusCode()).isEqualTo(200);
        clock.advance(Duration.ofMinutes(10));
        var r=request(c,"GET",path(id,"connection")+"?facilityId=facility-a&studentId=student-a",null,null,null);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(body(r).get("status")).isEqualTo("expired");
        jdbc.update("UPDATE rhv_device_enrollment SET secret_digest='malformed'");
        assertThat(post(c,path(id,"connect"),mutation("bad-db",1)).statusCode()).isEqualTo(503);
    }
    @Test void strictInputAndDuplicateCookiesAreRejectedBeforeCreation()throws Exception{
        var c=login("student");
        var b=scope("extra");
        b.put("role","student");
        assertThat(post(c,"/api/student-devices/register",b).statusCode()).isEqualTo(400);
        assertThat(request(c,"POST","/api/student-devices/register","{\"facilityId\":\"facility-a\",\"facilityId\":\"facility-a\",\"studentId\":\"student-a\",\"requestId\":\"x\"}",csrf(c),"application/json").statusCode()).isEqualTo(400);
        assertThat(request(c,"POST","/api/student-devices/register"," ".repeat(8193),csrf(c),"application/json").statusCode()).isEqualTo(400);
        var malformed=new HttpCookie("RHV_DEVICE_LOCAL","bad");
        malformed.setPath("/");
        c.cookies.getCookieStore().add(URI.create("http://127.0.0.1:"+port),malformed);
        assertThat(post(c,"/api/student-devices/register",scope("bad-cookie")).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_registration",Integer.class)).isEqualTo(0);
    }
    @Test void concurrentFirstRegisterWithoutSharedProofHasOneCommitAndNoSecretRecovery()throws Exception{
        var c=login("student");
        String token=csrf(c);
        String data=json.writeValueAsString(scope("concurrent"));
        URI uri=URI.create("http://127.0.0.1:"+port+"/api/student-devices/register");
        String cookies=String.join("; ",c.cookies.get(uri,Map.of()).get("Cookie"));
        var fixed=HttpRequest.newBuilder(uri).header("Cookie",cookies).header("X-CSRF-TOKEN",token).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(data)).build();
        var isolated=HttpClient.newBuilder().build();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var a=executor.submit(()->isolated.send(fixed,HttpResponse.BodyHandlers.discarding()).statusCode());
            var b=executor.submit(()->isolated.send(fixed,HttpResponse.BodyHandlers.discarding()).statusCode());
            assertThat(List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS))).containsExactlyInAnyOrder(201,403);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_registration",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_enrollment",Integer.class)).isEqualTo(1);
    }
    @Test void storedRelationsSurviveServiceReconstructionAndCapacityIsExplicit()throws Exception{
        var c=login("student");
        String id=register(c,"persist");
        assertThat(post(c,path(id,"connect"),mutation("connect-persist",1)).statusCode()).isEqualTo(200);
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/recreated",Map.of()).statusCode()).isEqualTo(200);
        for(int i=0;
        i<policy.maxActivePerAccount()-1;
        i++){
            var next=login("student");
            register(next,"capacity-"+i);
        }
        var extra=login("student");
        assertThat(post(extra,"/api/student-devices/register",scope("capacity-full")).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_registration",Integer.class)).isEqualTo(policy.maxActivePerAccount());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_enrollment",Integer.class)).isEqualTo(policy.maxActivePerAccount());
    }
    @Test void currentAuthorityAndCommitBoundaryAreEnforced()throws Exception{
        var c=login("student");
        String id=register(c,"authority");
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/read",Map.of()).statusCode()).isEqualTo(403);
        assertThat(post(c,path(id,"connect"),mutation("authority-connect",1)).statusCode()).isEqualTo(200);
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/read",Map.of()).statusCode()).isEqualTo(200);
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/cross",Map.of()).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_registration WHERE device_id=?",Long.class,id)).isEqualTo(1L);
    }
    @Test void observationAuthorityKeepsItsActionAndCurrentDeviceSessionBoundary()throws Exception{
        var c=login("student");
        String id=register(c,"observation-authority");
        String authority="/api/student-devices/test-authority/"+id+"/";
        assertThat(post(c,authority+"observation",Map.of()).statusCode()).isEqualTo(403);
        assertThat(post(c,path(id,"connect"),mutation("observation-connect",1)).statusCode()).isEqualTo(200);
        var verified=post(c,authority+"observation",Map.of());
        assertThat(verified.statusCode()).isEqualTo(200);
        assertThat(body(verified)).containsEntry("facilityId","facility-a").containsEntry("studentId","student-a").containsEntry("deviceId",id).containsEntry("accountId","student");
        for(String mode:List.of("observation-study","study-observation","roster","roster-observation"))
            assertThat(post(c,authority+mode,Map.of()).statusCode()).as("action boundary %s",mode).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(1L);

        // A current authenticated session without the registration cookie is not device authority.
        var proofCookie=c.cookies.getCookieStore().getCookies().stream().filter(cookie->cookie.getName().equals(policy.cookieName())).findFirst().orElseThrow();
        for(var uri:List.copyOf(c.cookies.getCookieStore().getURIs()))c.cookies.getCookieStore().remove(uri,proofCookie);
        assertThat(post(c,authority+"observation",Map.of()).statusCode()).isEqualTo(403);
        c.cookies.getCookieStore().add(URI.create("http://127.0.0.1:"+port),proofCookie);
        assertThat(post(c,authority+"observation",Map.of()).statusCode()).isEqualTo(200);

        // The callback mutates a row, then crosses the lease boundary before commit.
        assertThat(post(c,authority+"observation-cross",Map.of()).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_registration WHERE device_id=?",Long.class,id)).isEqualTo(1L);
        assertThat(post(c,authority+"observation",Map.of()).statusCode()).isEqualTo(403);
        assertThat(post(c,path(id,"connect"),mutation("observation-reconnect",1)).statusCode()).isEqualTo(200);
        assertThat(post(c,authority+"observation",Map.of()).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(2L);

        var token=csrf(c);
        assertThat(request(c,"POST","/api/auth/logout",null,token,null).statusCode()).isEqualTo(204);
        assertThat(post(c,authority+"observation",Map.of()).statusCode()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(2L);
    }
    @Test void expiredGrantSurvivesCleanupWhileSessionLivesAndRejectsStaleDisconnect()throws Exception{
        var c=login("student");
        String id=register(c,"aba");
        assertThat(post(c,path(id,"connect"),mutation("first-connect",1)).statusCode()).isEqualTo(200);
        clock.advance(Duration.ofMinutes(10));
        jdbc.update("DELETE FROM rhv_device_receipt");
        var reconnect=post(c,path(id,"connect"),mutation("next-connect",1));
        assertThat(reconnect.statusCode()).isEqualTo(200);
        assertThat(((Number)body(reconnect).get("connectionRevision")).longValue()).isEqualTo(2L);
        var stale=mutation("stale-disconnect",1);
        stale.put("expectedConnectionRevision",1);
        assertThat(post(c,path(id,"disconnect"),stale).statusCode()).isEqualTo(409);
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/read",Map.of()).statusCode()).isEqualTo(200);
    }
    @Test void subMillisecondClockKeepsStoredAndWireTimesOrdered()throws Exception{
        clock.value=clock.value.truncatedTo(ChronoUnit.SECONDS).plusNanos(123999000);
        var c=login("student");
        String id=register(c,"precise");
        var r=post(c,path(id,"connect"),mutation("precise-connect",1));
        assertThat(r.statusCode()).isEqualTo(200);
        var view=body(r);
        assertThat(Instant.parse((String)view.get("connectedAt"))).isBeforeOrEqualTo(Instant.parse((String)view.get("checkedAt")));
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/read",Map.of()).statusCode()).isEqualTo(200);
    }
    @Test void provenRelationReuseAndReplayHaveCurrentState()throws Exception{
        var c=login("student");
        String id=register(c,"original");
        assertThat(register(c,"reuse")).isEqualTo(id);
        assertThat(register(c,"reuse")).isEqualTo(id);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_registration",Integer.class)).isEqualTo(1);
        assertThat(post(c,path(id,"connect"),mutation("reuse",1)).statusCode()).isEqualTo(409);
    }
    @Test void scopeAndAuthenticationChangesCannotReuseConnectedAuthority()throws Exception{
        var c=login("student");
        String id=register(c,"scope-change");
        assertThat(post(c,path(id,"connect"),mutation("before-scope-change",1)).statusCode()).isEqualTo(200);
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND account_id='student'",Timestamp.from(clock.instant()));
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/read",Map.of()).statusCode()).isEqualTo(403);
        jdbc.update("UPDATE rhv_access_grant SET valid_until=NULL WHERE grant_kind='membership' AND account_id='student'");
        String token=csrf(c);
        jdbc.update("UPDATE rhv_account SET auth_version=auth_version+1 WHERE account_id='student'");
        assertThat(request(c,"POST",path(id,"connect"),json.writeValueAsString(mutation("after-password-reset",1)),token,"application/json").statusCode()).isEqualTo(401);
    }
    @Test void exactSessionExpiryAndTamperedGrantFailClosed()throws Exception{
        var c=login("student");
        String id=register(c,"session-expiry");
        assertThat(post(c,path(id,"connect"),mutation("grant",1)).statusCode()).isEqualTo(200);
        jdbc.update("UPDATE rhv_device_connection_version SET auth_version=auth_version+1 WHERE is_current");
        assertThat(post(c,path(id,"connect"),mutation("bad-grant",1)).statusCode()).isEqualTo(503);
        jdbc.update("UPDATE rhv_device_connection_version SET auth_version=1 WHERE is_current");
        String token=csrf(c);
        jdbc.update("UPDATE SPRING_SESSION SET EXPIRY_TIME=?",clock.instant().toEpochMilli());
        assertThat(request(c,"POST",path(id,"connect"),json.writeValueAsString(mutation("expired-session",1)),token,"application/json").statusCode()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(1L);
    }
    @Test void simultaneousConnectAndRevokeNeverLeaveActiveGrant()throws Exception{
        var c=login("student");
        String id=register(c,"concurrent-revoke");
        String token=csrf(c);
        String connect=json.writeValueAsString(mutation("parallel-connect",1));
        String revoke=json.writeValueAsString(mutation("parallel-revoke",1));
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var a=executor.submit(()->request(c,"POST",path(id,"connect"),connect,token,"application/json").statusCode());
            var b=executor.submit(()->request(c,"POST",path(id,"revoke"),revoke,token,"application/json").statusCode());
            assertThat(a.get(20,TimeUnit.SECONDS)).isIn(200,403);
            assertThat(b.get(20,TimeUnit.SECONDS)).isEqualTo(200);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_connection_version WHERE is_current AND disconnected_at IS NULL",Integer.class)).isEqualTo(0);
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/read",Map.of()).statusCode()).isEqualTo(403);
    }
    @Test void independentRecordReceiptAndConnectionCapsRollbackAtomically()throws Exception{
        var a=login("student");String first=register(a,"caps-first");
        var b=login("student");assertThat(post(b,"/api/student-devices/test-limits/unused/records",Map.of()).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_enrollment",Integer.class)).isEqualTo(1);
        assertThat(post(a,"/api/student-devices/test-limits/"+first+"/receipts",Map.of()).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_connection_version WHERE is_current",Integer.class)).isEqualTo(0);
        assertThat(post(a,path(first,"connect"),mutation("caps-connect",1)).statusCode()).isEqualTo(200);
        assertThat(post(a,"/api/student-devices/test-limits/"+first+"/renewal-receipts",Map.of()).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(1L);
        assertThat(renewalCount()).isZero();
        String second=register(b,"caps-second");assertThat(post(b,"/api/student-devices/test-limits/"+second+"/connections",Map.of()).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_connection_version WHERE is_current",Integer.class)).isEqualTo(1);
        assertThat(post(a,path(first,"revoke"),mutation("caps-revoke",1)).statusCode()).isEqualTo(200);
        assertThat(post(a,"/api/student-devices/test-limits/unused/records",Map.of()).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_registration",Integer.class)).isEqualTo(2);
    }
    @Test void safeCleanupPreservesHistoryAndRemovesOnlyDeadSessionGrant()throws Exception{
        var a=login("student");String first=register(a,"cleanup-history");assertThat(post(a,path(first,"connect"),mutation("cleanup-connect",1)).statusCode()).isEqualTo(200);
        assertThat(request(a,"POST","/api/auth/logout","",csrf(a),"application/x-www-form-urlencoded").statusCode()).isEqualTo(204);
        clock.advance(Duration.ofMinutes(11));jdbc.update("UPDATE rhv_device_receipt SET created_at=?,expires_at=?",Timestamp.from(clock.instant().minus(Duration.ofDays(2))),Timestamp.from(clock.instant().minus(Duration.ofDays(1))));var b=login("student");String second=register(b,"cleanup-next");assertThat(post(b,path(second,"connect"),mutation("cleanup-next-connect",1)).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_connection_version WHERE is_current AND device_id=?",Integer.class,first)).isEqualTo(0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_registration WHERE device_id=? AND student_id='student-a'",Integer.class,first)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_enrollment",Integer.class)).isEqualTo(2);
    }
    @Test void tamperedCanonicalProofAndDuplicateQueryNeverAuthorize()throws Exception{
        var c=login("student");String id=register(c,"tampered");assertThat(post(c,path(id,"connect"),mutation("tamper-connect",1)).statusCode()).isEqualTo(200);
        assertThat(request(c,"GET",path(id,"connection")+"?facilityId=facility-a&facilityId=facility-a&studentId=student-a",null,null,null).statusCode()).isEqualTo(400);
        var proof=c.cookies.getCookieStore().getCookies().stream().filter(x->x.getName().equals(policy.cookieName())).findFirst().orElseThrow();String value=proof.getValue();char ch=value.charAt(37)=='A'?'B':'A';proof.setValue(value.substring(0,37)+ch+value.substring(38));
        assertThat(post(c,path(id,"connect"),mutation("tampered-connect",1)).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(1L);
    }

    @Test void teacherReadContextCannotStandInForCurrentStudentWriteAuthority()throws Exception{
        var c=login("student");String id=register(c,"action-binding");
        assertThat(post(c,path(id,"connect"),mutation("action-connect",1)).statusCode()).isEqualTo(200);
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND account_id='student'",Timestamp.from(clock.instant()));
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','student-now-teacher','student','facility-a','teacher',NULL,?,NULL)",Timestamp.from(clock.instant().minusSeconds(5)));
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','student-now-assigned','student','facility-a','student-a',?,NULL)",Timestamp.from(clock.instant().minusSeconds(5)));
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/roster-only",Map.of()).statusCode()).isEqualTo(200);
        assertThat(post(c,"/api/student-devices/test-authority/"+id+"/roster",Map.of()).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT revision FROM rhv_device_connection_version WHERE is_current",Long.class)).isEqualTo(1L);
    }

}
