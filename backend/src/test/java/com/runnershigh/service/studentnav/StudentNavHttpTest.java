package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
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

/** 실제 HTTP + 팀 세션 인증 + 팀 학습 세션 기록 + MySQL(SPEC-018-WI-04 AC-04·AC-05·AC-06). */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.maximum-pool-size=4", "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
        "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m", "rhv.auth.login-max-tracked-origins=100",
        "rhv.auth.login-max-concurrent=4", "rhv.supervision.sweep-enabled=false", "rhv.student-nav.retention-enabled=false"
})
class StudentNavHttpTest {

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("student_nav_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String PASSWORD = "fixture-password-only";
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static String passwordHash;

    @Value("${local.server.port}")
    int port;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    PasswordEncoder encoder;

    Instant start, pause, resume;

    @BeforeEach
    void seed() {
        for (String t : List.of("rhv_nav_routine_block", "rhv_nav_routine", "rhv_nav_break_suggestion", "rhv_nav_session_link",
                "rhv_nav_progress_event", "rhv_nav_study_plan", "rhv_nav_subject", "rhv_nav_daily_reflection", "rhv_nav_availability",
                "rhv_nav_focus_hourly", "rhv_nav_focus_day", "rhv_session_event_revision", "rhv_session_event_identity", "rhv_study_state",
                "rhv_device_registration", "rhv_device_enrollment", "rhv_teacher_assignment", "rhv_membership", "rhv_student",
                "rhv_facility", "rhv_account")) {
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
        jdbc.update("INSERT INTO rhv_membership VALUES ('m-s','student','facility','student','student',?,NULL)", Timestamp.from(before));
        jdbc.update("INSERT INTO rhv_membership VALUES ('m-o','other','facility','student','other',?,NULL)", Timestamp.from(before));
        jdbc.update("INSERT INTO rhv_membership VALUES ('m-t','teacher','facility','teacher',NULL,?,NULL)", Timestamp.from(before));
        jdbc.update("UPDATE rhv_directory_version SET revision=revision+1");
        jdbc.update("INSERT INTO rhv_nav_subject VALUES ('subject-math',NULL,'수학',1,?)", Timestamp.from(before));
        jdbc.update("INSERT INTO rhv_device_enrollment VALUES ('enrollment',?,?,?,NULL)", "a".repeat(64), Timestamp.from(before),
                Timestamp.from(before.plusSeconds(7 * 86_400)));
        jdbc.update("INSERT INTO rhv_device_registration VALUES ('device','enrollment','student','facility','student','register',1,?,?,NULL)",
                Timestamp.from(before), Timestamp.from(before.plusSeconds(7 * 86_400)));
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        start = now.minus(Duration.ofMinutes(30));
        pause = now.minus(Duration.ofMinutes(20));
        resume = now.minus(Duration.ofMinutes(10));
        event("e1", 1, "start", start);
        event("e2", 2, "pause", pause);
        event("e3", 3, "resume", resume);
        jdbc.update("INSERT INTO rhv_study_state VALUES ('facility','student',3,'session-1',?)",
                "{\"facilityId\":\"facility\",\"studentId\":\"student\",\"revision\":3,\"session\":{\"sessionId\":\"session-1\",\"deviceId\":\"device\",\"state\":\"active\"}}");
    }

    void event(String id, int seq, String kind, Instant at) {
        jdbc.update("INSERT INTO rhv_session_event_identity VALUES (?,?,?,?,?,?,'study_command')", id, "session-1", seq, "facility", "student", "device");
        jdbc.update("INSERT INTO rhv_session_event_revision (event_id,event_revision,occurred_at_ms,received_at_ms,record_json) VALUES (?,1,?,?,?)",
                id, at.toEpochMilli(), at.toEpochMilli(), "{\"kind\":\"" + kind + "\",\"sessionId\":\"session-1\"}");
    }

    record Client(HttpClient http) {
    }

    Client client() {
        return new Client(HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(5)).build());
    }

    HttpResponse<String> send(Client c, String method, String path, String body, String csrf, String type, String key) throws Exception {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
        if (csrf != null) r.header("X-CSRF-TOKEN", csrf);
        if (type != null) r.header("Content-Type", type);
        if (key != null) r.header("Idempotency-Key", key);
        return c.http().send(r.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    String csrf(Client c) throws Exception {
        return (String) json(send(c, "GET", "/api/auth/csrf", null, null, null, null)).get("token");
    }

    Client login(String who) throws Exception {
        Client c = client();
        assertEquals(204, send(c, "POST", "/api/auth/login", "username=" + who + ".login&password=" + PASSWORD, csrf(c),
                "application/x-www-form-urlencoded", null).statusCode());
        return c;
    }

    HttpResponse<String> call(Client c, String method, String path, Object body, String key) throws Exception {
        return send(c, method, path, body == null ? null : JSON.writeValueAsString(body), csrf(c), body == null ? null : "application/json", key);
    }

    HttpResponse<String> get(Client c, String path) throws Exception {
        return send(c, "GET", path, null, null, null, null);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> json(HttpResponse<String> r) {
        return JSON.readValue(r.body(), Map.class);
    }

    String today() {
        return LocalDate.now(SEOUL).toString();
    }

    String plan(Client c, Integer target, Integer minutes) throws Exception {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("title", "수학 문제집");
        b.put("subjectId", "subject-math");
        b.put("planDate", today());
        b.put("targetAmount", target);
        b.put("unit", target == null ? null : "PROBLEM");
        b.put("expectedMinutes", minutes);
        var r = call(c, "POST", "/api/student-nav/study-plans", b, null);
        assertEquals(201, r.statusCode(), r.body());
        return (String) json(r).get("planId");
    }

    @Test
    void 계획과_진도는_본인만_쓰고_같은_요청은_한_번만_저장한다() throws Exception {
        Client s = login("student");
        assertEquals("학생", json(get(s, "/api/student-nav/me")).get("name"));
        String id = plan(s, 30, 60);
        var first = call(s, "POST", "/api/student-nav/study-plans/" + id + "/progress", Map.of("completedAmount", 10), "req-1");
        assertEquals(200, first.statusCode(), first.body());
        assertEquals("IN_PROGRESS", ((Map<?, ?>) json(first).get("plan")).get("status"));
        assertEquals(true, json(call(s, "POST", "/api/student-nav/study-plans/" + id + "/progress", Map.of("completedAmount", 10), "req-1")).get("duplicate"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_nav_progress_event", Integer.class));
        assertEquals(400, call(s, "POST", "/api/student-nav/study-plans/" + id + "/progress", Map.of("completedAmount", 5), null).statusCode());
        var done = json(call(s, "POST", "/api/student-nav/study-plans/" + id + "/progress", Map.of("completedAmount", 30), null));
        assertEquals("DONE", ((Map<?, ?>) done.get("plan")).get("status"));
        assertEquals(404, call(login("other"), "PATCH", "/api/student-nav/study-plans/" + id, Map.of("title", "남의 계획"), null).statusCode());
        assertEquals(400, call(s, "POST", "/api/student-nav/study-plans", Map.of("title", "x", "planDate", today(), "targetAmount", 3), null).statusCode(),
                "단위 없는 목표 수량");
        assertEquals(400, call(s, "POST", "/api/student-nav/study-plans", Map.of("title", "x", "planDate", today(), "unknown", 1), null).statusCode());
        assertEquals(204, call(s, "DELETE", "/api/student-nav/study-plans/" + id, null, null).statusCode());
        assertEquals(0, ((List<?>) JSON.readValue(get(s, "/api/student-nav/study-plans").body(), List.class)).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 팀_학습_세션에_계획을_연결하고_휴식을_뺀_순공시간을_계산한다() throws Exception {
        Client s = login("student");
        String id = plan(s, null, 30);
        var linked = call(s, "PUT", "/api/student-nav/study-sessions/session-1/link", Map.of("planId", id, "sessionType", "SELF_STUDY"), null);
        assertEquals(200, linked.statusCode(), linked.body());
        Map<String, Object> view = json(linked);
        assertEquals("subject-math", view.get("subjectId"), "계획의 과목을 따른다");
        assertEquals("active", view.get("state"));
        Map<String, Object> summary = (Map<String, Object>) view.get("summary");
        long study = ((Number) summary.get("studySeconds")).longValue();
        assertTrue(study >= 1800 && study < 1900);
        assertEquals(600L, ((Number) summary.get("breakSeconds")).longValue(), "팀 일시정지 10분 = 휴식");
        assertEquals(study - 600, ((Number) summary.get("netStudySeconds")).longValue());
        assertNull(summary.get("focus"), "15분 구간이 없으면 AI 지표 없음(0 아님)");
        assertEquals("IN_PROGRESS", ((List<Map<String, Object>>) JSON.readValue(get(s, "/api/student-nav/study-plans").body(), List.class)).get(0).get("status"));
        Map<String, Object> current = (Map<String, Object>) json(get(s, "/api/student-nav/study-sessions/current")).get("session");
        assertEquals("session-1", current.get("sessionId"));
        assertEquals(404, call(login("other"), "PUT", "/api/student-nav/study-sessions/session-1/link", Map.of("sessionType", "CLASS"), null).statusCode());

        assumeTrue(Duration.between(LocalDate.now(SEOUL).atStartOfDay(SEOUL).toInstant(), start).toSeconds() > 0, "자정 직후에는 하루 집계 검사 생략");
        Map<String, Object> daily = json(get(s, "/api/student-nav/reports/daily?date=" + today()));
        assertEquals(600L, ((Number) daily.get("breakSeconds")).longValue());
        assertEquals(((Number) daily.get("studySeconds")).longValue() - 600, ((Number) daily.get("netStudySeconds")).longValue());
        assertNull(((Map<String, Object>) daily.get("focus")).get("rate"));
        assertEquals(24, ((List<?>) daily.get("hourly")).size());
        assertEquals(200, get(s, "/api/student-nav/reports/weekly").statusCode());
        assertEquals(200, get(s, "/api/student-nav/reports/monthly").statusCode());
        var home = get(s, "/api/student-nav/navigation");
        assertEquals(200, home.statusCode(), home.body());
        assertNotNull(json(home).get("session"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 메모_가능시간_루틴_휴식제안을_저장한다() throws Exception {
        Client s = login("student");
        assertEquals(4, ((Number) json(call(s, "PUT", "/api/student-nav/reflections/" + today(), Map.of("satisfaction", 4, "memo", "좋았음"), null))
                .get("satisfaction")).intValue());
        assertEquals("좋았음", json(get(s, "/api/student-nav/reflections/" + today())).get("memo"));
        int weekday = LocalDate.now(SEOUL).getDayOfWeek().getValue();
        var windows = call(s, "PUT", "/api/student-nav/availabilities", Map.of("windows", List.of(Map.of("weekday", weekday, "start", "09:00", "end", "12:00"))), null);
        assertEquals(200, windows.statusCode(), windows.body());
        plan(s, null, 60);
        var routine = call(s, "POST", "/api/student-nav/routines?date=" + today(), null, null);
        assertEquals(200, routine.statusCode(), routine.body());
        List<Map<String, Object>> blocks = (List<Map<String, Object>>) json(routine).get("blocks");
        assertFalse(blocks.isEmpty());
        var edited = call(s, "PATCH", "/api/student-nav/routines/blocks/" + blocks.get(0).get("blockId"), Map.of("status", "DONE"), null);
        assertEquals("EDITED", json(edited).get("generatedBy"));
        assertEquals(204, call(s, "POST", "/api/student-nav/break-suggestions", Map.of("sessionId", "session-1", "trigger", "TIME", "decision", "SKIPPED"), null).statusCode());
        assertEquals(404, call(s, "POST", "/api/student-nav/break-suggestions", Map.of("sessionId", "nope", "trigger", "TIME", "decision", "SKIPPED"), null).statusCode());
    }

    @Test
    void 학생이_아니면_거부하고_과목은_관리자만_추가한다() throws Exception {
        assertEquals(403, get(login("teacher"), "/api/student-nav/navigation").statusCode());
        assertEquals(401, get(client(), "/api/student-nav/me").statusCode());
        assertEquals(403, call(login("student"), "POST", "/api/student-nav/facilities/facility/subjects", Map.of("name", "영어"), null).statusCode());
    }
}
