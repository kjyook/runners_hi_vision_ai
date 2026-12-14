package com.runnershigh.service.roster;

import static org.assertj.core.api.Assertions.*;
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
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
 "server.servlet.session.timeout=30m","rhv.auth.absolute-timeout=12h","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
 "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=1000","rhv.auth.login-max-concurrent=2",
 "rhv.roster.max-rows=3"})
@Import(RosterIntegrationTest.Configuration.class)
class RosterIntegrationTest {
 @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin").withDatabaseName("roster_test").withUsername("test").withPassword("test").withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
 @DynamicPropertySource static void database(DynamicPropertyRegistry p) { p.add("spring.datasource.url",MYSQL::getJdbcUrl);p.add("spring.datasource.username",MYSQL::getUsername);p.add("spring.datasource.password",MYSQL::getPassword); }
 @Value("${local.server.port}") int port;
 @Autowired JdbcTemplate jdbc;@Autowired PasswordEncoder encoder;@Autowired TestClock clock;
 static final String PASSWORD="test-roster-correct-password";static String hash;
 static final ObjectMapper JSON=new ObjectMapper();static final List<Object> WIRES=Collections.synchronizedList(new ArrayList<>());
 @TestConfiguration static class Configuration { @Bean @Primary TestClock rosterClock(){return new TestClock();} }
 static class TestClock extends Clock { volatile Instant value;TestClock(){reset();}void reset(){value=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);}void advance(long seconds){value=value.plusSeconds(seconds);}@Override public Instant instant(){return value;}@Override public ZoneId getZone(){return ZoneOffset.UTC;}@Override public Clock withZone(ZoneId zone){return this;} }
 record Client(HttpClient http,CookieManager cookies){}
 Client client(){var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);return new Client(HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build(),cookies);}
 HttpResponse<String> get(Client c,String path)throws Exception{return c.http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15)).GET().build(),HttpResponse.BodyHandlers.ofString());}
 @SuppressWarnings("unchecked") Map<String,Object> body(HttpResponse<String> r)throws Exception{return JSON.readValue(r.body(),Map.class);}
 String csrf(Client c)throws Exception{var r=get(c,"/api/auth/csrf");assertThat(r.statusCode()).isEqualTo(200);return (String)body(r).get("token");}
 HttpResponse<String> send(Client c,String method,String path,Object value)throws Exception{return raw(c,method,path,JSON.writeValueAsString(value));}
 HttpResponse<String> raw(Client c,String method,String path,String value)throws Exception{return c.http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15)).header("Content-Type","application/json").header("X-CSRF-TOKEN",csrf(c)).method(method,HttpRequest.BodyPublishers.ofString(value)).build(),HttpResponse.BodyHandlers.ofString());}
 Client login(String user)throws Exception{return login(user,PASSWORD);}
 Client login(String user,String password)throws Exception{var c=client();var r=c.http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/auth/login")).header("Content-Type","application/x-www-form-urlencoded").header("X-CSRF-TOKEN",csrf(c)).POST(HttpRequest.BodyPublishers.ofString("username="+URLEncoder.encode(user,StandardCharsets.UTF_8)+"&password="+URLEncoder.encode(password,StandardCharsets.UTF_8))).build(),HttpResponse.BodyHandlers.ofString());assertThat(r.statusCode()).as(r.body()).isEqualTo(204);csrf(c);return c;}
 String version(){return "directory-v"+jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0",Long.class);}
 String api(String suffix){return "/api/facilities/facility-a/"+suffix;}
 Map<String,Object> mutation(Object... entries){var b=RosterService.map("expectedDirectoryVersion",version());b.putAll(RosterService.map(entries));return b;}
 void wire(String kind,HttpResponse<String> response)throws Exception{WIRES.add(RosterService.map("kind",kind,"data",body(response)));}
 @BeforeEach void seed(){clock.reset();jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");jdbc.update("DELETE FROM rhv_roster_snapshot");jdbc.update("DELETE FROM SPRING_SESSION");jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment'");jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='membership'");jdbc.update("DELETE FROM rhv_student");jdbc.update("DELETE FROM rhv_facility");jdbc.update("DELETE FROM rhv_account");jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");if(hash==null)hash=encoder.encode(PASSWORD);
  for(String a:List.of("admin","teacher","student","other","cross"))jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",a,a,hash,Timestamp.from(clock.instant().minusSeconds(3600)));
  jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','시험 학습관','active'),('facility-b','다른 학습관','active')");
  jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','학생 가','active'),('student-b','facility-a','학생 나','active')");
  member("admin-member","admin","facility-a","facility_admin",null);member("teacher-member","teacher","facility-a","teacher",null);member("student-member","student","facility-a","student","student-a");member("other-member","other","facility-b","facility_admin",null);member("cross-a","cross","facility-a","teacher",null);member("cross-b","cross","facility-b","teacher",null);
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','assignment-a','teacher','facility-a','student-a',?,NULL)",Timestamp.from(clock.instant().minusSeconds(3600)));
 }
 void member(String id,String account,String facility,String role,String student){jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,?,?,?,NULL)",id,account,facility,role,student,Timestamp.from(clock.instant().minusSeconds(3600)));}
 @AfterAll static void saveWires()throws Exception{String path=System.getenv("RHV_TEST_WIRE_OUTPUT");if(path!=null){Path p=Path.of(path);Files.createDirectories(p.getParent());Files.writeString(p,JSON.writeValueAsString(WIRES));}}
 @Test void issuanceLoginSnapshotUpdateAssignmentAndTeacherLifecycle()throws Exception{
  var admin=login("admin");var created=send(admin,"POST",api("students"),mutation("loginId","issued.student","initialPassword",PASSWORD,"displayName","동명이인"));assertThat(created.statusCode()).as(created.body()).isEqualTo(201);wire("createdStudent",created);String id=(String)((Map<?,?>)body(created).get("student")).get("studentId");var student=login("issued.student");assertThat(get(student,"/api/auth/session").statusCode()).isEqualTo(200);
  var teacher=send(admin,"POST",api("teachers"),mutation("loginId","issued.teacher","initialPassword",PASSWORD));assertThat(teacher.statusCode()).as(teacher.body()).isEqualTo(201);wire("createdTeacher",teacher);String account=(String)body(teacher).get("accountId"),membership=(String)body(teacher).get("membershipId");var tc=login("issued.teacher");
  var assigned=send(admin,"PUT",api("students/"+id+"/teachers"),mutation("teacherAccountIds",List.of(account)));assertThat(assigned.statusCode()).as(assigned.body()).isEqualTo(200);wire("studentTeachers",assigned);
  var snapshot=send(tc,"POST",api("roster-snapshots"),Map.of("limit",1));assertThat(snapshot.statusCode()).as(snapshot.body()).isEqualTo(200);assertThat((List<?>)body(snapshot).get("items")).hasSize(1);wire("rosterPage",snapshot);
  var updated=send(admin,"PUT",api("students/"+id),mutation("displayName","바뀐 이름","status","inactive"));assertThat(updated.statusCode()).isEqualTo(200);wire("updatedStudent",updated);
  assertThat(get(student,"/api/auth/session").statusCode()).isEqualTo(200);assertThat((List<?>)body(get(student,"/api/auth/session")).get("memberships")).isEmpty();
  var managed=get(admin,api("managed-accounts"));assertThat(managed.statusCode()).isEqualTo(200);wire("managedAccounts",managed);
  clock.advance(1);var ended=send(admin,"POST",api("teacher-memberships/"+membership+"/end"),mutation());assertThat(ended.statusCode()).as(ended.body()).isEqualTo(200);wire("directoryVersion",ended);
  assertThat(send(tc,"POST",api("roster-snapshots"),Map.of("limit",1)).statusCode()).isEqualTo(403);
  var activated=send(admin,"POST",api("teachers/"+account+"/activate"),mutation());assertThat(activated.statusCode()).isEqualTo(200);assertThat(body(activated).get("membershipId")).isNotEqualTo(membership);
 }
 @Test void fixedSnapshotSurvivesRenamesAndNewRowsButRejectsForeignOwnershipAndScopeRevocation()throws Exception{
  var admin=login("admin");var first=send(admin,"POST",api("roster-snapshots"),Map.of("limit",1));String snapshot=(String)body(first).get("snapshotId");
  send(admin,"PUT",api("students/student-b"),mutation("displayName","새 이름","status","active"));send(admin,"POST",api("students"),mutation("loginId","third.student","initialPassword",PASSWORD,"displayName","세 번째"));
  var second=get(admin,api("roster-snapshots/"+snapshot+"?offset=1"));assertThat(second.statusCode()).as(second.body()).isEqualTo(200);assertThat(body(second).get("totalCount")).isEqualTo(2);assertThat(((Map<?,?>)((List<?>)body(second).get("items")).getFirst()).get("displayName")).isEqualTo("학생 나");wire("rosterPage",second);
  assertThat(get(login("teacher"),api("roster-snapshots/"+snapshot+"?offset=0")).statusCode()).isEqualTo(403);
  var teacher=login("teacher");String own=(String)body(send(teacher,"POST",api("roster-snapshots"),Map.of("limit",1))).get("snapshotId");
  send(admin,"PUT",api("students/student-a/teachers"),mutation("teacherAccountIds",List.of()));assertThat(get(teacher,api("roster-snapshots/"+own+"?offset=0")).statusCode()).isEqualTo(409);
 }
 @Test void emptyRosterIsReadyWhileExpiredSnapshotsAndDatabaseFailuresStayDistinct()throws Exception{
  var admin=login("admin");jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment'");var teacher=login("teacher");var empty=send(teacher,"POST",api("roster-snapshots"),Map.of("limit",1));assertThat(empty.statusCode()).isEqualTo(200);assertThat(body(empty).get("totalCount")).isEqualTo(0);wire("rosterPage",empty);
  clock.advance(301);assertThat(get(teacher,api("roster-snapshots/"+body(empty).get("snapshotId")+"?offset=0")).statusCode()).isEqualTo(409);
  jdbc.execute("RENAME TABLE rhv_roster_snapshot TO hidden_snapshot");try{var failed=send(admin,"POST",api("roster-snapshots"),Map.of("limit",1));assertThat(failed.statusCode()).isEqualTo(503);assertThat(body(failed).get("reason")).isEqualTo("provider_error");}finally{jdbc.execute("RENAME TABLE hidden_snapshot TO rhv_roster_snapshot");}
 }
 @Test void currentRolesAndStrictJsonRejectPrivilegeForgeryDuplicateKeysAndOversizedChunkedBodies()throws Exception{
  var admin=login("admin");var teacher=login("teacher");assertThat(send(teacher,"POST",api("students"),mutation("loginId","no.student","initialPassword",PASSWORD,"displayName","거부")).statusCode()).isEqualTo(403);
  assertThat(get(admin,"/api/facilities/facility-b/managed-accounts").statusCode()).isEqualTo(403);
  String valid=JSON.writeValueAsString(mutation("loginId","strict.student","initialPassword",PASSWORD,"displayName","학생"));
  assertThat(raw(admin,"POST",api("students"),valid.replace("{","{\"role\":\"facility_admin\",")).statusCode()).isEqualTo(400);
  assertThat(raw(admin,"POST",api("students"),valid.replace("{","{\"loginId\":\"duplicate\",")).statusCode()).isEqualTo(400);
  assertThat(raw(admin,"POST",api("students")," ".repeat(17000)+valid).statusCode()).isEqualTo(400);
  var chunked=admin.http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+api("students"))).header("Content-Type","application/json").header("X-CSRF-TOKEN",csrf(admin)).POST(HttpRequest.BodyPublishers.ofInputStream(()->new java.io.ByteArrayInputStream((" ".repeat(17000)+valid).getBytes(StandardCharsets.UTF_8)))).build(),HttpResponse.BodyHandlers.ofString());assertThat(chunked.statusCode()).isEqualTo(400);
  assertThat(send(admin,"POST",api("roster-snapshots?role=admin"),Map.of("limit",1)).statusCode()).isEqualTo(400);
  assertThat(get(admin,api("managed-accounts?x=1")).statusCode()).isEqualTo(400);
 }
 @Test void duplicateVersionsAndMidMutationFailureRollbackAllRows()throws Exception{
  var admin=login("admin");var request=mutation("loginId","duplicate.student","initialPassword",PASSWORD,"displayName","학생");var first=send(admin,"POST",api("students"),request);assertThat(first.statusCode()).isEqualTo(201);
  assertThat(send(admin,"POST",api("students"),request).statusCode()).isEqualTo(409);
  assertThat(send(admin,"POST",api("students"),mutation("loginId","duplicate.student","initialPassword",PASSWORD,"displayName","학생")).statusCode()).isEqualTo(409);
  String v=version();long accounts=jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account",Long.class);jdbc.execute("ALTER TABLE rhv_access_grant ADD CONSTRAINT fixture_reject_membership CHECK (role<>'teacher' OR account_id IN ('teacher','cross'))");
  try{assertThat(send(admin,"POST",api("teachers"),mutation("loginId","rollback.teacher","initialPassword",PASSWORD)).statusCode()).isEqualTo(503);assertThat(version()).isEqualTo(v);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account",Long.class)).isEqualTo(accounts);}finally{jdbc.execute("ALTER TABLE rhv_access_grant DROP CHECK fixture_reject_membership");}
 }
 @Test void passwordResetIsExclusiveAndSelfChangeRevokesPreviousSessions()throws Exception{
  var admin=login("admin");var teacher=login("teacher");String changed="new-roster-correct-password";
  assertThat(send(admin,"POST",api("managed-accounts/cross/password-reset"),mutation("newPassword",changed)).statusCode()).isEqualTo(403);
  assertThat(send(admin,"POST",api("managed-accounts/admin/password-reset"),mutation("newPassword",changed)).statusCode()).isEqualTo(403);
  assertThat(send(admin,"POST",api("managed-accounts/teacher/password-reset"),mutation("newPassword",changed)).statusCode()).isEqualTo(204);assertThat(get(teacher,"/api/auth/session").statusCode()).isEqualTo(401);
  var current=login("teacher",changed);assertThat(send(current,"POST","/api/auth/change-password",Map.of("currentPassword","x".repeat(100),"newPassword",PASSWORD)).statusCode()).isEqualTo(401);assertThat(send(current,"POST","/api/auth/change-password",Map.of("currentPassword","wrong","newPassword",PASSWORD)).statusCode()).isEqualTo(401);
  assertThat(send(current,"POST","/api/auth/change-password",Map.of("currentPassword",changed,"newPassword",PASSWORD)).statusCode()).isEqualTo(204);assertThat(get(current,"/api/auth/session").statusCode()).isEqualTo(401);assertThat(get(login("teacher"),"/api/auth/session").statusCode()).isEqualTo(200);
 }
 @Test void assignmentChangesKeepHistoryAndRejectInactiveOrForeignTeachers()throws Exception{
  var admin=login("admin");assertThat(send(admin,"PUT",api("students/student-a/teachers"),mutation("teacherAccountIds",List.of("other"))).statusCode()).isEqualTo(409);
  jdbc.update("UPDATE rhv_account SET status='disabled' WHERE account_id='cross'");assertThat(send(admin,"PUT",api("students/student-a/teachers"),mutation("teacherAccountIds",List.of("cross"))).statusCode()).isEqualTo(409);
  var original=jdbc.queryForMap("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='assignment-a'");var result=send(admin,"PUT",api("students/student-a/teachers"),mutation("teacherAccountIds",List.of()));assertThat(result.statusCode()).isEqualTo(200);var after=jdbc.queryForMap("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='assignment-a'");assertThat(after.get("valid_from")).isEqualTo(original.get("valid_from"));assertThat(after.get("valid_until")).isNotNull();assertThat(after.get("student_id")).isEqualTo(original.get("student_id"));
 }
 @Test void futureAssignmentConflictsWithoutClosingCurrentAssignmentOrChangingHistory()throws Exception{
  var admin=login("admin");
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','future-a','cross','facility-a','student-a',?,NULL)",Timestamp.from(clock.instant().plusSeconds(3600)));
  var original=jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' ORDER BY assignment_id");
  String v=version();
  var rejected=send(admin,"PUT",api("students/student-a/teachers"),mutation("teacherAccountIds",List.of("cross")));
  assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(409);
  assertThat(body(rejected).get("code")).isEqualTo("period_conflict");
  assertThat(jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' ORDER BY assignment_id")).isEqualTo(original);
  assertThat(version()).isEqualTo(v);
  assertThat(send(admin,"POST",api("roster-snapshots"),Map.of("limit",1)).statusCode()).isEqualTo(200);
 }
 @Test void managedAccountsKeepsCurrentTeacherCheckedAndEndsOnlyCurrentMembership()throws Exception{
  var admin=login("admin");
  var futureStart=Timestamp.from(clock.instant().plusSeconds(60));
  jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id='teacher-member'",futureStart);
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','scheduled-teacher','teacher','facility-a','teacher',NULL,?,NULL)",futureStart);
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','scheduled-assignment','teacher','facility-a','student-b',?,NULL)",futureStart);
  member("teacher-foreign","teacher","facility-b","teacher",null);
  jdbc.update("INSERT INTO rhv_student VALUES ('foreign-student','facility-b','다른 학생','active')");
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','foreign-assignment','teacher','facility-b','foreign-student',?,NULL)",
      Timestamp.from(clock.instant().minusSeconds(600)));

  var managed=managedAccounts(admin,api("managed-accounts"));
  var selectedTeacher=managedAccount(managed,"teacher");
  assertThat(selectedTeacher.get("membershipId")).isEqualTo("teacher-member");
  assertThat(selectedTeacher.get("membershipActive")).isEqualTo(true);

  var page=send(admin,"POST",api("roster-snapshots"),Map.of("limit",3));
  assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
  var student=((List<?>)body(page).get("items")).stream().map(item->(Map<?,?>)item)
      .filter(item->"student-a".equals(item.get("studentId"))).findFirst().orElseThrow();
  var assigned=(List<?>)student.get("teacherAccountIds");
  var checked=managed.stream()
      .filter(account->"teacher".equals(account.get("role")) && Boolean.TRUE.equals(account.get("membershipActive"))
          && "active".equals(account.get("accountStatus")) && assigned.contains(account.get("accountId")))
      .map(account->(String)account.get("accountId")).toList();
  assertThat(checked).containsExactly("teacher");
  var originalAssignments=jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' ORDER BY assignment_id");
  var saved=send(admin,"PUT",api("students/student-a/teachers"),mutation("teacherAccountIds",checked));
  assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
  assertThat(jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' ORDER BY assignment_id")).isEqualTo(originalAssignments);

  var untouchedMemberships=jdbc.queryForList("""
      SELECT * FROM rhv_access_grant WHERE grant_kind='membership' AND membership_id IN ('scheduled-teacher','teacher-foreign') ORDER BY membership_id
      """);
  var untouchedAssignments=jdbc.queryForList("""
      SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id IN ('scheduled-assignment','foreign-assignment') ORDER BY assignment_id
      """);
  String currentMembership=(String)selectedTeacher.get("membershipId");
  var ended=send(admin,"POST",api("teacher-memberships/"+currentMembership+"/end"),mutation());
  assertThat(ended.statusCode()).as(ended.body()).isEqualTo(200);
  var now=Timestamp.from(clock.instant());
  assertThat(jdbc.queryForObject("SELECT valid_until FROM rhv_access_grant WHERE grant_kind='membership' AND membership_id='teacher-member'",Timestamp.class)).isEqualTo(now);
  assertThat(jdbc.queryForObject("SELECT valid_until FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='assignment-a'",Timestamp.class)).isEqualTo(now);
  assertThat(jdbc.queryForList("""
      SELECT * FROM rhv_access_grant WHERE grant_kind='membership' AND membership_id IN ('scheduled-teacher','teacher-foreign') ORDER BY membership_id
      """)).isEqualTo(untouchedMemberships);
  assertThat(jdbc.queryForList("""
      SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id IN ('scheduled-assignment','foreign-assignment') ORDER BY assignment_id
      """)).isEqualTo(untouchedAssignments);
  var next=managedAccount(managedAccounts(admin,api("managed-accounts")),"teacher");
  assertThat(next.get("membershipId")).isEqualTo("scheduled-teacher");
  assertThat(next.get("membershipActive")).isEqualTo(false);
  var foreign=managedAccount(managedAccounts(login("other"),"/api/facilities/facility-b/managed-accounts"),"teacher");
  assertThat(foreign.get("membershipId")).isEqualTo("teacher-foreign");
  assertThat(foreign.get("membershipActive")).isEqualTo(true);
 }

 @Test void managedAccountsRetainsLatestFallbackAndUsesHalfOpenMembershipPeriods()throws Exception{
  var admin=login("admin");
  var firstStart=Timestamp.from(clock.instant().plusSeconds(30));
  var secondStart=Timestamp.from(clock.instant().plusSeconds(60));
  jdbc.update("UPDATE rhv_access_grant SET valid_from=?,valid_until=? WHERE grant_kind='membership' AND membership_id='teacher-member'",firstStart,secondStart);
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','scheduled-teacher','teacher','facility-a','teacher',NULL,?,NULL)",secondStart);
  jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id='cross-a'",Timestamp.from(clock.instant()));
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','older-ended','cross','facility-a','teacher',NULL,?,?)",
      Timestamp.from(clock.instant().minusSeconds(7200)),Timestamp.from(clock.instant().minusSeconds(3600)));

  var accounts=managedAccounts(admin,api("managed-accounts"));
  var future=managedAccount(accounts,"teacher");
  assertThat(future.get("membershipId")).isEqualTo("scheduled-teacher");
  assertThat(future.get("membershipActive")).isEqualTo(false);
  var ended=managedAccount(accounts,"cross");
  assertThat(ended.get("membershipId")).isEqualTo("cross-a");
  assertThat(ended.get("membershipActive")).isEqualTo(false);

  clock.value=firstStart.toInstant().minusNanos(1);
  var beforeFirst=managedAccount(managedAccounts(admin,api("managed-accounts")),"teacher");
  assertThat(beforeFirst.get("membershipId")).isEqualTo("scheduled-teacher");
  assertThat(beforeFirst.get("membershipActive")).isEqualTo(false);
  clock.value=firstStart.toInstant();
  var first=managedAccount(managedAccounts(admin,api("managed-accounts")),"teacher");
  assertThat(first.get("membershipId")).isEqualTo("teacher-member");
  assertThat(first.get("membershipActive")).isEqualTo(true);
  clock.value=secondStart.toInstant().minusNanos(1);
  var beforeSecond=managedAccount(managedAccounts(admin,api("managed-accounts")),"teacher");
  assertThat(beforeSecond.get("membershipId")).isEqualTo("teacher-member");
  assertThat(beforeSecond.get("membershipActive")).isEqualTo(true);
  clock.value=secondStart.toInstant();
  var second=managedAccount(managedAccounts(admin,api("managed-accounts")),"teacher");
  assertThat(second.get("membershipId")).isEqualTo("scheduled-teacher");
  assertThat(second.get("membershipActive")).isEqualTo(true);
 }

 private List<Map<?,?>> managedAccounts(Client admin,String endpoint)throws Exception{
  var response=get(admin,endpoint);
  assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
  return ((List<?>)body(response).get("accounts")).stream().<Map<?,?>>map(item->(Map<?,?>)item).toList();
 }

 private static Map<?,?> managedAccount(List<Map<?,?>> accounts,String id){
  return accounts.stream().filter(account->id.equals(account.get("accountId"))).findFirst().orElseThrow();
 }

 @Test void endingTeacherMembershipPreservesFutureAssignmentsWithAnotherOverlappingMembership()throws Exception{
  var admin=login("admin");
  Timestamp scheduledStart=Timestamp.from(clock.instant().plusSeconds(7200));
  jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id='teacher-member'",scheduledStart);
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','scheduled-teacher','teacher','facility-a','teacher',NULL,?,NULL)",scheduledStart);
  jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','future-a','teacher','facility-a','student-b',?,?)",
      Timestamp.from(clock.instant().plusSeconds(3600)),scheduledStart);
  var originalMemberships=jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='membership' ORDER BY membership_id");
  var originalAssignments=jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' ORDER BY assignment_id");
  String v=version(), endpoint=api("teacher-memberships/teacher-member/end");
  var rejected=send(admin,"POST",endpoint,mutation());
  assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(409);
  assertThat(body(rejected).get("code")).isEqualTo("period_conflict");
  assertThat(jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='membership' ORDER BY membership_id")).isEqualTo(originalMemberships);
  assertThat(jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' ORDER BY assignment_id")).isEqualTo(originalAssignments);
  assertThat(version()).isEqualTo(v);

  jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='student_assignment' AND assignment_id='future-a'",
      Timestamp.from(clock.instant().plusSeconds(10800)));
  var future=jdbc.queryForMap("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='future-a'");
  var ended=send(admin,"POST",endpoint,mutation());
  assertThat(ended.statusCode()).as(ended.body()).isEqualTo(200);
  assertThat(jdbc.queryForMap("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='future-a'")).isEqualTo(future);
  assertThat(jdbc.queryForObject("SELECT valid_until FROM rhv_access_grant WHERE grant_kind='student_assignment' AND assignment_id='assignment-a'",Timestamp.class))
      .isEqualTo(Timestamp.from(clock.instant()));
  assertThat(send(admin,"POST",api("roster-snapshots"),Map.of("limit",1)).statusCode()).isEqualTo(200);
 }
 @Test void studentIssuanceCannotMakeTheRosterUnreadable()throws Exception{
  var admin=login("admin");
  var atLimit=send(admin,"POST",api("students"),mutation("loginId","limit.student","initialPassword",PASSWORD,"displayName","학생"));
  assertThat(atLimit.statusCode()).as(atLimit.body()).isEqualTo(201);
  String v=version();
  var rejected=send(admin,"POST",api("students"),mutation("loginId","overflow.student","initialPassword",PASSWORD,"displayName","초과"));
  assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(409);
  assertThat(body(rejected).get("code")).isEqualTo("capacity_exceeded");
  assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account WHERE login_id='overflow.student'",Long.class)).isZero();
  assertThat(version()).isEqualTo(v);
  var roster=send(admin,"POST",api("roster-snapshots"),Map.of("limit",1));
  assertThat(roster.statusCode()).as(roster.body()).isEqualTo(200);
  assertThat(body(roster).get("totalCount")).isEqualTo(3);
 }
 @Test void accountIssuanceAndTeacherReactivationRespectTheSameManagedAccountLimit()throws Exception{
  var admin=login("admin");
  Timestamp since=Timestamp.from(clock.instant().minusSeconds(3600));
  List<Object[]> accounts=new ArrayList<>(),memberships=new ArrayList<>();
  for(int i=0;i<996;i++){
   String account="capacity-teacher-"+i;
   accounts.add(new Object[]{account,account,hash,since});
   memberships.add(new Object[]{"capacity-membership-"+i,account,since});
  }
  jdbc.batchUpdate("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",accounts);
  jdbc.batchUpdate("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,'facility-a','teacher',NULL,?,NULL)",memberships);
  var atLimit=send(admin,"POST",api("teachers"),mutation("loginId","limit.teacher","initialPassword",PASSWORD));
  assertThat(atLimit.statusCode()).as(atLimit.body()).isEqualTo(201);
  String v=version();
  var rejected=send(admin,"POST",api("teachers"),mutation("loginId","overflow.teacher","initialPassword",PASSWORD));
  assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(409);
  assertThat(body(rejected).get("code")).isEqualTo("capacity_exceeded");
  assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account WHERE login_id='overflow.teacher'",Long.class)).isZero();
  assertThat(version()).isEqualTo(v);
  assertThat(send(admin,"POST",api("teacher-memberships/cross-a/end"),mutation()).statusCode()).isEqualTo(200);
  assertThat(send(admin,"POST",api("teachers/cross/activate"),mutation()).statusCode()).isEqualTo(200);
  var managed=get(admin,api("managed-accounts"));
  assertThat(managed.statusCode()).as(managed.body()).isEqualTo(200);
  assertThat((List<?>)body(managed).get("accounts")).hasSize(1000);
 }
 @Test void utf8PasswordByteBoundaryIsAppliedBeforeStorage()throws Exception{
  var admin=login("admin");String value="한".repeat(24);var created=send(admin,"POST",api("students"),mutation("loginId","unicode.student","initialPassword",value,"displayName","한글 학생"));assertThat(created.statusCode()).as(created.body()).isEqualTo(201);assertThat(get(login("unicode.student",value),"/api/auth/session").statusCode()).isEqualTo(200);
  assertThat(send(admin,"POST",api("teachers"),mutation("loginId","too.long.teacher","initialPassword","한".repeat(25))).statusCode()).isEqualTo(400);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account WHERE login_id='too.long.teacher'",Long.class)).isZero();
 }
 @Test void cacheCapacityIsExplicitAndNeverSilentlyEvictsActivePages()throws Exception{
  var admin=login("admin");var snapshot=send(admin,"POST",api("roster-snapshots"),Map.of("limit",1));String id=(String)body(snapshot).get("snapshotId");
  for(int n=1;n<1000;n++)jdbc.update("INSERT INTO rhv_roster_snapshot SELECT ?,owner_account_id,facility_id,roster_version,scope_key,effective_at,generated_at,expires_at,page_limit,0,JSON_OBJECT() FROM rhv_roster_snapshot WHERE snapshot_id=?","capacity-"+n,id);
  var full=send(admin,"POST",api("roster-snapshots"),Map.of("limit",1));assertThat(full.statusCode()).as(full.body()).isEqualTo(409);assertThat(body(full).get("code")).isEqualTo("capacity_exceeded");assertThat(get(admin,api("roster-snapshots/"+id+"?offset=0")).statusCode()).isEqualTo(200);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_roster_snapshot",Long.class)).isEqualTo(1000);
 }

 @Test void missingOrCorruptFixedSnapshotRowsNeverShiftOrLeakOtherStudents()throws Exception{
  var admin=login("admin");jdbc.update("INSERT INTO rhv_student VALUES ('foreign-student','facility-b','다른 학습관 학생','active')");
  for(String mutation:List.of(
    "JSON_REMOVE(snapshot_rows,'$.\"0\"')",
    "JSON_REMOVE(snapshot_rows,'$.\"1\"')",
    "JSON_SET(snapshot_rows,'$.\"0\".payload.studentId','student-b')",
    "JSON_SET(snapshot_rows,'$.\"0\".payload.facilityId','facility-b')",
    "JSON_SET(JSON_REMOVE(snapshot_rows,'$.\"1\"'),'$.\"2\"',JSON_EXTRACT(snapshot_rows,'$.\"1\"'))",
    "JSON_SET(snapshot_rows,'$.\"0\".studentId','foreign-student','$.\"0\".payload.studentId','foreign-student')",
    "JSON_ARRAY()")) {
   String id=(String)body(send(admin,"POST",api("roster-snapshots"),Map.of("limit",1))).get("snapshotId");jdbc.update("UPDATE rhv_roster_snapshot SET snapshot_rows="+mutation+" WHERE snapshot_id=?",id);
   var failed=get(admin,api("roster-snapshots/"+id+"?offset=0"));assertThat(failed.statusCode()).as(mutation+" => "+failed.body()).isEqualTo(503);assertThat(body(failed).get("reason")).isEqualTo("provider_error");assertThat(body(failed)).doesNotContainKey("items");
  }
  var teacher=login("teacher");String id=(String)body(send(teacher,"POST",api("roster-snapshots"),Map.of("limit",1))).get("snapshotId");
  jdbc.update("UPDATE rhv_roster_snapshot SET snapshot_rows=JSON_SET(snapshot_rows,'$.\"0\".studentId','student-b','$.\"0\".payload.studentId','student-b') WHERE snapshot_id=?",id);
  assertThat(get(teacher,api("roster-snapshots/"+id+"?offset=0")).statusCode()).isEqualTo(503);
 }

 @Test void sameMillisecondEndIsConflictWithoutRewritingHistory()throws Exception{
  var admin=login("admin");var issued=send(admin,"POST",api("teachers"),mutation("loginId","instant.teacher","initialPassword",PASSWORD));String id=(String)body(issued).get("membershipId");String v=version();
  var ended=send(admin,"POST",api("teacher-memberships/"+id+"/end"),mutation());assertThat(ended.statusCode()).as(ended.body()).isEqualTo(409);assertThat(version()).isEqualTo(v);assertThat(jdbc.queryForMap("SELECT valid_until FROM rhv_access_grant WHERE grant_kind='membership' AND membership_id=?",id).get("valid_until")).isNull();
  clock.advance(1);assertThat(send(admin,"POST",api("teacher-memberships/"+id+"/end"),mutation()).statusCode()).isEqualTo(200);
 }
 @Test void concurrentDuplicateCreationHasOnlyOneCommittedIdentity()throws Exception{
  var admin=login("admin");var b=mutation("loginId","race.student","initialPassword",PASSWORD,"displayName","경합");try(var executor=Executors.newFixedThreadPool(2)){
   var a=executor.submit(()->send(admin,"POST",api("students"),b));var c=executor.submit(()->send(admin,"POST",api("students"),b));assertThat(List.of(a.get(20,TimeUnit.SECONDS).statusCode(),c.get(20,TimeUnit.SECONDS).statusCode())).containsExactlyInAnyOrder(201,409);
  }assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account WHERE login_id='race.student'",Long.class)).isEqualTo(1);
 }
}
