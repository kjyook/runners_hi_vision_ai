package com.runnershigh.supervisor.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.runnershigh.supervisor.support.MySqlTestContainerConfig;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * SPEC-017 AC-06·07·08: 가능 시간·루틴·일간/주간/월간 리포트·홈 내비게이션·일 집계 캐시를 실제 MySQL 로 검증한다.
 * {@link StudentLearningIntegrationTest} 와 같은 설정(같은 컨텍스트·DB)을 쓰므로 학생 101~103 만 쓴다.
 * 기준 날짜 2026-11-18(수) 09:00 KST = 00:00Z.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({MySqlTestContainerConfig.class, StudentLearningIntegrationTest.ClockConfig.class})
class StudentReportIntegrationTest {

    static final String STUDENT_101 = "Bearer dev-student-101";
    static final String STUDENT_102 = "Bearer dev-student-102";
    static final String STUDENT_103 = "Bearer dev-student-103";
    static final Instant T = Instant.parse("2026-11-18T00:00:00Z");

    @Autowired
    MockMvc mvc;

    @Autowired
    StudentLearningIntegrationTest.MutableClock clock;

    @Autowired
    JdbcTemplate jdbc;

    private ResultActions call(MockHttpServletRequestBuilder req, String token, String body) throws Exception {
        req.header("Authorization", token);
        if (body != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(req);
    }

    private long id(ResultActions r, String path) throws Exception {
        return ((Number) JsonPath.read(r.andReturn().getResponse().getContentAsString(), path)).longValue();
    }

    @Test
    void 가능_시간으로_루틴을_만들고_고치면_EDITED_가_된다() throws Exception {
        clock.set(T.minusSeconds(3600));
        call(put("/api/student/availabilities"), STUDENT_101, """
                {"windows":[{"weekday":3,"start":"09:00","end":"12:00"}]}""").andExpect(status().isOk())
                .andExpect(jsonPath("$[0].start").value("09:00:00"));
        call(put("/api/student/availabilities"), STUDENT_101, """
                {"windows":[{"weekday":8,"start":"09:00","end":"12:00"}]}""").andExpect(status().isBadRequest());
        long hard = id(call(post("/api/student/study-plans"), STUDENT_101, """
                {"title":"수학","planDate":"2026-11-18","difficulty":3,"expectedMinutes":90}"""), "$.planId");
        call(post("/api/student/study-plans"), STUDENT_101, """
                {"title":"영어 단어","planDate":"2026-11-18","difficulty":1,"expectedMinutes":40}""");

        String r = call(post("/api/student/routines?date=2026-11-18"), STUDENT_101, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.generatedBy").value("RULE"))
                .andReturn().getResponse().getContentAsString();
        List<Object> study = JsonPath.read(r, "$.blocks[?(@.type == 'STUDY')]");
        assertEquals(3, study.size(), "90분 → 2블록, 40분 → 1블록 (기본 50분)");
        List<Object> hardBlocks = JsonPath.read(r, "$.blocks[?(@.planId == " + hard + ")]");
        assertEquals(2, hardBlocks.size());
        long blockId = ((Number) JsonPath.read(r, "$.blocks[0].blockId")).longValue();

        call(patch("/api/student/routines/blocks/" + blockId), STUDENT_102, "{\"status\":\"DONE\"}").andExpect(status().isNotFound());
        call(patch("/api/student/routines/blocks/" + blockId), STUDENT_101, "{\"status\":\"DONE\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.generatedBy").value("EDITED"))
                .andExpect(jsonPath("$.blocks[0].status").value("DONE"));
        call(get("/api/student/routines?date=2026-11-18"), STUDENT_102, null).andExpect(jsonPath("$.routine").doesNotExist());
        call(post("/api/student/routines?date=2026-11-19"), STUDENT_101, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("NO_AVAILABILITY"));
    }

    private void frame(String session, String frameId, Instant at, boolean phone, boolean hand) throws Exception {
        clock.set(at);
        call(post("/api/vision/results"), STUDENT_103, """
                {"studentId": 103, "sessionId": "%s", "frameId": "%s", "capturedAt": "%s",
                 "categories": {"presence": true, "lyingDown": false, "phoneUsage": %s, "headDown": false, "handVisible": %s}}
                """.formatted(session, frameId, at, phone, hand)).andExpect(status().isAccepted());
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            String res = call(get("/api/vision/frames/" + frameId), STUDENT_103, null).andReturn().getResponse().getContentAsString();
            if (!"PENDING".equals(JsonPath.read(res, "$.outcome"))) {
                assertEquals("APPLIED", JsonPath.read(res, "$.outcome"));
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("프레임 처리 대기 시간 초과: " + frameId);
    }

    @Test
    void 리포트와_홈은_세션_프레임을_시간별로_집계하고_지난_날은_캐시를_쓴다() throws Exception {
        clock.set(T);
        long plan = id(call(post("/api/student/study-plans"), STUDENT_103, """
                {"title":"수학 문제","subjectId":1,"planDate":"2026-11-18","targetAmount":30,"unit":"PROBLEM"}"""), "$.planId");
        long sid = id(call(post("/api/student/study-sessions"), STUDENT_103,
                "{\"planId\":" + plan + ",\"sessionType\":\"SELF_STUDY\",\"monitoringSessionId\":\"nav-rep-103\"}")
                .andExpect(status().isCreated()), "$.sessionId");
        // 몰입·몰입·폰·몰입·판단 불가·몰입, 20초 간격
        frame("nav-rep-103", "nav-rep-f1", T.plusSeconds(10), false, true);
        frame("nav-rep-103", "nav-rep-f2", T.plusSeconds(30), false, true);
        frame("nav-rep-103", "nav-rep-f3", T.plusSeconds(50), true, true);
        frame("nav-rep-103", "nav-rep-f4", T.plusSeconds(70), false, true);
        frame("nav-rep-103", "nav-rep-f5", T.plusSeconds(90), false, false);
        frame("nav-rep-103", "nav-rep-f6", T.plusSeconds(110), false, true);
        clock.set(T.plusSeconds(115));
        // 진행 중 세션: 홈
        call(get("/api/student/navigation"), STUDENT_103, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.progress.plansTotal").value(1))
                .andExpect(jsonPath("$.session.sessionId").value(sid))
                .andExpect(jsonPath("$.budget.items[0].key").value("FOCUSED"))
                .andExpect(jsonPath("$.budget.items[0].seconds").value(60))
                .andExpect(jsonPath("$.breakRule.blockMinutes").value(50))
                .andExpect(jsonPath("$.breakRule.suggestion").doesNotExist());
        clock.set(T.plusSeconds(120));
        call(patch("/api/student/study-sessions/" + sid + "/finish"), STUDENT_103, null).andExpect(status().isOk());

        call(get("/api/student/reports/daily?date=2026-11-18"), STUDENT_103, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.studySeconds").value(120))
                .andExpect(jsonPath("$.netStudySeconds").value(120))
                .andExpect(jsonPath("$.focus.rate").value(0.8))
                .andExpect(jsonPath("$.focus.determinateFrames").value(5))
                .andExpect(jsonPath("$.longestStreakSeconds").value(40))
                .andExpect(jsonPath("$.hourly[9].studySeconds").value(120))
                .andExpect(jsonPath("$.hourly[9].cells[0].state").value("FOCUSED"))
                .andExpect(jsonPath("$.hourly[9].cells[1].state").doesNotExist())
                .andExpect(jsonPath("$.subjects[0].name").value("[테스트] 수학"))
                .andExpect(jsonPath("$.subjects[0].netStudySeconds").value(120))
                .andExpect(jsonPath("$.planCompletion.total").value(1))
                .andExpect(jsonPath("$.forecast.best").doesNotExist());
        call(get("/api/student/reports/daily?date=2026-11-18"), STUDENT_102, null).andExpect(jsonPath("$.studySeconds").value(0));

        call(get("/api/student/reports/weekly?weekStart=2026-11-18"), STUDENT_103, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.weekStart").value("2026-11-16"))
                .andExpect(jsonPath("$.studySeconds").value(120))
                .andExpect(jsonPath("$.days[2].studySeconds").value(120))
                .andExpect(jsonPath("$.selfStudyRatio").value(1.0))
                .andExpect(jsonPath("$.habits[0].rule").value("NOT_ENOUGH_DATA"));
        call(get("/api/student/reports/monthly?month=2026-11"), STUDENT_103, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.calendar[17].date").value("2026-11-18"))
                .andExpect(jsonPath("$.calendar[17].studySeconds").value(120))
                .andExpect(jsonPath("$.studyDays").value(1));
        call(get("/api/student/reports/monthly?month=2026-13"), STUDENT_103, null).andExpect(status().isBadRequest());

        // 이틀 뒤: 11-18 은 확정된 날 → 캐시 저장·재사용, 값은 같다
        clock.set(Instant.parse("2026-11-20T03:00:00Z"));
        call(get("/api/student/reports/weekly?weekStart=2026-11-16"), STUDENT_103, null)
                .andExpect(jsonPath("$.days[2].studySeconds").value(120))
                .andExpect(jsonPath("$.heatmap[?(@.dayIndex == 2 && @.hour == 8)].determinateFrames").value(5));
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from nav_focus_days where student_id = 103 and study_date = '2026-11-18'", Integer.class));
        assertEquals(4, jdbc.queryForObject(
                "select focused_frames from nav_focus_hourly where student_id = 103 and study_date = '2026-11-18' and hour = 9",
                Integer.class));
        call(get("/api/student/reports/weekly?weekStart=2026-11-16"), STUDENT_103, null)
                .andExpect(jsonPath("$.days[2].studySeconds").value(120))
                .andExpect(jsonPath("$.focusRate").value(0.8));
    }
}
