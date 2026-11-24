package com.runnershigh.service.studentnav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentBank;
import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentOption;
import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentQuestion;
import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentType;
import com.runnershigh.service.studentnav.GuidanceCatalog.Career;
import com.runnershigh.service.studentnav.GuidanceCatalog.CareerPath;
import com.runnershigh.service.studentnav.GuidanceCatalog.CatalogSubject;
import com.runnershigh.service.studentnav.GuidanceCatalog.SubjectCatalog;
import com.runnershigh.service.studentnav.GuidanceRules.Candidate;
import com.runnershigh.service.studentnav.GuidanceRules.Engagement;
import com.runnershigh.service.studentnav.GuidanceRules.RecommendInput;
import com.runnershigh.service.studentnav.GuidanceRules.RecommendResult;
import com.runnershigh.service.studentnav.GuidanceRules.SelfReport;
import com.runnershigh.service.studentnav.GuidanceRules.TypeScore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 진단 채점·선택과목 추천 계산(DATA_AND_ALGORITHM_DESIGN 8장) */
class GuidanceRulesTest {

    static final AssessmentBank BANK = GuidanceCatalog.validate(new AssessmentBank("t-v1", "진단", true, "예시",
            List.of(new AssessmentType("A", "가형", ""), new AssessmentType("B", "나형", ""), new AssessmentType("C", "다형", "")),
            List.of(new AssessmentQuestion("q1", "문항1", List.of(new AssessmentOption("a", "가", Map.of("A", 2)), new AssessmentOption("b", "나", Map.of("B", 2)))),
                    new AssessmentQuestion("q2", "문항2", List.of(new AssessmentOption("a", "가", Map.of("A", 1, "C", 1)), new AssessmentOption("b", "다", Map.of("C", 2)))))));

    @Test
    void 유형_점수는_고른_보기_점수_합을_유형_최대_점수로_나눈다() {
        List<TypeScore> s = GuidanceRules.scoreAssessment(BANK, Map.of("q1", "a", "q2", "a"));
        assertEquals(List.of("A", "C", "B"), s.stream().map(TypeScore::code).toList());
        assertEquals(1.0, s.get(0).ratio()); // 3/3
        assertEquals(0.5, s.get(1).ratio()); // 1/2
        assertEquals(0.0, s.get(2).ratio());
    }

    @Test
    void 답하지_않은_문항이나_없는_보기는_거부한다() {
        assertThrows(NavException.class, () -> GuidanceRules.scoreAssessment(BANK, Map.of("q1", "a")));
        assertThrows(NavException.class, () -> GuidanceRules.scoreAssessment(BANK, Map.of("q1", "a", "q2", "z")));
        assertThrows(NavException.class, () -> GuidanceRules.scoreAssessment(BANK, Map.of("q1", "a", "x9", "a")));
    }

    static final SubjectCatalog CATALOG = GuidanceCatalog.validate(new SubjectCatalog("c-v1", true, "예시", "예시", List.of(
            new CatalogSubject("INFO", "정보", "정보", List.of(2), List.of(), List.of("코딩"), ""),
            new CatalogSubject("AI", "인공지능 기초", "정보", List.of(3), List.of("INFO"), List.of("코딩"), ""),
            new CatalogSubject("PROB", "확률과 통계", "수학", List.of(2, 3), List.of(), List.of("수학"), ""),
            new CatalogSubject("LIT", "문학", "국어", List.of(2), List.of(), List.of("국어"), "")),
            List.of(new Career("AI_SW", "AI·소프트웨어", Map.of("CORE", List.of("INFO", "AI"), "RECOMMENDED", List.of("PROB")),
                    List.of(new CareerPath("AI·데이터", List.of("INFO", "AI", "PROB")))))));

    static RecommendInput input(int grade, List<String> careers, Map<String, SelfReport> r, Map<String, Engagement> e, Double base) {
        return new RecommendInput(grade, careers, r, e, base);
    }

    @Test
    void 진로와_흥미가_없으면_추천을_만들지_않는다() {
        RecommendResult r = GuidanceRules.recommend(CATALOG, input(2, List.of(), Map.of(), Map.of(), null));
        assertEquals("needs_input", r.status());
        assertTrue(r.recommendations().isEmpty());
    }

