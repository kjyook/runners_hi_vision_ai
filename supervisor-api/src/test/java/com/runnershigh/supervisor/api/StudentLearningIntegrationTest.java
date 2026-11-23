package com.runnershigh.supervisor.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.runnershigh.supervisor.support.MySqlTestContainerConfig;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * SPEC-017 AC-02·03·04: 학생 API 권한·소유권, 계획/진도/세션/휴식/메모, 학습 세션 ↔ 카메라 프레임 연결을 실제 MySQL 로 검증한다.
 * 시각은 테스트가 움직이는 시계로 정해 프레임 캡처 시각과 세션 경계를 결정적으로 만든다.
 * 다른 통합 테스트와 같은 DB 를 쓸 수 있으므로 학생 104~106 과 이 테스트 전용 세션 ID 만 쓴다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({MySqlTestContainerConfig.class, StudentLearningIntegrationTest.ClockConfig.class})
class StudentLearningIntegrationTest {

    static final String STUDENT_104 = "Bearer dev-student-104";
    static final String STUDENT_105 = "Bearer dev-student-105";
    static final String STUDENT_106 = "Bearer dev-student-106";
    static final String SUPERVISOR_A = "Bearer dev-supervisor-a";

    /** 테스트가 시각을 정하는 시계 */
    static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

