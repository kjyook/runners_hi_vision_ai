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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.ObjectMapper;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.servlet.session.timeout=30m", "rhv.auth.absolute-timeout=12h",
    "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m",
    "rhv.auth.login-max-tracked-origins=100", "rhv.auth.login-max-concurrent=2"
})
@Import(MySqlSessionConcurrencyTest.Configuration.class)
class MySqlSessionConcurrencyTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("session_concurrency_test").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
    }
    private static final String PASSWORD = "session-race-test-password";
    private static final String CSRF_ATTRIBUTE = HttpSessionCsrfTokenRepository.class.getName() + ".CSRF_TOKEN";
    private static String hash;
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired FirstCsrfRequests race;
    private final ObjectMapper json = new ObjectMapper();

    @TestConfiguration(proxyBeanMethods = false)
    static class Configuration {
        @Bean FirstCsrfRequests firstCsrfRequests() { return new FirstCsrfRequests(); }
        @Bean WebMvcConfigurer concurrentCsrfRequests(FirstCsrfRequests race) {
            return new WebMvcConfigurer() {
                @Override public void addInterceptors(InterceptorRegistry registry) {
                    registry.addInterceptor(race).addPathPatterns("/api/auth/csrf");
                }
            };
        }
    }
    /** Only schedules requests: both security-validated sessions are loaded before either token is generated. */
    static class FirstCsrfRequests implements HandlerInterceptor {
        private volatile CyclicBarrier barrier;
        void arm() { barrier = new CyclicBarrier(2); }
        void disarm() { barrier = null; }
        @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                throws Exception {
            var current = barrier;
            if (current != null) {
                assertThat(request.getSession(false)).isNotNull();
                assertThat(request.getSession(false).getAttribute(CSRF_ATTRIBUTE)).isNull();
                current.await(10, TimeUnit.SECONDS);
            }
            return true;
        }
    }
    @BeforeEach void seed() {
        jdbc.update("DELETE FROM rhv_report_roster_history WHERE directory_revision>0");
        race.disarm();
        jdbc.update("DELETE FROM rhv_roster_snapshot"); jdbc.update("DELETE FROM SPRING_SESSION");
        jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='student_assignment'"); jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='membership'");
        jdbc.update("DELETE FROM rhv_student"); jdbc.update("DELETE FROM rhv_facility"); jdbc.update("DELETE FROM rhv_account");
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=1 WHERE directory_revision=0");
        if (hash == null) hash = encoder.encode(PASSWORD);
        var before = Timestamp.from(Instant.now().minusSeconds(3600));
        jdbc.update("INSERT INTO rhv_account VALUES ('race-admin','race.admin',?,'active',1,?)", hash, before);
        jdbc.update("INSERT INTO rhv_facility VALUES ('race-facility','Synthetic Academy','active')");
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','race-membership','race-admin','race-facility','facility_admin',NULL,?,NULL)", before);
    }
    private HttpClient client() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(5)).build();
    }
    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> post(HttpClient client, String path, String type, String body, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", type).header("X-CSRF-TOKEN", token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    @SuppressWarnings("unchecked") private Map<String, Object> body(HttpResponse<String> response) {
        return json.readValue(response.body(), Map.class);
    }
    private String csrf(HttpClient client) throws Exception {
        var response = get(client, "/api/auth/csrf");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return (String) body(response).get("token");
    }
    private HttpClient loginWithoutPostLoginCsrf() throws Exception {
        var client = client();
        var response = post(client, "/api/auth/login", "application/x-www-form-urlencoded",
                "username=race.admin&password=" + URLEncoder.encode(PASSWORD, StandardCharsets.UTF_8), csrf(client));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
        // Do not hide the original race by priming a token after login.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES a JOIN SPRING_SESSION s ON s.PRIMARY_ID=a.SESSION_PRIMARY_ID WHERE s.PRINCIPAL_NAME='race-admin' AND a.ATTRIBUTE_NAME=?",
                Long.class, CSRF_ATTRIBUTE)).isZero();
        return client;
    }
    private HttpResponse<String> createTeacher(HttpClient client, String token, String loginId) throws Exception {
        String version = "directory-v" + jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0", Long.class);
        return post(client, "/api/facilities/race-facility/teachers", "application/json", json.writeValueAsString(Map.of(
                "expectedDirectoryVersion", version, "loginId", loginId, "initialPassword", PASSWORD)), token);
    }

    @Test void concurrentFirstCsrfGetsSucceedWhileStaleTokenIsRejectedAndFreshTokenAllowsRosterMutation() throws Exception {
        for (int attempt = 0; attempt < 5; attempt++) {
            var client = loginWithoutPostLoginCsrf();
            List<HttpResponse<String>> responses;
            race.arm();
            try (var executor = Executors.newFixedThreadPool(2)) {
                var first = executor.submit(() -> get(client, "/api/auth/csrf"));
                var second = executor.submit(() -> get(client, "/api/auth/csrf"));
                responses = List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
            } finally { race.disarm(); }
            assertThat(responses).extracting(HttpResponse::statusCode).containsExactly(200, 200);
            var firstMutation = createTeacher(client, (String) body(responses.get(0)).get("token"), "race." + attempt + ".first");
            var secondMutation = createTeacher(client, (String) body(responses.get(1)).get("token"), "race." + attempt + ".second");
            // Official upsert resolves the insert conflict; independently generated tokens can still become stale.
            assertThat(List.of(firstMutation.statusCode(), secondMutation.statusCode())).containsExactlyInAnyOrder(201, 403);
            var rejected = firstMutation.statusCode() == 403 ? firstMutation : secondMutation;
            assertThat(body(rejected)).containsExactlyEntriesOf(Map.of("code", "csrf_rejected"));
            assertThat(createTeacher(client, csrf(client), "race." + attempt + ".fresh").statusCode()).isEqualTo(201);
            assertThat(get(client, "/api/auth/session").statusCode()).isEqualTo(200);
            assertThat(post(client, "/api/auth/logout", "application/x-www-form-urlencoded", "", csrf(client)).statusCode()).isEqualTo(204);
            assertThat(get(client, "/api/auth/session").statusCode()).isEqualTo(401);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account", Long.class)).isEqualTo(11);
    }

    @Test void sessionDeleteFailureStillReturns503AndSuccessfulRetryRevokesSession() throws Exception {
        var client = loginWithoutPostLoginCsrf(); String token = csrf(client);
        jdbc.execute("CREATE TABLE fixture_session_delete_blocker (session_primary_id CHAR(36) PRIMARY KEY, FOREIGN KEY (session_primary_id) REFERENCES SPRING_SESSION(PRIMARY_ID) ON DELETE RESTRICT) ENGINE=InnoDB");
        try {
            jdbc.update("INSERT INTO fixture_session_delete_blocker SELECT PRIMARY_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME='race-admin'");
            var failed = post(client, "/api/auth/logout", "application/x-www-form-urlencoded", "", token);
            assertThat(failed.statusCode()).isEqualTo(503);
            assertThat(body(failed)).containsExactlyEntriesOf(Map.of("code", "temporarily_unavailable"));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME='race-admin'", Long.class)).isEqualTo(1);
        } finally { jdbc.execute("DROP TABLE fixture_session_delete_blocker"); }
        assertThat(post(client, "/api/auth/logout", "application/x-www-form-urlencoded", "", csrf(client)).statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE PRINCIPAL_NAME='race-admin'", Long.class)).isZero();
        assertThat(get(client, "/api/auth/session").statusCode()).isEqualTo(401);
    }
}