    @Test
    void 있는_지표만_가중치로_합치고_설계_예시와_같은_점수를_낸다() {
        // 설계 문서 예: C=1.0, I=0.75 → (0.40·1.0 + 0.30·0.75) / 0.70 = 0.893
        var reports = Map.of("INFO", new SelfReport("INFO", 4, null, null, false));
        RecommendResult r = GuidanceRules.recommend(CATALOG, input(2, List.of("AI_SW"), reports, Map.of(), null));
        Candidate info = r.recommendations().get(0);
        assertEquals("INFO", info.subjectCode());
        assertEquals(0.893, info.score());
        assertTrue(info.fewSignals());
        assertEquals(List.of("희망 진로(AI·소프트웨어) 핵심 과목", "흥미 4/5"), info.reasons());
        // 문학: 진로 연계 0 + 지표 1개 → 점수 없음(근거 부족)
        Candidate lit = r.candidates().stream().filter(c -> c.subjectCode().equals("LIT")).findFirst().orElseThrow();
        assertNull(lit.score());
    }

    @Test
    void 이수했거나_학년이_다르거나_선수_과목이_없으면_제외한다() {
        var reports = Map.of("PROB", new SelfReport("PROB", 5, "LEVEL_AE", "A", true));
        RecommendResult r = GuidanceRules.recommend(CATALOG, input(3, List.of("AI_SW"), reports, Map.of(), null));
        var reasons = r.excluded().stream().collect(java.util.stream.Collectors.toMap(x -> x.subjectCode(), x -> x.reason()));
        assertEquals("이미 이수한 과목", reasons.get("PROB"));
        assertEquals("3학년 개설 과목이 아님", reasons.get("INFO"));
        assertEquals("선수 과목 미이수: 정보", reasons.get("AI"));
    }

    @Test
    void 행동_몰입은_순공_3시간_이상일_때만_개인_평균_대비로_쓴다() {
        var reports = Map.of("INFO", new SelfReport("INFO", 3, "SCORE_100", "80", false));
        // 순공 2시간: 몰입 지표 빠짐
        Candidate few = GuidanceRules.recommend(CATALOG, input(2, List.of("AI_SW"), reports,
                Map.of("코딩", new Engagement(7200, 0.9)), 0.6)).candidates().get(0);
        assertNull(few.engagement());
        assertEquals("관련 과목 순공 3시간 미만", few.engagementNote());
        // 순공 6시간, 0.9 vs 평균 0.6 → (6·0.9 + 3·0.6)/9 = 0.8 → 0.5 + 0.2 = 0.7
        Candidate many = GuidanceRules.recommend(CATALOG, input(2, List.of("AI_SW"), reports,
                Map.of("코딩", new Engagement(21600, 0.9)), 0.6)).candidates().get(0);
        assertEquals(0.7, many.engagement());
        assertEquals(4, many.signals());
        // S = (0.4·1 + 0.3·0.5 + 0.2·0.8 + 0.1·0.7) / 1.0 = 0.78
        assertEquals(0.78, many.score());
    }

    @Test
    void 경로는_이수_가능_비율이_절반_이상일_때만_보여_준다() {
        var reports = Map.of("INFO", new SelfReport("INFO", 5, null, null, false), "PROB", new SelfReport("PROB", 4, null, null, false));
        RecommendResult g2 = GuidanceRules.recommend(CATALOG, input(2, List.of("AI_SW"), reports, Map.of(), null));
        assertEquals(1, g2.paths().size());
        assertEquals(0.667, g2.paths().get(0).availableRatio()); // 인공지능 기초는 2학년 미개설
        // 3학년: 정보 미이수 → 정보·인공지능 기초 제외, 확률과 통계만 → 1/3 → 경로 없음
        RecommendResult g3 = GuidanceRules.recommend(CATALOG, input(3, List.of("AI_SW"), reports, Map.of(), null));
        assertTrue(g3.paths().isEmpty());
    }

    @Test
    void 예시_자료_파일은_형식_검사를_통과한다() {
        GuidanceCatalog c = new GuidanceCatalog();
        assertTrue(c.assessment().example());
        assertEquals(12, c.assessment().questions().size());
        assertTrue(c.catalog().example());
        assertEquals(6, c.catalog().careers().size());
    }
}
