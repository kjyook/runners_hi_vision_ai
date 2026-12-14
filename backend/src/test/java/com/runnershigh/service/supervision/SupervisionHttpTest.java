package com.runnershigh.service.supervision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/** 실제 HTTP + 팀 세션 인증·CSRF + 팀 권한 + MySQL(SPEC-018-WI-03 AC-03·AC-04). */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.maximum-pool-size=4", "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
        "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m", "rhv.auth.login-max-tracked-origins=100",
        "rhv.auth.login-max-concurrent=4", "rhv.supervision.sweep-enabled=false"
})
class SupervisionHttpTest {

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("supervision_http").withUsername("test").withPassword("test")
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
    LiveStatusService liveStatus;

    @BeforeEach
    void seed() {
        for (String t : List.of("rhv_supervision_alert", "rhv_supervision_status_sample", "rhv_supervision_live_state",
                "rhv_access_grant WHERE grant_kind='classroom_assignment'", "rhv_study_session", "rhv_access_grant WHERE grant_kind='student_assignment'", "rhv_access_grant WHERE grant_kind='membership'",
                "rhv_student", "rhv_supervision_classroom", "rhv_facility", "rhv_account")) {
            jdbc.update("DELETE FROM " + t);
        }
        jdbc.update("DELETE FROM SPRING_SESSION");
        if (passwordHash == null) passwordHash = encoder.encode(PASSWORD);
        Instant before = Instant.now().minusSeconds(3600);
        for (String a : List.of("student", "other", "teacher", "teacher2", "admin")) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", a, a + ".login", passwordHash, Timestamp.from(before));
        }
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active'),('other','facility','Other','active')");
        member("student", "student", "student", before);
        member("other", "student", "other", before);
        member("teacher", "teacher", null, before);
        member("teacher2", "teacher", null, before);
        member("admin", "facility_admin", null, before);
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment','as-1','teacher','facility','student',?,NULL)", Timestamp.from(before));
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");
        session("student", "session-1", "device-1", "active");
    }

    void member(String account, String role, String student, Instant from) {
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,?,?,?,NULL)", "m-" + account, account, "facility", role, student,
                Timestamp.from(from));
    }

    void session(String student, String sessionId, String deviceId, String state) {
        String json = "{\"facilityId\":\"facility\",\"studentId\":\"" + student + "\",\"revision\":1,\"session\":{\"sessionId\":\""
                + sessionId + "\",\"deviceId\":\"" + deviceId + "\",\"state\":\"" + state + "\"}}";
        jdbc.update("DELETE FROM rhv_study_session WHERE student_id=?", student);
        jdbc.update("INSERT INTO rhv_study_session (facility_id,student_id,revision,session_id,record_json,is_current) VALUES ('facility',?,1,?,?,TRUE)", student, sessionId, json);
    }

    // ------------------------------------------------------------------ HTTP 도구

    record Client(HttpClient http) {
    }

    Client client() {
        return new Client(HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(5)).build());
    }

    HttpResponse<String> send(Client c, String method, String path, String body, String csrf, String type) throws Exception {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
        if (csrf != null) r.header("X-CSRF-TOKEN", csrf);
        if (type != null) r.header("Content-Type", type);
        return c.http().send(r.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    String csrf(Client c) throws Exception {
        return (String) json(send(c, "GET", "/api/auth/csrf", null, null, null)).get("token");
    }

    Client login(String who) throws Exception {
        Client c = client();
        assertEquals(204, send(c, "POST", "/api/auth/login", "username=" + who + ".login&password=" + PASSWORD, csrf(c),
                "application/x-www-form-urlencoded").statusCode());
        return c;
    }

    HttpResponse<String> post(Client c, String path, Object body) throws Exception {
        return send(c, "POST", path, JSON.writeValueAsString(body), csrf(c), "application/json");
    }

    HttpResponse<String> put(Client c, String path, Object body) throws Exception {
        return send(c, "PUT", path, JSON.writeValueAsString(body), csrf(c), "application/json");
    }

    HttpResponse<String> get(Client c, String path) throws Exception {
        return send(c, "GET", path, null, null, null);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> json(HttpResponse<String> r) {
        return JSON.readValue(r.body(), Map.class);
    }

    static Map<String, Object> report(String student, String reportId, Instant at, boolean phone, String evidenceRef) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("person_visible", "yes");
        f.put("phone_interaction", phone ? "yes" : "no");
        f.put("head_down", "no");
        f.put("reading_or_writing", phone ? "no" : "yes");
        f.put("desk_resting", "no");
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("schemaVersion", 1);
        b.put("facilityId", "facility");
        b.put("studentId", student);
        b.put("sessionId", "session-1");
        b.put("deviceId", "device-1");
        b.put("reportId", reportId);
        b.put("capturedAt", at.toString());
        b.put("analysis", "ok");
        b.put("factors", f);
        b.put("evidenceRef", evidenceRef);
        return b;
    }

    /** 폰 사용 보고를 60초 간격으로 n 번 보낸다(마지막 보고가 지금 직전이 되도록) */
    Instant phoneReports(Client c, String prefix, int n) throws Exception {
        Instant base = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60L * n);
        for (int i = 0; i < n; i++) {
            var r = post(c, "/api/supervision/live-status", report("student", prefix + i, base.plusSeconds(60L * i), true, "photo-" + prefix + i));
            assertEquals(200, r.statusCode(), r.body());
            assertEquals("applied", json(r).get("status"));
        }
        return base;
    }

    String classroomWith(List<String> students, List<String> teachers) throws Exception {
        Client admin = login("admin");
        var created = post(admin, "/api/supervision/facility/classrooms", Map.of("displayName", "1반"));
        assertEquals(200, created.statusCode(), created.body());
        String id = (String) json(created).get("classroomId");
        assertEquals(200, put(admin, "/api/supervision/facility/classrooms/" + id + "/students", Map.of("studentIds", students)).statusCode());
        assertEquals(200, put(admin, "/api/supervision/facility/classrooms/" + id + "/teachers", Map.of("teacherAccountIds", teachers)).statusCode());
        return id;
    }

    // ------------------------------------------------------------------ 시나리오

    @Test
    @SuppressWarnings("unchecked")
    void 폰_사용이_이어지면_의심_뒤_비몰입과_알림이_생기고_감독관이_본다() throws Exception {
        String room = classroomWith(List.of("student", "other"), List.of("teacher"));
        Client student = login("student");
        phoneReports(student, "p", 4); // 0·60·120·180초 → 180초에 비몰입(폰 60/180초)

        Client teacher = login("teacher");
        var overview = get(teacher, "/api/supervision/facility/classrooms/" + room);
        assertEquals(200, overview.statusCode(), overview.body());
        List<Map<String, Object>> rows = (List<Map<String, Object>>) json(overview).get("students");
        assertEquals(1, rows.size(), "teacher 는 팀 담당 배정 학생만 본다");
        Map<String, Object> row = rows.get(0);
        assertEquals("NON_FOCUSED", row.get("status"));
        assertEquals("PHONE_USAGE", row.get("reason"));
        assertEquals("PHONE_USAGE", row.get("label"));
        assertEquals("몰입 관찰 비율(AI 추정)", ((Map<String, Object>) json(overview).get("summary")).get("metricName"));
        assertEquals(1, ((List<?>) json(overview).get("comparison")).size());
        assertEquals(7, ((List<?>) json(overview).get("hourlyTrend")).size());
        var report = get(teacher, "/api/supervision/facility/students/student/report?minutes=60");
        assertEquals(200, report.statusCode(), report.body());
        assertEquals(60, ((List<?>) json(report).get("timeline")).size());
        assertEquals(403, get(teacher, "/api/supervision/facility/students/other/report").statusCode());

        var alerts = get(teacher, "/api/supervision/facility/alerts?status=open");
        List<Map<String, Object>> list = (List<Map<String, Object>>) json(alerts).get("alerts");
        assertEquals(1, list.size());
        Map<String, Object> alert = list.get(0);
        assertEquals("NON_FOCUS", alert.get("kind"));
        assertEquals("PHONE_USAGE", alert.get("behavior"));
        List<Map<String, Object>> evidence = (List<Map<String, Object>>) alert.get("evidence");
        assertFalse(evidence.isEmpty());
        assertTrue(evidence.size() <= 3);
        assertTrue(((String) evidence.get(0).get("evidenceRef")).startsWith("photo-"), "근거는 단말 사진 ID 만");

        var ack = post(teacher, "/api/supervision/facility/alerts/" + alert.get("alertId") + "/acknowledge", Map.of());
        assertEquals(200, ack.statusCode(), ack.body());
        assertEquals(true, ((Map<String, Object>) json(ack).get("alert")).get("acknowledged"));
        assertEquals(0, ((List<?>) json(get(teacher, "/api/supervision/facility/alerts?status=open")).get("alerts")).size());

        var detail = get(teacher, "/api/supervision/facility/students/student");
        assertEquals(200, detail.statusCode());
        assertFalse(((List<?>) json(detail).get("timeline")).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 같은_기기로_새_학습을_시작하면_이전_세션의_최신_상태를_표시하지_않는다() throws Exception {
        String room = classroomWith(List.of("student"), List.of("teacher"));
        Client student = login("student");
        phoneReports(student, "previous", 4);
        Client teacher = login("teacher");
        String overviewPath = "/api/supervision/facility/classrooms/" + room;
        String detailPath = "/api/supervision/facility/students/student";

        Map<String, Object> previous = (Map<String, Object>) json(get(teacher, detailPath)).get("student");
        assertEquals("PHONE_USAGE", previous.get("label"));
        assertNotNull(previous.get("openAlertId"));

        session("student", "session-2", "device-1", "active");
        for (Map<String, Object> current : List.of(
                (Map<String, Object>) json(get(teacher, detailPath)).get("student"),
                ((List<Map<String, Object>>) json(get(teacher, overviewPath)).get("students")).get(0))) {
            assertEquals("active", current.get("sessionState"));
            for (String field : List.of("label", "status", "reason", "factors", "lastReportAt", "openAlertId")) {
                assertNull(current.get(field), field);
            }
            assertEquals(false, current.get("attention"));
            assertEquals(List.of(), current.get("progress"));
            assertEquals(0, current.get("currentStreakSeconds"));
        }
        var alerts = get(teacher, "/api/supervision/facility/alerts?status=all");
        assertEquals(200, alerts.statusCode());
        assertEquals(1, ((List<?>) json(alerts).get("alerts")).size(), "과거 알림 이력을 보존한다");

        Map<String, Object> firstCurrent = report("student", "current", Instant.now(), false, "photo-current");
        firstCurrent.put("sessionId", "session-2");
        assertEquals("applied", json(post(student, "/api/supervision/live-status", firstCurrent)).get("status"));
        Map<String, Object> current = (Map<String, Object>) json(get(teacher, detailPath)).get("student");
        assertEquals("FOCUSED", current.get("label"));
        assertNotNull(current.get("lastReportAt"));
        assertNull(current.get("openAlertId"));
    }

    @Test
    void 권한_밖_조회와_다른_학생_보고는_거부한다() throws Exception {
        classroomWith(List.of("student"), List.of("teacher"));
        assertEquals(403, get(login("teacher"), "/api/supervision/facility/students/other").statusCode(), "담당 아님");
        assertEquals(403, get(login("student"), "/api/supervision/facility/classrooms").statusCode(), "학생은 감독관 화면 불가");
        assertEquals(403, post(login("other"), "/api/supervision/live-status", report("student", "x", Instant.now(), false, null)).statusCode());
        assertEquals(403, post(login("teacher"), "/api/supervision/facility/classrooms", Map.of("displayName", "x")).statusCode(),
                "반 관리는 학습관 관리자만");
        var teacher2 = get(login("teacher2"), "/api/supervision/facility/classrooms");
        assertEquals(200, teacher2.statusCode());
        assertEquals(0, ((List<?>) json(teacher2).get("classrooms")).size(), "배정 안 된 반은 안 보임");
        assertEquals(401, get(client(), "/api/supervision/facility/classrooms").statusCode());
        var noCsrf = send(login("student"), "POST", "/api/supervision/live-status",
                JSON.writeValueAsString(report("student", "y", Instant.now(), false, null)), null, "application/json");
        assertEquals(403, noCsrf.statusCode());
    }

    @Test
    void 세션이_다르거나_중복이거나_휴식이면_판정하지_않는다() throws Exception {
        Client student = login("student");
        Map<String, Object> wrong = report("student", "w", Instant.now(), false, null);
        wrong.put("sessionId", "session-x");
        assertEquals(409, post(student, "/api/supervision/live-status", wrong).statusCode());
        Map<String, Object> device = report("student", "d", Instant.now(), false, null);
        device.put("deviceId", "device-x");
        assertEquals(409, post(student, "/api/supervision/live-status", device).statusCode());

        Map<String, Object> first = report("student", "same", Instant.now().minusSeconds(5), false, null);
        assertEquals("applied", json(post(student, "/api/supervision/live-status", first)).get("status"));
        assertEquals("duplicate", json(post(student, "/api/supervision/live-status", first)).get("status"));
        assertEquals("ignored_out_of_order", json(post(student, "/api/supervision/live-status",
                report("student", "old", Instant.now().minusSeconds(60), false, null))).get("status"));

        session("student", "session-1", "device-1", "paused");
        var paused = json(post(student, "/api/supervision/live-status", report("student", "pz", Instant.now(), true, null)));
        assertEquals("ignored_paused", paused.get("status"));
        assertEquals("FOCUSED", paused.get("liveStatus"));
        assertEquals(400, post(student, "/api/supervision/live-status", Map.of("schemaVersion", 1)).statusCode());
        assertEquals(400, post(student, "/api/supervision/live-status",
                report("student", "future", Instant.now().plusSeconds(600), false, null)).statusCode());
    }

    @Test
    void 쿨다운_안의_두번째_비몰입은_알림으로_띄우지_않는다() throws Exception {
        Client student = login("student");
        Instant base = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(600);
        int i = 0;
        for (int k = 0; k < 4; k++) post(student, "/api/supervision/live-status", report("student", "a" + i++, base.plusSeconds(60L * k), true, null));
        for (int k = 4; k < 6; k++) post(student, "/api/supervision/live-status", report("student", "a" + i++, base.plusSeconds(60L * k), false, null));
        for (int k = 6; k < 10; k++) post(student, "/api/supervision/live-status", report("student", "a" + i++, base.plusSeconds(60L * k), true, null));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_supervision_alert WHERE kind='NON_FOCUS'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_supervision_alert WHERE kind='NON_FOCUS' AND notified", Integer.class));
    }

    @Test
    void 재석이면_일부_판독이_모름이어도_확인_필요로_표시하지_않는다() throws Exception {
        String room = classroomWith(List.of("student"), List.of("teacher"));
        Client student = login("student");
        Client teacher = login("teacher");
        Instant now = Instant.now();
        Map<String, String> factors = Map.of("person_visible", "yes", "phone_interaction", "unknown",
                "head_down", "yes", "reading_or_writing", "unknown", "desk_resting", "unknown");
        Map<String, Object> present = report("student", "partial-present", now.minusSeconds(5), false, null);
        present.put("factors", factors);
        assertEquals("applied", json(post(student, "/api/supervision/live-status", present)).get("status"));

        String overviewPath = "/api/supervision/facility/classrooms/" + room;
        var overview = get(teacher, overviewPath);
        assertEquals(200, overview.statusCode(), overview.body());
        var row = (Map<?, ?>) ((List<?>) json(overview).get("students")).get(0);
        assertEquals("PRESENT", row.get("label"));
        assertEquals(false, row.get("attention"));
        assertEquals(factors, row.get("factors"));
        assertNull(row.get("focusRate10m"), "한 건으로는 10분 비율을 표시하지 않는다");
        var oneMinute = get(teacher, "/api/supervision/facility/students/student/report?minutes=1");
        assertEquals(200, oneMinute.statusCode(), oneMinute.body());
        assertEquals(1.0, json(oneMinute).get("focusRate"));
        var summary = (Map<?, ?>) json(overview).get("summary");
        assertEquals(0, summary.get("attentionCount"));

        var unknown = report("student", "partial-unknown", now.minusSeconds(4), false, null);
        var unknownFactors = new LinkedHashMap<>(factors);
        unknownFactors.put("person_visible", "unknown");
        unknown.put("factors", unknownFactors);
        assertEquals("applied", json(post(student, "/api/supervision/live-status", unknown)).get("status"));
        String detailPath = "/api/supervision/facility/students/student";
        var detail = (Map<?, ?>) json(get(teacher, detailPath)).get("student");
        assertEquals("CHECK_NEEDED", detail.get("label"));

        var unavailable = report("student", "unavailable", now.minusSeconds(3), false, null);
        unavailable.put("analysis", "unavailable");
        unavailable.put("factors", null);
        assertEquals("applied", json(post(student, "/api/supervision/live-status", unavailable)).get("status"));
        detail = (Map<?, ?>) json(get(teacher, detailPath)).get("student");
        assertEquals("CHECK_REQUIRED", detail.get("status"));
        assertEquals("CHECK_NEEDED", detail.get("label"));
    }

    @Test
    void 몰입률은_재석과_몰입을_합산하고_재석_판독_불가는_제외한다() throws Exception {
        Client student = login("student");
        Instant start = Instant.now().minusSeconds(310);
        var present = Map.of("person_visible", "yes", "phone_interaction", "unknown",
                "head_down", "yes", "reading_or_writing", "unknown", "desk_resting", "unknown");
        for (int i = 0; i < 6; i++) {
            var record = report("student", "focus-" + i, start.plusSeconds(60L * i), i == 4, null);
            if (i < 3) record.put("factors", present);
            if (i == 5) {
                var unknown = new LinkedHashMap<>(present);
                unknown.put("person_visible", "unknown");
                record.put("factors", unknown);
            }
            assertEquals("applied", json(post(student, "/api/supervision/live-status", record)).get("status"));
        }
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_supervision_status_sample WHERE frame_state='UNDETERMINED'", Integer.class),
                "이미 보관된 원래 판독 분류에서 조회 시 점수를 계산한다");
        var response = get(login("teacher"), "/api/supervision/facility/students/student/report?minutes=10");
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(0.8, json(response).get("focusRate"), "재석 3건 + 몰입 1건 / 판정 가능 5건");
    }

    @Test
    void 보고가_끊기면_확인_필요가_되고_다시_오면_풀린다() throws Exception {
        Client student = login("student");
        post(student, "/api/supervision/live-status", report("student", "s1", Instant.now().minusSeconds(5), false, null));
        jdbc.update("UPDATE rhv_supervision_live_state SET snapshot_json=JSON_SET(snapshot_json,'$.lastReceivedAt',?)",
                Instant.now().minusSeconds(600).toString());
        assertTrue(liveStatus.markStaleIfNeeded("facility", "student"));
        assertEquals("CHECK_REQUIRED", jdbc.queryForObject("SELECT status FROM rhv_supervision_live_state", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_supervision_alert WHERE kind='CHECK_NEEDED' AND ended_at IS NULL", Integer.class));
        post(student, "/api/supervision/live-status", report("student", "s2", Instant.now(), false, null));
        assertEquals("FOCUSED", jdbc.queryForObject("SELECT status FROM rhv_supervision_live_state", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_supervision_alert WHERE kind='CHECK_NEEDED' AND ended_at IS NULL", Integer.class));
    }

    @Test
    void 반_관리는_팀_명부에_있는_학생과_교사만_넣는다() throws Exception {
        Client admin = login("admin");
        String id = (String) json(post(admin, "/api/supervision/facility/classrooms", Map.of("displayName", "2반"))).get("classroomId");
        assertNotNull(id);
        assertEquals(400, put(admin, "/api/supervision/facility/classrooms/" + id + "/students", Map.of("studentIds", List.of("ghost"))).statusCode());
        assertEquals(400, put(admin, "/api/supervision/facility/classrooms/" + id + "/teachers", Map.of("teacherAccountIds", List.of("student"))).statusCode());
        assertEquals(200, put(admin, "/api/supervision/facility/classrooms/" + id + "/students", Map.of("studentIds", List.of("student"))).statusCode());
        String other = (String) json(post(admin, "/api/supervision/facility/classrooms", Map.of("displayName", "3반"))).get("classroomId");
        assertEquals(200, put(admin, "/api/supervision/facility/classrooms/" + other + "/students", Map.of("studentIds", List.of("student"))).statusCode());
        assertEquals(other, jdbc.queryForObject("SELECT supervision_classroom_id FROM rhv_student WHERE student_id='student'", String.class),
                "학생은 한 반에만");
        var roster = (List<?>) json(get(admin, "/api/supervision/facility/classrooms")).get("classrooms");
        assertEquals(List.of(0, 1), roster.stream().map(room -> ((Map<?, ?>) room).get("studentCount")).toList());
        var removed = put(admin, "/api/supervision/facility/classrooms/" + other + "/students", Map.of("studentIds", List.of()));
        assertEquals(200, removed.statusCode());
        assertEquals(List.of(), json(removed).get("studentIds"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_student
                WHERE student_id='student' AND supervision_classroom_id IS NULL AND supervision_assigned_at IS NULL
                """, Integer.class));
        var renamed = post(admin, "/api/supervision/facility/classrooms/" + id, Map.of("displayName", "2반(오후)", "status", "archived"));
        assertEquals(200, renamed.statusCode());
        assertEquals("archived", json(renamed).get("classroomStatus"));
    }
}