        void set(Instant at) {
            now = at;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    MutableClock clock;

    @Autowired
    JdbcTemplate jdbc;

    private ResultActions call(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req, String token,
                               String body) throws Exception {
        req.header("Authorization", token);
        if (body != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(req);
    }

    private long createPlan(String token, String body) throws Exception {
        String res = call(post("/api/student/study-plans"), token, body).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(res, "$.planId")).longValue();
    }

    @Test
    void 학생_API_는_학생_토큰만_허용하고_감독관_API_는_학생을_막는다() throws Exception {
        call(get("/api/student/me"), STUDENT_104, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.studentId").value(104))
                .andExpect(jsonPath("$.dataSource").value("LOCAL_TEST"))
                .andExpect(jsonPath("$.timezone").value("Asia/Seoul"));
        call(get("/api/student/me"), SUPERVISOR_A, null).andExpect(status().isForbidden());
        mvc.perform(get("/api/student/me")).andExpect(status().isUnauthorized());
        call(get("/api/supervisor/me"), STUDENT_104, null).andExpect(status().isForbidden());
        // 공통 2 + 기관 1 전용 1, 다른 기관 전용 과목은 보이지 않음
        call(get("/api/student/subjects"), STUDENT_104, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[2].name").value("[테스트] A학원 특강"));
    }

    @Test
    void 계획은_본인만_다루고_진도는_중복_없이_누적으로만_늘어난다() throws Exception {
        clock.set(Instant.parse("2026-11-22T01:00:00Z"));
        long plan = createPlan(STUDENT_104, """
                {"title":"수학 문제집","subjectId":1,"planDate":"2026-11-22","targetAmount":30,"unit":"PROBLEM","difficulty":3}""");
        // 입력 검증
        call(post("/api/student/study-plans"), STUDENT_104, """
                {"title":"x","subjectId":4,"planDate":"2026-11-22"}""").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SUBJECT"));
        call(post("/api/student/study-plans"), STUDENT_104, """
                {"title":"x","planDate":"2026-11-22","targetAmount":10}""").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNIT_REQUIRED"));
        call(post("/api/student/study-plans"), STUDENT_104, """
                {"title":"","planDate":"2026-11-22"}""").andExpect(status().isBadRequest());
        // 다른 학생은 404
        call(patch("/api/student/study-plans/" + plan), STUDENT_105, "{\"title\":\"남의 계획\"}").andExpect(status().isNotFound());
        call(post("/api/student/study-plans/" + plan + "/progress"), STUDENT_105, "{\"completedAmount\":1}")
                .andExpect(status().isNotFound());
        // 같은 요청 키 반복 → 1건
        for (int i = 0; i < 2; i++) {
            call(post("/api/student/study-plans/" + plan + "/progress").header("Idempotency-Key", "nav-it-p1"), STUDENT_104,
                    "{\"completedAmount\":12}").andExpect(status().isOk())
                    .andExpect(jsonPath("$.remainingAmount").value(18))
                    .andExpect(jsonPath("$.duplicate").value(i == 1))
                    .andExpect(jsonPath("$.plan.status").value("IN_PROGRESS"));
        }
        assertEquals(1, jdbc.queryForObject("select count(*) from nav_progress_events where plan_id = ?", Integer.class, plan));
        call(post("/api/student/study-plans/" + plan + "/progress"), STUDENT_104, "{\"completedAmount\":5}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROGRESS_DECREASED"));
        call(post("/api/student/study-plans/" + plan + "/progress"), STUDENT_104, "{\"completedAmount\":30}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.plan.status").value("DONE"))
                .andExpect(jsonPath("$.remainingAmount").value(0));
        call(get("/api/student/study-plans?date=2026-11-22"), STUDENT_104, null).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].completedAmount").value(30))
                .andExpect(jsonPath("$[0].subjectName").value("[테스트] 수학"));
        call(get("/api/student/study-plans?date=2026-11-22"), STUDENT_105, null).andExpect(jsonPath("$.length()").value(0));
        call(delete("/api/student/study-plans/" + plan), STUDENT_104, null).andExpect(status().isNoContent());
        call(get("/api/student/study-plans?date=2026-11-22"), STUDENT_104, null).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void 진행_중_세션은_하나이고_휴식은_순공시간에서_빠진다() throws Exception {
        Instant t = Instant.parse("2026-11-22T02:00:00Z");
        clock.set(t);
        long plan = createPlan(STUDENT_105, "{\"title\":\"영어 단어\",\"planDate\":\"2026-11-22\"}");
        String first = call(post("/api/student/study-sessions").header("Idempotency-Key", "nav-it-s1"), STUDENT_105,
                "{\"planId\":" + plan + ",\"sessionType\":\"SELF_STUDY\"}").andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long s1 = ((Number) JsonPath.read(first, "$.sessionId")).longValue();
        // 같은 키 반복 → 같은 세션
        call(post("/api/student/study-sessions").header("Idempotency-Key", "nav-it-s1"), STUDENT_105,
                "{\"planId\":" + plan + ",\"sessionType\":\"SELF_STUDY\"}").andExpect(jsonPath("$.sessionId").value(s1));
        call(get("/api/student/study-plans?date=2026-11-22"), STUDENT_105, null)
                .andExpect(jsonPath("$[0].status").value("IN_PROGRESS"));

        clock.set(t.plusSeconds(600));
        String br = call(post("/api/student/study-sessions/" + s1 + "/breaks"), STUDENT_105, "{\"source\":\"SUGGESTED\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long b1 = ((Number) JsonPath.read(br, "$.breakId")).longValue();
        call(post("/api/student/study-sessions/" + s1 + "/breaks"), STUDENT_105, null).andExpect(jsonPath("$.breakId").value(b1));
        call(patch("/api/student/breaks/" + b1 + "/end"), STUDENT_106, null).andExpect(status().isNotFound());
        clock.set(t.plusSeconds(900));
        call(patch("/api/student/breaks/" + b1 + "/end"), STUDENT_105, null).andExpect(status().isOk());

        // 새 세션을 시작하면 이전 세션은 REPLACED 로 닫힘
        clock.set(t.plusSeconds(1200));
        String second = call(post("/api/student/study-sessions"), STUDENT_105, "{\"sessionType\":\"CLASS\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long s2 = ((Number) JsonPath.read(second, "$.sessionId")).longValue();
        call(get("/api/student/study-sessions/" + s1), STUDENT_105, null)
                .andExpect(jsonPath("$.endReason").value("REPLACED"))
                .andExpect(jsonPath("$.summary.studySeconds").value(1200))
                .andExpect(jsonPath("$.summary.breakSeconds").value(300))
                .andExpect(jsonPath("$.summary.netStudySeconds").value(900))
                .andExpect(jsonPath("$.summary.focus").doesNotExist());
        call(get("/api/student/study-sessions/current"), STUDENT_105, null).andExpect(jsonPath("$.session.sessionId").value(s2));
        call(patch("/api/student/study-sessions/" + s2 + "/finish"), STUDENT_106, null).andExpect(status().isNotFound());
        clock.set(t.plusSeconds(1500));
        call(patch("/api/student/study-sessions/" + s2 + "/finish"), STUDENT_105, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.endReason").value("USER"));
        call(post("/api/student/study-sessions/" + s2 + "/breaks"), STUDENT_105, null).andExpect(status().isConflict());
        call(get("/api/student/study-sessions/current"), STUDENT_105, null).andExpect(jsonPath("$.session").doesNotExist());
    }

    @Test
    void 하루_메모는_본인_것만_읽고_쓴다() throws Exception {
        call(get("/api/student/reflections/2026-11-21"), STUDENT_106, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.satisfaction").doesNotExist());
        call(put("/api/student/reflections/2026-11-21"), STUDENT_106, "{\"satisfaction\":4,\"memo\":\" 집중 잘 됨 \"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.memo").value("집중 잘 됨"));
        call(put("/api/student/reflections/2026-11-21"), STUDENT_106, "{\"satisfaction\":6}").andExpect(status().isBadRequest());
        call(get("/api/student/reflections/2026-11-21"), STUDENT_104, null).andExpect(jsonPath("$.satisfaction").doesNotExist());
        call(get("/api/student/reflections/2026-11-21"), STUDENT_106, null).andExpect(jsonPath("$.satisfaction").value(4));
    }

    private void frame(String token, long studentId, String session, String frameId, Instant at, boolean phone,
                       boolean hand) throws Exception {
        clock.set(at);
        String body = """
                {"studentId": %d, "sessionId": "%s", "frameId": "%s", "capturedAt": "%s",
                 "categories": {"presence": true, "lyingDown": false, "phoneUsage": %s, "headDown": false, "handVisible": %s}}
                """.formatted(studentId, session, frameId, at, phone, hand);
        call(post("/api/vision/results"), token, body).andExpect(status().isAccepted());
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            String res = call(get("/api/vision/frames/" + frameId), token, null).andReturn().getResponse().getContentAsString();
            if (!"PENDING".equals(JsonPath.read(res, "$.outcome"))) {
                assertEquals("APPLIED", JsonPath.read(res, "$.outcome"));
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("프레임 처리 대기 시간 초과: " + frameId);
    }

    @Test
    void 학습_세션은_카메라_세션_ID_로_프레임을_연결하고_세션_밖_프레임은_쓰지_않는다() throws Exception {
        Instant t = Instant.parse("2026-11-22T03:00:00Z");
        // 다른 학생(105)의 카메라 세션은 연결할 수 없다
        frame(STUDENT_105, 105, "nav-it-cam-105", "nav-it-f105", t.minusSeconds(30), false, true);
        clock.set(t);
        call(post("/api/student/study-sessions"), STUDENT_106, "{\"sessionType\":\"SELF_STUDY\",\"monitoringSessionId\":\"nav-it-cam-105\"}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MONITORING_SESSION_IN_USE"));

        String res = call(post("/api/student/study-sessions"), STUDENT_106,
                "{\"sessionType\":\"SELF_STUDY\",\"monitoringSessionId\":\"nav-it-cam-106\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long sid = ((Number) JsonPath.read(res, "$.sessionId")).longValue();
        // 몰입·몰입·폰·몰입·판단 불가(손 미검출)·몰입, 20초 간격
        frame(STUDENT_106, 106, "nav-it-cam-106", "nav-it-f1", t.plusSeconds(10), false, true);
        frame(STUDENT_106, 106, "nav-it-cam-106", "nav-it-f2", t.plusSeconds(30), false, true);
        frame(STUDENT_106, 106, "nav-it-cam-106", "nav-it-f3", t.plusSeconds(50), true, true);
        frame(STUDENT_106, 106, "nav-it-cam-106", "nav-it-f4", t.plusSeconds(70), false, true);
        frame(STUDENT_106, 106, "nav-it-cam-106", "nav-it-f5", t.plusSeconds(90), false, false);
        frame(STUDENT_106, 106, "nav-it-cam-106", "nav-it-f6", t.plusSeconds(110), false, true);
        clock.set(t.plusSeconds(120));
        call(patch("/api/student/study-sessions/" + sid + "/finish"), STUDENT_106, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.netStudySeconds").value(120))
                .andExpect(jsonPath("$.summary.focus.expectedFrames").value(6))
                .andExpect(jsonPath("$.summary.focus.determinateFrames").value(5))
                .andExpect(jsonPath("$.summary.focus.undeterminedFrames").value(1))
                .andExpect(jsonPath("$.summary.focus.rate").value(0.8))
                .andExpect(jsonPath("$.summary.focus.stateSeconds.FOCUSED").value(60))
                .andExpect(jsonPath("$.summary.focus.stateSeconds.PHONE_USAGE").value(20))
                .andExpect(jsonPath("$.summary.focus.stateSeconds.UNDETERMINED").value(20))
                .andExpect(jsonPath("$.summary.focus.focusedSeconds").value(60))
                .andExpect(jsonPath("$.summary.focus.longestStreakSeconds").value(40));
        // 세션이 끝난 뒤 같은 카메라 세션에 온 프레임은 요약에 들어가지 않는다
        frame(STUDENT_106, 106, "nav-it-cam-106", "nav-it-f7", t.plusSeconds(130), false, true);
        call(get("/api/student/study-sessions/" + sid), STUDENT_106, null)
                .andExpect(jsonPath("$.summary.focus.determinateFrames").value(5));
        // 다른 학생은 그 세션을 볼 수 없다
        call(get("/api/student/study-sessions/" + sid), STUDENT_105, null).andExpect(status().isNotFound());
    }
}
