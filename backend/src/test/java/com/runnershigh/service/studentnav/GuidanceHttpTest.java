package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

/** 학습 성향 진단·선택과목 추천: 실제 HTTP + 팀 세션 인증 + MySQL(SPEC-018-WI-07). */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.maximum-pool-size=4", "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
        "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m", "rhv.auth.login-max-tracked-origins=100",
        "rhv.auth.login-max-concurrent=4", "rhv.supervision.sweep-enabled=false", "rhv.student-nav.retention-enabled=false"
})
class GuidanceHttpTest {

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("student_guidance_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String PASSWORD = "fixture-password-only";
    static String passwordHash;

    @Value("${local.server.port}")
    int port;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    GuidanceCatalog catalog;

    @BeforeEach
    void seed() {
        for (String t : List.of("rhv_nav_guidance_history", "rhv_nav_preferences", "rhv_access_grant WHERE grant_kind='student_assignment'", "rhv_access_grant WHERE grant_kind='membership'", "rhv_student", "rhv_facility", "rhv_account")) {
            jdbc.update("DELETE FROM " + t);
        }
        jdbc.update("DELETE FROM SPRING_SESSION");
        if (passwordHash == null) passwordHash = encoder.encode(PASSWORD);
        Instant before = Instant.now().minusSeconds(86_400);
        for (String a : List.of("student", "other", "teacher")) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", a, a + ".login", passwordHash, Timestamp.from(before));
        }
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','학생','active'),('other','facility','다른 학생','active')");
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-s','student','facility','student','student',?,NULL)", Timestamp.from(before));
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-o','other','facility','student','other',?,NULL)", Timestamp.from(before));
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-t','teacher','facility','teacher',NULL,?,NULL)", Timestamp.from(before));
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");
    }

    record Client(HttpClient http) {
    }

    HttpResponse<String> send(Client c, String method, String path, String body, String csrf, String type) throws Exception {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
        if (csrf != null) r.header("X-CSRF-TOKEN", csrf);
        if (type != null) r.header("Content-Type", type);
        return c.http().send(r.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    String csrf(Client c) throws Exception {
        return (String) json(send(c, "GET", "/api/auth/csrf", null, null, null)).get("token");
    }

    Client login(String who) throws Exception {
        Client c = new Client(HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(5)).build());
        assertEquals(204, send(c, "POST", "/api/auth/login", "username=" + who + ".login&password=" + PASSWORD, csrf(c),
                "application/x-www-form-urlencoded").statusCode());
        return c;
    }

    HttpResponse<String> call(Client c, String method, String path, Object body) throws Exception {
        return send(c, method, path, JSON.writeValueAsString(body), csrf(c), "application/json");
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> json(HttpResponse<String> r) {
        return JSON.readValue(r.body(), Map.class);
    }

    @SuppressWarnings("unchecked")
    @Test
    void 진단은_모든_문항에_답해야_저장되고_본인만_결과를_본다() throws Exception {
        Client s = login("student");
        Map<String, Object> view = json(send(s, "GET", "/api/student-nav/assessment", null, null, null));
        assertEquals(true, view.get("example"));
        List<Map<String, Object>> qs = (List<Map<String, Object>>) view.get("questions");
        assertEquals(12, qs.size());
        assertNull(view.get("latest"));
        assertTrue(!view.toString().contains("scores"), "채점표는 화면에 내려 보내지 않는다");

        Map<String, Object> partial = Map.of("version", view.get("version"), "answers", Map.of("q01", "a"));
        assertEquals(400, call(s, "POST", "/api/student-nav/assessment/results", partial).statusCode());
        assertEquals(409, call(s, "POST", "/api/student-nav/assessment/results", Map.of("version", "old", "answers", Map.of())).statusCode());

        Map<String, String> answers = new LinkedHashMap<>();
        for (Map<String, Object> q : qs) answers.put((String) q.get("id"), "a");
        var r = call(s, "POST", "/api/student-nav/assessment/results", Map.of("version", view.get("version"), "answers", answers));
        assertEquals(200, r.statusCode(), r.body());
        List<Map<String, Object>> top = (List<Map<String, Object>>) json(r).get("top");
        assertEquals(3, top.size());
        assertNotNull(top.get(0).get("label"));

        Map<String, Object> again = json(send(s, "GET", "/api/student-nav/assessment", null, null, null));
        assertEquals(json(r).get("resultId"), ((Map<String, Object>) again.get("latest")).get("resultId"));
        Map<String, Object> other = json(send(login("other"), "GET", "/api/student-nav/assessment", null, null, null));
        assertNull(other.get("latest"));
        assertEquals(403, send(login("teacher"), "GET", "/api/student-nav/assessment", null, null, null).statusCode());
    }

    @SuppressWarnings("unchecked")
    @Test
    void 진로와_흥미를_입력하면_추천과_이력이_남고_자기보고는_검사한다() throws Exception {
        Client s = login("student");
        // 입력 전: 진로·흥미가 없으면 추천하지 않음
        var empty = call(s, "POST", "/api/student-nav/subject-guidance/recommendations", Map.of("grade", 2));
        assertEquals(200, empty.statusCode(), empty.body());
        assertEquals("needs_input", ((Map<String, Object>) json(empty).get("result")).get("status"));

        assertEquals(400, call(s, "PUT", "/api/student-nav/subject-guidance/careers", Map.of("careers", List.of("NOPE"))).statusCode());
        assertEquals(200, call(s, "PUT", "/api/student-nav/subject-guidance/careers", Map.of("careers", List.of("AI_SW"))).statusCode());
        assertEquals(400, call(s, "PUT", "/api/student-nav/subject-guidance/self-reports",
                Map.of("items", List.of(Map.of("subjectCode", "INFO", "achievementScale", "SCORE_100", "achievementValue", 101)))).statusCode());
        var saved = call(s, "PUT", "/api/student-nav/subject-guidance/self-reports", Map.of("items", List.of(
                Map.of("subjectCode", "INFO", "interest", 5, "achievementScale", "LEVEL_AE", "achievementValue", "A"),
                Map.of("subjectCode", "PROB_STAT", "interest", 4))));
        assertEquals(200, saved.statusCode(), saved.body());
        assertEquals(2, ((List<?>) json(saved).get("selfReports")).size());

        var rec = call(s, "POST", "/api/student-nav/subject-guidance/recommendations", Map.of("grade", 2));
        assertEquals(200, rec.statusCode(), rec.body());
        Map<String, Object> result = (Map<String, Object>) json(rec).get("result");
        assertEquals("ok", result.get("status"));
        List<Map<String, Object>> recs = (List<Map<String, Object>>) result.get("recommendations");
        assertEquals("INFO", recs.get(0).get("subjectCode"));
        assertEquals(1.0, ((Number) recs.get(0).get("score")).doubleValue());
        assertEquals(catalog.catalog().version(), json(rec).get("catalogVersion"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_nav_guidance_history WHERE student_id='student' AND kind='RECOMMENDATION'", Integer.class));

        Map<String, Object> g = json(send(s, "GET", "/api/student-nav/subject-guidance", null, null, null));
        assertEquals(List.of("AI_SW"), g.get("careers"));
        assertEquals(json(rec).get("recommendationId"), ((Map<String, Object>) g.get("latest")).get("recommendationId"));
        Map<String, Object> other = json(send(login("other"), "GET", "/api/student-nav/subject-guidance", null, null, null));
        assertNull(other.get("latest"));
        assertEquals(List.of(), other.get("careers"));
    }
}
