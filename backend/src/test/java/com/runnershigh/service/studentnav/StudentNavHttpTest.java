package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.runnershigh.service.aggregation.AggregationSupport;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.retention.StudyRetentionJob;
import static com.runnershigh.service.retention.RetentionPollFixture.pollFacility;
import com.runnershigh.service.shared.ServiceTime;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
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
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Import(StudentNavHttpTest.TimeConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.maximum-pool-size=4", "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false",
        "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m", "rhv.auth.login-max-tracked-origins=100",
        "rhv.auth.login-max-concurrent=4", "rhv.supervision.sweep-enabled=false", "rhv.student-nav.retention-interval-ms=3600000",
        "rhv.study-retention.enabled=true", "rhv.study-retention.poll-delay=PT1H",
        "spring.session.timeout=365d", "server.servlet.session.timeout=365d"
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

    @TestConfiguration(proxyBeanMethods = false)
    static class TimeConfiguration {
        @Bean @Primary TestClock testClock() { return new TestClock(); }
    }

    static final class TestClock extends Clock {
        volatile Instant fixed;
        @Override public Instant instant() { return fixed == null ? Instant.now() : fixed; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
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
    @Autowired
    TestClock testClock;
    @Autowired
    StudyRetentionJob studyRetention;
    @Autowired
    NavRetentionJob navRetention;

    Instant start, pause, resume;

    @BeforeEach
    void seed() {
        testClock.fixed = null;
        for (String t : List.of("rhv_study_interval_revision", "rhv_study_interval_root", "rhv_study_sync_control WHERE facility_id<>''",
                "rhv_nav_day_plan", "rhv_nav_break_suggestion", "rhv_study_event", "rhv_study_session",
                "rhv_nav_progress_event", "rhv_nav_study_plan", "rhv_nav_subject", "rhv_nav_preferences",
                "rhv_nav_focus_day",
                "rhv_device_registration", "rhv_device_enrollment", "rhv_access_grant WHERE grant_kind='student_assignment'", "rhv_access_grant WHERE grant_kind='membership'", "rhv_student",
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
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-s','student','facility','student','student',?,NULL)", Timestamp.from(before));
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-o','other','facility','student','other',?,NULL)", Timestamp.from(before));
        jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership','m-t','teacher','facility','teacher',NULL,?,NULL)", Timestamp.from(before));
        jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");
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
        jdbc.update("UPDATE rhv_study_session SET revision=3,record_json=?,is_current=TRUE WHERE session_id='session-1'",
                "{\"facilityId\":\"facility\",\"studentId\":\"student\",\"revision\":3,\"session\":{\"sessionId\":\"session-1\",\"deviceId\":\"device\",\"state\":\"active\"}}");
    }

    void event(String id, int seq, String kind, Instant at) {
        event(id, "session-1", seq, kind, at);
    }

    void event(String id, String sessionId, int seq, String kind, Instant at) {
        if (seq == 1) jdbc.update("""
                INSERT INTO rhv_study_session(session_id,facility_id,student_id) VALUES (?,'facility','student')
                ON DUPLICATE KEY UPDATE session_id=session_id
                """, sessionId);
        jdbc.update("""
                INSERT INTO rhv_study_event
                (event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,provenance,occurred_at_ms,received_at_ms,record_json)
                VALUES (?,1,?,?,'facility','student','device','observation_intake',?,?,?)
                """, id, sessionId, seq, at.toEpochMilli(), at.toEpochMilli(),
                JSON.writeValueAsString(Map.of("kind", kind, "sessionId", sessionId)));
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
        assertEquals("좋았음", json(get(s, "/api/student-nav/reflections/" + today())).get("memo"));
        assertEquals(204, call(s, "POST", "/api/student-nav/break-suggestions", Map.of("sessionId", "session-1", "trigger", "TIME", "decision", "SKIPPED"), null).statusCode());
        assertEquals(404, call(s, "POST", "/api/student-nav/break-suggestions", Map.of("sessionId", "nope", "trigger", "TIME", "decision", "SKIPPED"), null).statusCode());
    }

    @Test
    @Order(Integer.MAX_VALUE) // This case advances the shared auth/rate-limiter clock by 90 days.
    void 첫_일일_조회가_상세_삭제_뒤여도_요약이_남고_90일에_만료된다() throws Exception {
        LocalDate day = LocalDate.now(SEOUL).minusDays(30);
        Instant detailExpiry = day.plusDays(31).atTime(2, 0).atZone(SEOUL).toInstant();
        Instant summaryExpiry = day.plusDays(91).atTime(2, 0).atZone(SEOUL).toInstant();
        Instant daytime = day.atTime(9, 0).atZone(SEOUL).toInstant();
        Instant overnight = day.plusDays(1).atStartOfDay(SEOUL).toInstant();
        Instant nextDaytime = day.plusDays(1).atTime(9, 0).atZone(SEOUL).toInstant();
        compactDay(day, daytime, "retained-day");
        compactDay(day, overnight, "overnight");
        compactDay(day.plusDays(1), nextDaytime, "following-day");
        assertEquals(0, rows("rhv_nav_focus_day"));

        testClock.fixed = detailExpiry.minusMillis(1);
        assertTrue(pollFacility(studyRetention, "facility").failedPhases().isEmpty());
        assertEquals(0, archivedDays());
        assertEquals(3, rows("rhv_study_interval_revision"));

        testClock.fixed = detailExpiry;
        jdbc.execute("""
                CREATE TRIGGER reject_archive_fixture BEFORE UPDATE ON rhv_nav_focus_day
                FOR EACH ROW BEGIN
                    IF NEW.archived AND NOT OLD.archived THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test archive failure';
                    END IF;
                END
                """);
        try {
            assertTrue(pollFacility(studyRetention, "facility").failedPhases().contains("interval_stats"));
            assertEquals(0, rows("rhv_nav_focus_day"), "failed archive rolls back the student day and its hours");
            assertEquals(0, daysWithHourlyStats());
            assertEquals(3, rows("rhv_study_interval_revision"), "durable summaries precede deletion");
        } finally {
            jdbc.execute("DROP TRIGGER reject_archive_fixture");
            testClock.fixed = detailExpiry.plusSeconds(5);
        }

        assertTrue(pollFacility(studyRetention, "facility").failedPhases().isEmpty());
        assertEquals(2, archivedDays(), "including the next calendar day crossed by a source window");
        assertEquals(0, daysWithHourlyStats(), "no time-of-day stats are materialized for either archive");
        assertEquals(3, rows("rhv_study_interval_revision"), "archive-only poll");
        assertTrue(pollFacility(studyRetention, "facility").failedPhases().isEmpty());
        assertEquals(1, rows("rhv_study_interval_revision"));
        assertEquals(1, rows("rhv_study_sync_control WHERE student_id<>''"));

        var reportAfterDeletion = daily(login("student"), day);
        assertRetainedFocus(reportAfterDeletion, overnight.plusSeconds(900), 45);
        assertNull(object(daily(login("other"), day).get("focus")).get("rate"));
        var nextAfterFirstExpiry = daily(login("student"), day.plusDays(1));
        assertRetainedFocus(nextAfterFirstExpiry, nextDaytime.plusSeconds(900), 90);
        compactDay(day.plusDays(1), nextDaytime.plusSeconds(3600), "following-day-late");
        assertEquals(nextAfterFirstExpiry.get("focus"), daily(login("student"), day.plusDays(1)).get("focus"));
        testClock.fixed = detailExpiry.plusSeconds(86_400);
        assertTrue(pollFacility(studyRetention, "facility").failedPhases().isEmpty());
        assertEquals(0, rows("rhv_study_interval_revision"));
        assertRetainedFocus(daily(login("student"), day.plusDays(1)), nextDaytime.plusSeconds(900), 90);
        var week = json(get(login("student"), "/api/student-nav/reports/weekly?weekStart=" + day));
        for (Object cell : (List<?>) week.get("heatmap")) {
            assertEquals(0, object(cell).get("determinateFrames"));
        }

        testClock.fixed = summaryExpiry.minusMillis(1);
        navRetention.purge();
        assertEquals(2, archivedDays());
        assertEquals(reportAfterDeletion.get("focus"), daily(login("student"), day).get("focus"));

        testClock.fixed = summaryExpiry;
        var expired = daily(login("student"), day);
        assertNull(object(expired.get("focus")).get("rate"), "visibility expires even before physical purge");
        assertNull(object(expired.get("focus")).get("coverage"));
        assertEquals(900, expired.get("studySeconds"), "regular session time still exists");
        navRetention.purge();
        assertEquals(1, archivedDays(), "only the overnight calendar date still qualifies");
    }

    private int daysWithHourlyStats() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_nav_focus_day WHERE hourly_stats IS NOT NULL", Integer.class);
    }

    private int archivedDays() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_nav_focus_day WHERE archived=TRUE", Integer.class);
    }

    private static void assertRetainedFocus(Map<String, Object> report, Instant end, int determinateFrames) {
        assertEquals(true, report.get("detailExpired"));
        assertEquals(end, Instant.parse((String) report.get("dataAsOf")));
        var focus = object(report.get("focus"));
        assertEquals(1.0, ((Number) focus.get("rate")).doubleValue());
        assertEquals(1.0, ((Number) focus.get("coverage")).doubleValue());
        assertEquals(determinateFrames, focus.get("determinateFrames"));
        assertEquals(Map.of(), focus.get("stateSeconds"));
        for (Object hour : (List<?>) report.get("hourly")) {
            assertEquals(List.of(), object(hour).get("cells"));
            assertNull(object(hour).get("focusRate"));
        }
    }

    private int rows(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private Map<String, Object> daily(Client c, LocalDate day) throws Exception {
        var response = get(c, "/api/student-nav/reports/daily?date=" + day);
        assertEquals(200, response.statusCode(), response.body());
        return json(response);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }

    /** Reuse a validated compact input and its rollup; move the entire window to the fixture time. */
    private void compactDay(LocalDate day, Instant from, String id) throws Exception {
        Map<String, Object> batch;
        try (InputStream input = getClass().getResourceAsStream("/study-interval-golden.json")) {
            Map<String, Object> corpus = object(JSON.readValue(input, Map.class));
            batch = ((List<?>) corpus.get("cases")).stream().map(StudentNavHttpTest::object)
                    .filter(c -> "normal".equals(c.get("name"))).map(c -> object(c.get("input"))).findFirst().orElseThrow();
        }
        Instant end = from.plusSeconds(900);
        batch.put("batchId", id + "-batch");
        batch.put("intervalId", id);
        object(batch.get("scope")).put("sessionId", id);
        var period = object(batch.get("period"));
        period.put("serviceDate", day.toString());
        period.put("start", ServiceTime.format(from));
        period.put("end", ServiceTime.format(end));
        batch.put("window", Map.of("start", ServiceTime.format(from), "end", ServiceTime.format(end)));
        object(((List<?>) batch.get("runs")).getFirst()).put("firstAt", ServiceTime.format(from));
        object(((List<?>) object(batch.get("summary")).get("periodMetrics")).getFirst()).put("periodKey", day + ":period:0");
        var checked = StudyIntervalWire.batch(batch);
        byte[] data = AggregationSupport.canonical(checked).getBytes(StandardCharsets.UTF_8);
        String digest = AggregationSupport.manifestHash(checked);
        var buffer = new ByteArrayOutputStream();
        try (var zip = new DeflaterOutputStream(buffer)) {
            zip.write(data);
        }

        event(id + "-start", id, 1, "start", from);
        event(id + "-end", id, 2, "end", end);
        jdbc.update("INSERT IGNORE INTO rhv_study_sync_control(facility_id,student_id,service_date) VALUES ('facility','','')");
        jdbc.update("""
                INSERT INTO rhv_study_sync_control VALUES ('facility','student',?,1,1,?,0)
                ON DUPLICATE KEY UPDATE interval_count=interval_count+1,revision_count=revision_count+1,stored_bytes=stored_bytes+?
                """, day.toString(), data.length, data.length);
        jdbc.update("""
                INSERT INTO rhv_study_interval_root(interval_id,account_id,facility_id,student_id,device_id,session_id,
                    capture_stream_id,plan_id,service_date,window_start_ms,window_end_ms,identity_hash,latest_revision)
                VALUES (?,'student','facility','student','device',?,'stream','plan',?,?,?,?,1)
                """, id, id, day.toString(), from.toEpochMilli(), end.toEpochMilli(), digest);
        jdbc.update("""
                INSERT INTO rhv_study_interval_revision(interval_id,interval_revision,batch_id,account_id,facility_id,
                    student_id,device_id,capture_stream_id,service_date,window_start_ms,window_end_ms,received_at_ms,
                    content_hash,server_policy_hash,model_registry_version,canonical_bytes,packed_payload)
                VALUES (?,1,?,'student','facility','student','device','stream',?,?,?,?,?,?,'fixture',?,?)
                """, id, id + "-batch", day.toString(), from.toEpochMilli(), end.toEpochMilli(), end.toEpochMilli(), digest,
                "a".repeat(64), data.length, buffer.toByteArray());
    }

    @Test
    void 학생이_아니면_거부하고_과목은_관리자만_추가한다() throws Exception {
        assertEquals(403, get(login("teacher"), "/api/student-nav/navigation").statusCode());
        assertEquals(401, get(client(), "/api/student-nav/me").statusCode());
        assertEquals(403, call(login("student"), "POST", "/api/student-nav/facilities/facility/subjects", Map.of("name", "영어"), null).statusCode());
    }
}
