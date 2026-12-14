package com.runnershigh.service.auth;

import static org.assertj.core.api.Assertions.*;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;
import com.runnershigh.service.access.AccessService;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.servlet.session.timeout=30m", "rhv.auth.absolute-timeout=10m",
    "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m",
    "rhv.auth.login-max-tracked-origins=100", "rhv.auth.login-max-concurrent=2",
    "server.tomcat.max-http-form-post-size=2KB"
})
@Import(AuthenticationIntegrationTest.Configuration.class)
class AuthenticationIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")).withCommand("--skip-log-bin")
            .withDatabaseName("authentication_test").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
    }
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired AuthAccountRepository accounts;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MutableClock clock;
    private static final String PASSWORD = "test-only-correct-password";
    private static String hash;
    private final ObjectMapper json = new ObjectMapper();

    @TestConfiguration(proxyBeanMethods = false)
    static class Configuration {
        @Bean @Primary MutableClock testClock() { return new MutableClock(); }
        @Bean ResourceEndpoint resourceEndpoint(AccessService access) { return new ResourceEndpoint(access); }
    }
    static class MutableClock extends Clock {
        private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        void reset() { now = Instant.now().truncatedTo(ChronoUnit.MILLIS); }
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
    @RestController @TestComponent
    static class ResourceEndpoint {
        private final AccessService access;
        ResourceEndpoint(AccessService access) { this.access = access; }
        @GetMapping("/api/test/resource") ResponseEntity<?> read(@AuthenticationPrincipal AccountPrincipal principal,
                @RequestParam String action, @RequestParam String facilityId,
                @RequestParam(required = false) String studentId) {
            var decision = access.authorize(principal.accountId(), action, facilityId, studentId, Instant.now());
            return ResponseEntity.status(decision.allowed() ? 200 : 403).body(decision);
        }
    }
    private record Client(HttpClient http, CookieManager cookies) {}
    private Client client() {
        var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        return new Client(HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(5)).build(), cookies);
    }
    private HttpResponse<String> get(Client client, String path) throws Exception {
        return client.http().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> post(Client client, String path, String body, String csrf) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/x-www-form-urlencoded");
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        return client.http().send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    @SuppressWarnings("unchecked") private Map<String, Object> body(HttpResponse<String> response) throws Exception {
        return json.readValue(response.body(), Map.class);
    }
    private String csrf(Client client) throws Exception {
        var response = get(client, "/api/auth/csrf"); assertThat(response.statusCode()).isEqualTo(200);
        assertThat(body(response).get("headerName")).isEqualTo("X-CSRF-TOKEN");
        return (String) body(response).get("token");
    }
    private String encoded(String login, String password) {
        return "username=" + URLEncoder.encode(login, StandardCharsets.UTF_8) + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
    }
    private Client login(String login) throws Exception {
        var client = client(); var response = post(client, "/api/auth/login", encoded(login, PASSWORD), csrf(client));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(204); return client;
    }
    private String cookie(Client client) {
        return client.cookies().getCookieStore().getCookies().stream().filter(c -> c.getName().equals("RHV_SESSION"))
                .map(c -> "RHV_SESSION=" + c.getValue()).findFirst().orElseThrow();
    }
    private void clearData() {
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
        jdbc.update("DELETE FROM SPRING_SESSION_ATTRIBUTES"); jdbc.update("DELETE FROM SPRING_SESSION");
        jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment'"); jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='membership'");
        jdbc.update("DELETE FROM rhv_student"); jdbc.update("DELETE FROM rhv_facility"); jdbc.update("DELETE FROM rhv_account");
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");
    }
    @BeforeEach void seed() {
        clock.reset(); clearData(); if (hash == null) hash = encoder.encode(PASSWORD);
        for (String id : List.of("student", "teacher", "admin", "other")) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", id, id + ".login", hash, Timestamp.from(clock.instant()));
        }
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility-a','Test A','active'),('facility-b','Test B','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student-a','facility-a','Synthetic A','active'),('student-b','facility-a','Synthetic B','active'),('student-c','facility-b','Synthetic C','active')");
        var before = Timestamp.from(clock.instant().minusSeconds(60));
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-student','student','facility-a','student','student-a',?,NULL)", before);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-teacher','teacher','facility-a','teacher',NULL,?,NULL)", before);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-admin','admin','facility-a','facility_admin',NULL,?,NULL)", before);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-other','other','facility-b','student','student-c',?,NULL)", before);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','a-teacher','teacher','facility-a','student-a',?,NULL)", before);
    }

    @Test void csrfAndSessionFixationProtectRealJdbcLoginWithoutPersistingPassword() throws Exception {
        var c = client(); String oldToken = csrf(c), oldCookie = cookie(c);
        var missing = post(c, "/api/auth/login", encoded("student.login", PASSWORD), null);
        assertThat(missing.statusCode()).isEqualTo(403); assertThat(body(missing).get("code")).isEqualTo("csrf_rejected");
        var success = post(c, "/api/auth/login", encoded("student.login", PASSWORD), oldToken);
        assertThat(success.statusCode()).isEqualTo(204); assertThat(cookie(c)).isNotEqualTo(oldCookie);
        assertThat(success.headers().firstValue("cache-control").orElse("")).contains("no-store");
        assertThat(success.headers().allValues("set-cookie").toString()).contains("HttpOnly", "SameSite=Lax");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME='student'", Long.class)).isEqualTo(1);
        byte[] context = jdbc.queryForObject("SELECT a.ATTRIBUTE_BYTES FROM SPRING_SESSION_ATTRIBUTES a JOIN SPRING_SESSION s ON s.PRIMARY_ID=a.SESSION_PRIMARY_ID WHERE s.PRINCIPAL_NAME='student' AND a.ATTRIBUTE_NAME='SPRING_SECURITY_CONTEXT'", byte[].class);
        assertThat(new String(context, StandardCharsets.ISO_8859_1)).doesNotContain(PASSWORD, "{bcrypt}");
        assertThat(post(c, "/api/auth/logout", "", oldToken).statusCode()).isEqualTo(403);
        assertThat(post(c, "/api/auth/logout", "", csrf(c)).statusCode()).isEqualTo(204);
    }
    @Test void sessionViewUsesCurrentMembershipsAndDoesNotExposeCredentialsOrSessionId() throws Exception {
        var c = login("student.login"); var response = get(c, "/api/auth/session");
        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> view = body(response);
        assertThat(view.keySet()).containsExactlyInAnyOrder("schemaVersion", "accountId", "loginId", "authenticatedAt", "expiresAt", "memberships");
        assertThat(view.get("accountId")).isEqualTo("student");
        assertThat(view.get("authenticatedAt").toString()).matches(".*\\.\\d{3}Z");
        assertThat((List<?>) view.get("memberships")).hasSize(1);
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id='m-student'", Timestamp.from(clock.instant()));
        assertThat((List<?>) body(get(c, "/api/auth/session")).get("memberships")).isEmpty();
    }
    @Test void valid101And128CharacterAccountIdsSurviveLoginSessionLookupAndLogout() throws Exception {
        for (int length : List.of(101, 128)) {
            String accountId = "a".repeat(length), loginId = "boundary" + length + ".login";
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",
                    accountId, loginId, hash, Timestamp.from(clock.instant()));
            var c = client();
            var loggedIn = post(c, "/api/auth/login", encoded(loginId, PASSWORD), csrf(c));
            assertThat(loggedIn.statusCode()).as("valid %s-character account ID login: %s", length, loggedIn.body())
                    .isEqualTo(204);
            var session = get(c, "/api/auth/session");
            assertThat(session.statusCode()).as("session lookup for %s-character account ID", length).isEqualTo(200);
            assertThat(body(session)).containsEntry("accountId", accountId).containsEntry("loginId", loginId);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME=?", Long.class, accountId))
                    .as("full account ID is persisted without truncation").isEqualTo(1);
            assertThat(post(c, "/api/auth/logout", "", csrf(c)).statusCode()).isEqualTo(204);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME=?", Long.class, accountId))
                    .isZero();
            assertThat(get(c, "/api/auth/session").statusCode()).isEqualTo(401);
        }
    }
    @Test void wrongUnknownDisabledAndMalformedCredentialsDoNotAuthenticate() throws Exception {
        var c = client(); String token = csrf(c);
        for (String name : List.of("unknown.login", "student.login", "STUDENT.LOGIN")) {
            var response = post(c, "/api/auth/login", encoded(name, "wrong-password"), token);
            assertThat(response.statusCode()).isEqualTo(401); assertThat(body(response).get("code")).isEqualTo("invalid_credentials");
        }
        jdbc.update("UPDATE rhv_account SET status='disabled' WHERE account_id='student'");
        assertThat(post(c, "/api/auth/login", encoded("student.login", PASSWORD), token).statusCode()).isEqualTo(401);
        assertThat(get(c, "/api/auth/session").statusCode()).isEqualTo(401);
        assertThat(post(c, "/api/auth/login", encoded("teacher.login", PASSWORD) + "&username=admin.login", token).statusCode()).isEqualTo(400);
        assertThat(post(c, "/api/auth/login", encoded("teacher.login", PASSWORD) + "&role=facility_admin", token).statusCode()).isEqualTo(400);
    }
    @Test void logoutDeletesServerSessionAndRejectsReplayedCookie() throws Exception {
        var c = login("student.login"); String oldCookie = cookie(c);
        assertThat(post(c, "/api/auth/logout", "", csrf(c)).statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME='student'", Long.class)).isZero();
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/session"))
                .header("Cookie", oldCookie).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
    }
    @Test void accountDisableAndVersionRevocationImmediatelyInvalidateExistingSessions() throws Exception {
        var student = login("student.login"); var teacher = login("teacher.login");
        jdbc.update("UPDATE rhv_account SET status='disabled' WHERE account_id='student'");
        jdbc.update("UPDATE rhv_account SET auth_version=auth_version+1 WHERE account_id='teacher'");
        assertThat(get(student, "/api/auth/session").statusCode()).isEqualTo(401);
        assertThat(get(teacher, "/api/auth/session").statusCode()).isEqualTo(401);
        jdbc.update("UPDATE rhv_account SET status='active' WHERE account_id='student'");
        assertThat(get(student, "/api/auth/session").statusCode()).isEqualTo(401);
    }
    @Test void absoluteAndJdbcIdleExpiryRejectAtTheirBoundaries() throws Exception {
        var student = login("student.login"); clock.advance(Duration.ofMinutes(10));
        assertThat(get(student, "/api/auth/session").statusCode()).isEqualTo(401);
        clock.reset(); var teacher = login("teacher.login"); long old = System.currentTimeMillis() - 60000;
        jdbc.update("UPDATE SPRING_SESSION SET LAST_ACCESS_TIME=?,MAX_INACTIVE_INTERVAL=1,EXPIRY_TIME=? WHERE PRINCIPAL_NAME='teacher'", old, old + 1000);
        assertThat(get(teacher, "/api/auth/session").statusCode()).isEqualTo(401);
    }
    @Test void realAuthenticatedGuardRejectsOtherStudentsFacilitiesAndForgedRole() throws Exception {
        var student = login("student.login");
        assertThat(get(student, "/api/test/resource?action=study.write&facilityId=facility-a&studentId=student-a").statusCode()).isEqualTo(200);
        assertThat(get(student, "/api/test/resource?action=study.write&facilityId=facility-a&studentId=student-b").statusCode()).isEqualTo(403);
        assertThat(get(student, "/api/test/resource?action=student.read&facilityId=facility-b&studentId=student-c&accountId=admin&role=facility_admin").statusCode()).isEqualTo(403);
        assertThat(get(student, "/api/test/resource?action=report.read&facilityId=facility-a&studentId=student-a").statusCode()).isEqualTo(403);
        var teacher = login("teacher.login");
        assertThat(get(teacher, "/api/test/resource?action=evidence.read&facilityId=facility-a&studentId=student-a").statusCode()).isEqualTo(200);
        assertThat(get(teacher, "/api/test/resource?action=evidence.read&facilityId=facility-a&studentId=student-b").statusCode()).isEqualTo(403);
        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='student_assignment' AND assignment_id='a-teacher'", Timestamp.from(clock.instant()));
        assertThat(get(teacher, "/api/test/resource?action=evidence.read&facilityId=facility-a&studentId=student-a").statusCode()).isEqualTo(403);
        var admin = login("admin.login");
        assertThat(get(admin, "/api/test/resource?action=roster.manage&facilityId=facility-a").statusCode()).isEqualTo(200);
        assertThat(get(admin, "/api/test/resource?action=study.write&facilityId=facility-a&studentId=student-a").statusCode()).isEqualTo(403);
    }
    @Test void databaseFailureIs503AndNeverMasqueradesAsEmptyMemberships() throws Exception {
        var c = login("student.login");
        jdbc.execute("RENAME TABLE rhv_account TO rhv_account_unavailable");
        try {
            var response = get(c, "/api/auth/session"); assertThat(response.statusCode()).isEqualTo(503);
            assertThat(body(response)).containsEntry("code", "temporarily_unavailable");
        } finally { jdbc.execute("RENAME TABLE rhv_account_unavailable TO rhv_account"); }
        assertThat(get(c, "/api/auth/session").statusCode()).isEqualTo(200);
    }
    @Test void jdbcSessionReadFailureReturns503WithoutLeakingDatabaseDetails() throws Exception {
        var c = login("student.login");
        jdbc.execute("RENAME TABLE SPRING_SESSION TO SPRING_SESSION_UNAVAILABLE");
        try {
            var response = get(c, "/api/auth/session");
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(body(response)).containsExactlyEntriesOf(Map.of("code", "temporarily_unavailable"));
            assertThat(response.headers().firstValue("cache-control").orElse("")).contains("no-store");
        } finally { jdbc.execute("RENAME TABLE SPRING_SESSION_UNAVAILABLE TO SPRING_SESSION"); }
        assertThat(get(c, "/api/auth/session").statusCode()).isEqualTo(200);
    }
    @Test void jdbcSessionCommitFailureCannotReturnSuccessfulLogin() throws Exception {
        var c = client(); String token = csrf(c);
        jdbc.execute("ALTER TABLE SPRING_SESSION ADD CONSTRAINT fixture_reject_authenticated_session CHECK (PRINCIPAL_NAME IS NULL)");
        try {
            var response = post(c, "/api/auth/login", encoded("student.login", PASSWORD), token);
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(body(response)).containsExactlyEntriesOf(Map.of("code", "temporarily_unavailable"));
            assertThat(response.headers().firstValue("cache-control").orElse("")).contains("no-store");
        } finally { jdbc.execute("ALTER TABLE SPRING_SESSION DROP CHECK fixture_reject_authenticated_session"); }
        assertThat(get(c, "/api/auth/session").statusCode()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME IS NOT NULL", Long.class)).isZero();
    }
    private InitialAdminBootstrap bootstrap() {
        return new InitialAdminBootstrap(new MockEnvironment(), accounts, encoder, transactions, clock);
    }
    @Test void explicitBootstrapRejectsMissingInputsAndExistingInstallWithoutPartialWrites() {
        clearData(); var bootstrap = bootstrap();
        assertThatThrownBy(() -> bootstrap.bootstrap(null, null, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account", Long.class)).isZero();
        bootstrap.bootstrap("issued.admin", PASSWORD, "new-facility", "Synthetic Academy");
        String storedHash = jdbc.queryForObject("SELECT password_hash FROM rhv_account WHERE login_id='issued.admin'", String.class);
        assertThat(storedHash).isNotEqualTo(PASSWORD); assertThat(encoder.matches(PASSWORD, storedHash)).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_access_grant WHERE grant_kind='membership' AND role='facility_admin'", Long.class)).isEqualTo(1);
        assertThatThrownBy(() -> bootstrap.bootstrap("second.admin", PASSWORD, "second-facility", "Other Academy"))
                .isInstanceOf(IllegalStateException.class).hasMessage("bootstrap_requires_empty_installation");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account", Long.class)).isEqualTo(1);
    }
    @Test void bootstrapRollbackAndConcurrentBootstrapCannotLeavePartialOrDuplicateAdmins() throws Exception {
        clearData(); var bootstrap = bootstrap();
        jdbc.execute("ALTER TABLE rhv_access_grant ADD CONSTRAINT fixture_reject_initial_admin CHECK (role <> 'facility_admin')");
        try { assertThatThrownBy(() -> bootstrap.bootstrap("issued.admin", PASSWORD, "new-facility", "Synthetic Academy"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class); }
        finally { jdbc.execute("ALTER TABLE rhv_access_grant DROP CHECK fixture_reject_initial_admin"); }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_facility", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0", Long.class)).isEqualTo(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { try { bootstrap.bootstrap("one.admin", PASSWORD, "one-facility", "One"); return true; } catch (IllegalStateException expected) { return false; } });
            var second = executor.submit(() -> { try { bootstrap.bootstrap("two.admin", PASSWORD, "two-facility", "Two"); return true; } catch (IllegalStateException expected) { return false; } });
            assertThat(first.get() ^ second.get()).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account", Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_facility", Long.class)).isEqualTo(1);
    }
}
