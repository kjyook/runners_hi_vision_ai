package com.runnershigh.supervisor.api;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.runnershigh.supervisor.support.MySqlTestContainerConfig;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 수신(202) → 비동기 판정 → 알림 → 기관별 조회 → 권한 차단 → 이미지 송수신을 실제 MySQL(Testcontainers)로 검증한다.
 * 토큰은 test 시드(db/testseed)의 개발용 값이다. 테스트마다 다른 학생을 써서 같은 DB 를 공유해도 섞이지 않게 한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(MySqlTestContainerConfig.class)
class SupervisorFlowIntegrationTest {

    static final String SUPERVISOR_A = "Bearer dev-supervisor-a";
    static final String SUPERVISOR_B = "Bearer dev-supervisor-b";
    static final String INGEST_A = "Bearer dev-ingest-a";
    static final String INGEST_B = "Bearer dev-ingest-b";
    static final String STUDENT_101 = "Bearer dev-student-101";
    static final String STUDENT_107 = "Bearer dev-student-107";

    /** 최소 JPEG 헤더(형식 판별용 매직 바이트 + 패딩) */
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1, 1, 0, 0, 1};

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    private final OffsetDateTime base = OffsetDateTime.now(ZoneOffset.ofHours(9)).minusMinutes(30).truncatedTo(ChronoUnit.SECONDS);

    private String json(long studentId, String session, String frameId, long offsetSeconds,
                        boolean presence, boolean lying, boolean phone, boolean withImageRef) {
        return """
                {"studentId": %d, "sessionId": "%s", "frameId": "%s", "capturedAt": "%s", %s
                 "categories": {"presence": %s, "lyingDown": %s, "phoneUsage": %s, "headDown": false, "handVisible": true},
                 "confidence": {"presence": 0.12}}
                """.formatted(studentId, session, frameId, base.plusSeconds(offsetSeconds),
                withImageRef ? "\"imageRef\": \"img-" + frameId + "\"," : "", presence, lying, phone);
    }

    private ResultActions send(String token, long studentId, String session, String frameId, long offsetSeconds,
                               boolean presence, boolean lying, boolean phone) throws Exception {
        return mvc.perform(post("/api/vision/results").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json(studentId, session, frameId, offsetSeconds, presence, lying, phone, false)));
    }

    /** 캡처 이미지와 결과를 함께 보낸다(multipart). 서버가 만든 imageRef 를 돌려준다. */
    private String uploadAndAwait(String token, long studentId, String session, String frameId, long offsetSeconds,
                                  boolean presence, boolean lying, boolean phone) throws Exception {
        String meta = json(studentId, session, frameId, offsetSeconds, presence, lying, phone, false);
        String body = mvc.perform(multipart("/api/vision/frames")
                        .file(new MockMultipartFile("metadata", "", MediaType.APPLICATION_JSON_VALUE, meta.getBytes()))
                        .file(new MockMultipartFile("image", "frame.jpg", MediaType.IMAGE_JPEG_VALUE, JPEG))
                        .header("Authorization", token))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.imageStored").value(true))
                .andReturn().getResponse().getContentAsString();
        assertEquals("APPLIED", awaitOutcome(token, frameId));
        return JsonPath.read(body, "$.imageRef");
    }

    private ResultActions sendWithImageRef(String token, long studentId, String session, String frameId, long offsetSeconds,
                                           String imageRef) throws Exception {
        String body = json(studentId, session, frameId, offsetSeconds, true, false, false, false)
                .replace("\"categories\"", "\"imageRef\": \"" + imageRef + "\", \"categories\"");
        return mvc.perform(post("/api/vision/results").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 비동기 판정이 끝날 때까지 기다린 뒤 처리 결과(outcome)를 돌려준다 */
    private String awaitOutcome(String token, String frameId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            String body = mvc.perform(get("/api/vision/frames/" + frameId).header("Authorization", token))
                    .andReturn().getResponse().getContentAsString();
            String outcome = JsonPath.read(body, "$.outcome");
            if (!"PENDING".equals(outcome)) {
                return outcome;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("프레임 처리 대기 시간 초과: " + frameId);
    }

    private void sendAndAwait(String token, long studentId, String session, String frameId, long offsetSeconds,
                              boolean presence, boolean lying, boolean phone) throws Exception {
        send(token, studentId, session, frameId, offsetSeconds, presence, lying, phone)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.result").value("ACCEPTED"));
        assertEquals("APPLIED", awaitOutcome(token, frameId));
    }

    @Test
    void 휴대폰_지속시_비몰입_알림_1회_그리고_3분류_조회() throws Exception {
        for (int i = 0; i <= 12; i++) { // 0~240초, 카메라 이미지 포함
            uploadAndAwait(INGEST_A, 102, "s-102", "f102-" + i, i * 20L, true, false, true);
        }
        mvc.perform(get("/api/supervisor/students").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.students[?(@.studentId == 102)].status").value("NON_FOCUSED"))
                .andExpect(jsonPath("$.students[?(@.studentId == 102)].category").value("NON_FOCUSED"))
                .andExpect(jsonPath("$.students[?(@.studentId == 102)].reason").value("PHONE_USAGE"))
                .andExpect(jsonPath("$.students[?(@.studentId == 102)].durationSeconds").value(240))
                .andExpect(jsonPath("$.students[?(@.studentId == 103)].sessionState").value("NONE"))
                .andExpect(jsonPath("$.students[?(@.studentId == 103)].category").value((Object) null))
                .andExpect(jsonPath("$.students[0].nonFocusScore").value(nullValue()));

        mvc.perform(get("/api/supervisor/alerts?status=OPEN").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.studentId == 102)]", hasSize(1)))
                .andExpect(jsonPath("$[?(@.studentId == 102)].reason").value("PHONE_USAGE"))
                .andExpect(jsonPath("$[?(@.studentId == 102)].evidenceImageRefs[*]", hasSize(3)));

        mvc.perform(get("/api/supervisor/alerts").header("Authorization", SUPERVISOR_B))
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/supervisor/students/102").header("Authorization", SUPERVISOR_B))
                .andExpect(status().isNotFound());
    }

    @Test
    void 의심은_확인필요로_분류() throws Exception {
        for (int i = 0; i <= 4; i++) { // 0~80초 엎드림 → 의심(60초)
            sendAndAwait(INGEST_A, 108, "s-108", "f108-" + i, i * 20L, true, true, false);
        }
        mvc.perform(get("/api/supervisor/students").header("Authorization", SUPERVISOR_A))
                .andExpect(jsonPath("$.students[?(@.studentId == 108)].status").value("SUSPECTED"))
                .andExpect(jsonPath("$.students[?(@.studentId == 108)].category").value("CHECK_NEEDED"))
                .andExpect(jsonPath("$.students[?(@.studentId == 108)].checkReason").value("SUSPECTED_BEHAVIOR"));
    }

    @Test
    void 중복과_역순_프레임() throws Exception {
        sendAndAwait(INGEST_A, 104, "s-104", "f104-a", 40, true, false, false);
        send(INGEST_A, 104, "s-104", "f104-a", 40, true, false, false)
                .andExpect(status().isOk()).andExpect(jsonPath("$.result").value("DUPLICATE"));
        send(INGEST_A, 104, "s-104", "f104-b", 20, true, false, false).andExpect(status().isAccepted());
        assertEquals("IGNORED_OUT_OF_ORDER", awaitOutcome(INGEST_A, "f104-b"));
    }

    @Test
    void 수신_권한_차단() throws Exception {
        send(INGEST_B, 101, "s-101", "f101-x", 0, true, false, false).andExpect(status().isForbidden());
        send(STUDENT_101, 102, "s-102x", "f102-x", 0, true, false, false).andExpect(status().isForbidden());
        send(STUDENT_101, 101, "s-101", "f101-y", 0, true, false, false).andExpect(status().isAccepted());
        send(SUPERVISOR_A, 101, "s-101", "f101-z", 20, true, false, false).andExpect(status().isForbidden());
        mvc.perform(get("/api/supervisor/students")).andExpect(status().isUnauthorized());
        // 다른 학생의 프레임 결과는 조회할 수 없음
        mvc.perform(get("/api/vision/frames/f101-y").header("Authorization", STUDENT_107)).andExpect(status().isNotFound());
    }

    @Test
    void 알림_확인과_imageRef_없는_이벤트() throws Exception {
        for (int i = 0; i <= 9; i++) {
            sendAndAwait(INGEST_A, 105, "s-105", "f105-" + i, i * 20L, true, true, false);
        }
        String alerts = mvc.perform(get("/api/supervisor/alerts?status=OPEN").header("Authorization", SUPERVISOR_A))
                .andReturn().getResponse().getContentAsString();
        List<Number> alertIds = JsonPath.read(alerts, "$[?(@.studentId == 105)].alertId");
        List<Number> eventIds = JsonPath.read(alerts, "$[?(@.studentId == 105)].eventId");
        assertEquals(1, alertIds.size());
        long alertId = alertIds.get(0).longValue();
        long eventId = eventIds.get(0).longValue();

        mvc.perform(patch("/api/supervisor/alerts/" + alertId + "/acknowledge").header("Authorization", SUPERVISOR_B))
                .andExpect(status().isNotFound());
        mvc.perform(patch("/api/supervisor/alerts/" + alertId + "/acknowledge").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk()).andExpect(jsonPath("$.acknowledged").value(true));

        // 이미지 없이 보낸 프레임만으로 만든 이벤트: 근거 이미지 참조 0건, 원본 요청은 404 → 화면은 "참조 없음" 처리
        mvc.perform(get("/api/supervisor/events/" + eventId + "/images").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/supervisor/events/" + eventId + "/images/START").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/supervisor/events/" + eventId + "/images").header("Authorization", SUPERVISOR_B))
                .andExpect(status().isNotFound());
    }

    @Test
    void 카메라_이미지_업로드와_감독관_확인() throws Exception {
        String meta = json(107, "s-107", "f107-0", 0, true, false, false, false);
        String body = mvc.perform(multipart("/api/vision/frames")
                        .file(new MockMultipartFile("metadata", "", MediaType.APPLICATION_JSON_VALUE, meta.getBytes()))
                        .file(new MockMultipartFile("image", "frame.jpg", MediaType.IMAGE_JPEG_VALUE, JPEG))
                        .header("Authorization", STUDENT_107))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.imageStored").value(true))
                .andReturn().getResponse().getContentAsString();
        String imageRef = JsonPath.read(body, "$.imageRef");
        assertNotEquals(null, imageRef);
        assertEquals("APPLIED", awaitOutcome(STUDENT_107, "f107-0"));

        mvc.perform(get("/api/supervisor/students/107").header("Authorization", SUPERVISOR_A))
                .andExpect(jsonPath("$.latestImage.imageRef").value(imageRef));
        byte[] bytes = mvc.perform(get("/api/supervisor/students/107/images/" + imageRef).header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertArrayEquals(JPEG, bytes);
        mvc.perform(get("/api/supervisor/students/107/images/" + imageRef).header("Authorization", SUPERVISOR_B))
                .andExpect(status().isNotFound());

        // 이미지가 아닌 파일은 거부
        String meta2 = json(107, "s-107", "f107-1", 20, true, false, false, false);
        mvc.perform(multipart("/api/vision/frames")
                        .file(new MockMultipartFile("metadata", "", MediaType.APPLICATION_JSON_VALUE, meta2.getBytes()))
                        .file(new MockMultipartFile("image", "x.jpg", MediaType.IMAGE_JPEG_VALUE, "not-an-image-file".getBytes()))
                        .header("Authorization", STUDENT_107))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void imageRef_소유권_검증과_기관_간_이미지_차단() throws Exception {
        // 109(A 기관, 다른 테스트가 쓰지 않는 학생)와 201(B 기관)이 각자 이미지를 올린다
        String imgOf109 = uploadAndAwait(INGEST_A, 109, "s-109", "f109-0", 0, true, false, false);
        String imgOf201 = uploadAndAwait(INGEST_B, 201, "s-201", "f201-0", 0, true, false, false);

        // 1) 학생 기기가 다른 학생의 imageRef 를 보냄 → 403, 프레임 미생성
        sendWithImageRef(STUDENT_101, 101, "s-101r", "f101-ref", 0, imgOf109)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("IMAGE_REF_NOT_ALLOWED"));
        mvc.perform(get("/api/vision/frames/f101-ref").header("Authorization", STUDENT_101)).andExpect(status().isNotFound());
        // 2) 수집 서비스가 다른 기관 학생의 imageRef 를 보냄 → 403
        sendWithImageRef(INGEST_A, 104, "s-104r", "f104-ref", 0, imgOf201)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("IMAGE_REF_NOT_OWNED"));
        // 같은 기관이라도 다른 학생의 이미지는 거부
        sendWithImageRef(INGEST_A, 104, "s-104r", "f104-ref2", 20, imgOf109)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("IMAGE_REF_NOT_OWNED"));
        // 자기 학생의 서버 저장 이미지는 참조 가능
        sendWithImageRef(INGEST_A, 109, "s-109", "f109-ref", 20, imgOf109)
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.imageRef").value(imgOf109));

        // 3) 이벤트와 이미지의 기관이 다른 비정상 근거 행 → 원본 조회 404(B 기관 이미지가 A 감독관에게 노출되지 않음)
        for (int i = 1; i <= 9; i++) {
            uploadAndAwait(INGEST_A, 109, "s-109", "f109-" + i, 20L + i * 20L, false, false, false); // 자리 비움 20~200초
        }
        for (int i = 10; i <= 16; i++) {
            uploadAndAwait(INGEST_A, 109, "s-109", "f109-" + i, 20L + i * 20L, false, false, false); // 340초까지 → 비몰입(300초)
        }
        String alerts = mvc.perform(get("/api/supervisor/alerts?status=ALL").header("Authorization", SUPERVISOR_A))
                .andReturn().getResponse().getContentAsString();
        List<Number> eventIds = JsonPath.read(alerts, "$[?(@.studentId == 109)].eventId");
        assertEquals(1, eventIds.size());
        long eventId = eventIds.get(0).longValue();

        // 4) 정상 근거 이미지 → 200 + 원본 바이트
        byte[] ok = mvc.perform(get("/api/supervisor/events/" + eventId + "/images/START").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertArrayEquals(JPEG, ok);

        jdbc.update("UPDATE non_focus_events SET start_image_ref = ? WHERE id = ?", imgOf201, eventId);
        mvc.perform(get("/api/supervisor/events/" + eventId + "/images/START").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isNotFound());
        // B 기관 감독관도 A 기관 이벤트로는 볼 수 없음
        mvc.perform(get("/api/supervisor/events/" + eventId + "/images/START").header("Authorization", SUPERVISOR_B))
                .andExpect(status().isNotFound());
    }

    @Test
    void 세션_휴식중에는_판정하지_않음() throws Exception {
        sendAndAwait(INGEST_A, 106, "s-106", "f106-0", 0, false, false, false);
        mvc.perform(patch("/api/vision/sessions/s-106").header("Authorization", INGEST_A)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"state\":\"PAUSED\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.change").value("APPLIED"));
        // 같은 요청을 다시 보내도 결과가 같다(멱등)
        mvc.perform(patch("/api/vision/sessions/s-106").header("Authorization", INGEST_A)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"state\":\"PAUSED\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.change").value("UNCHANGED"));
        mvc.perform(get("/api/vision/sessions/s-106").header("Authorization", INGEST_A))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PAUSED"));
        send(INGEST_A, 106, "s-106", "f106-1", 20, false, false, false).andExpect(status().isAccepted());
        assertEquals("IGNORED_SESSION_PAUSED", awaitOutcome(INGEST_A, "f106-1"));
        mvc.perform(get("/api/supervisor/students/106").header("Authorization", SUPERVISOR_A))
                .andExpect(jsonPath("$.student.sessionState").value("PAUSED"))
                .andExpect(jsonPath("$.student.category").value(nullValue()))
                .andExpect(jsonPath("$.behaviors", hasSize(0)));
    }

    @Test
    void 카테고리_unknown_과_신뢰값을_받아_저장하고_상세에_표시한다() throws Exception {
        // V3 마이그레이션 이후 스키마로 저장·조회되는지 확인한다(SPEC-014 v2).
        String body = """
                {"studentId":110,"sessionId":"s-110","frameId":"f110-0","capturedAt":"%s",
                 "categories":{"presence":{"value":true,"confidence":0.97},"lyingDown":{"value":false,"confidence":0.88},
                   "phoneUsage":{"value":"unknown","confidence":0.41},"headDown":"unknown","handVisible":true}}
                """.formatted(base);
        mvc.perform(post("/api/vision/results").header("Authorization", INGEST_A)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted());
        assertEquals("APPLIED", awaitOutcome(INGEST_A, "f110-0"));
        assertEquals("UNKNOWN", jdbc.queryForObject(
                "select phone_usage from vision_frames where frame_id = 'f110-0'", String.class));
        assertEquals(0.41, jdbc.queryForObject(
                "select phone_usage_confidence from vision_frames where frame_id = 'f110-0'", Double.class));

        mvc.perform(get("/api/supervisor/students/110").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.student.category").value("FOCUSED"))
                .andExpect(jsonPath("$.latestObservation.frameId").value("f110-0"))
                .andExpect(jsonPath("$.latestObservation.categories.presence.value").value("YES"))
                .andExpect(jsonPath("$.latestObservation.categories.presence.confidence").value(0.97))
                .andExpect(jsonPath("$.latestObservation.categories.phoneUsage.value").value("UNKNOWN"))
                .andExpect(jsonPath("$.latestObservation.categories.headDown.confidence").value((Object) null));

        // 신뢰값이 0~1 밖이거나 값 형식이 틀리면 400
        String outOfRange = body.replace("f110-0", "f110-1").replace("0.41", "1.5");
        mvc.perform(post("/api/vision/results").header("Authorization", INGEST_A)
                        .contentType(MediaType.APPLICATION_JSON).content(outOfRange))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        String badValue = body.replace("f110-0", "f110-2").replace("\"headDown\":\"unknown\"", "\"headDown\":\"maybe\"");
        mvc.perform(post("/api/vision/results").header("Authorization", INGEST_A)
                        .contentType(MediaType.APPLICATION_JSON).content(badValue))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void 반_현황_리포트와_상태_확인_필요_알림() throws Exception {
        // SPEC-015: 학생 111 휴대폰 60초(의심=주의), 학생 112 분석 불가(카메라 문제 → 상태 확인 필요 알림)
        for (int i = 0; i <= 3; i++) {
            sendAndAwait(INGEST_A, 111, "s-111", "f111-" + i, i * 20L, true, false, true);
        }
        String unavailable = """
                {"studentId":112,"sessionId":"s-112","frameId":"f112-0","capturedAt":"%s","frameStatus":"UNAVAILABLE"}
                """.formatted(base);
        mvc.perform(post("/api/vision/results").header("Authorization", INGEST_A)
                .contentType(MediaType.APPLICATION_JSON).content(unavailable)).andExpect(status().isAccepted());
        assertEquals("APPLIED", awaitOutcome(INGEST_A, "f112-0"));

        mvc.perform(get("/api/supervisor/classrooms").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[1].classroomId").value(2));
        mvc.perform(get("/api/supervisor/classrooms").header("Authorization", SUPERVISOR_B))
                .andExpect(jsonPath("$", hasSize(1)));

        mvc.perform(get("/api/supervisor/classrooms/2/overview").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.classroom.classroomId").value(2))
                .andExpect(jsonPath("$.comparison", hasSize(2)))
                .andExpect(jsonPath("$.hourlyTrend", hasSize(7)))
                .andExpect(jsonPath("$.students[?(@.studentId == 111)].label").value("PHONE_USAGE"))
                .andExpect(jsonPath("$.students[?(@.studentId == 111)].attention").value(true))
                .andExpect(jsonPath("$.students[?(@.studentId == 112)].label").value("CHECK_NEEDED"))
                .andExpect(jsonPath("$.students[?(@.studentId == 111)].focusRate10m").value((Object) null));
        String overview = mvc.perform(get("/api/supervisor/classrooms/2/overview").header("Authorization", SUPERVISOR_A))
                .andReturn().getResponse().getContentAsString();
        List<Boolean> attention = JsonPath.read(overview, "$.students[*].attention");
        assertEquals(true, attention.get(0), "주의 학생이 목록 맨 위");
        mvc.perform(get("/api/supervisor/classrooms/2/overview").header("Authorization", SUPERVISOR_B))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/supervisor/students/111/report?minutes=60").header("Authorization", SUPERVISOR_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timeline", hasSize(60)));
        mvc.perform(get("/api/supervisor/students/111/report").header("Authorization", SUPERVISOR_B))
                .andExpect(status().isNotFound());

        String alerts = mvc.perform(get("/api/supervisor/alerts?status=ALL").header("Authorization", SUPERVISOR_A))
                .andReturn().getResponse().getContentAsString();
        List<String> types = JsonPath.read(alerts, "$[?(@.studentId == 112)].alertType");
        assertEquals(List.of("CHECK_NEEDED"), types);
        mvc.perform(get("/api/supervisor/me").header("Authorization", SUPERVISOR_A))
                .andExpect(jsonPath("$.dataSource").value("LOCAL_TEST"));
    }

    @Test
    void 미래_캡처시각과_카테고리_누락은_거부() throws Exception {
        String future = """
                {"studentId":101,"sessionId":"s-1","frameId":"ff","capturedAt":"%s",
                 "categories":{"presence":true,"lyingDown":false,"phoneUsage":false,"headDown":false,"handVisible":true}}
                """.formatted(OffsetDateTime.now().plusHours(1));
        mvc.perform(post("/api/vision/results").header("Authorization", INGEST_A)
                        .contentType(MediaType.APPLICATION_JSON).content(future))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CAPTURED_AT_IN_FUTURE"));
        String missing = """
                {"studentId":101,"sessionId":"s-1","frameId":"fm","capturedAt":"%s"}
                """.formatted(base);
        mvc.perform(post("/api/vision/results").header("Authorization", INGEST_A)
                        .contentType(MediaType.APPLICATION_JSON).content(missing))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CATEGORIES_REQUIRED"));
    }
}
