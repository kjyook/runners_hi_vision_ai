package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentBank;
import com.runnershigh.service.studentnav.GuidanceCatalog.SubjectCatalog;
import com.runnershigh.service.studentnav.GuidanceRepository.StoredRecommendation;
import com.runnershigh.service.studentnav.GuidanceRepository.StoredResult;
import com.runnershigh.service.studentnav.GuidanceRules.Engagement;
import com.runnershigh.service.studentnav.GuidanceRules.RecommendInput;
import com.runnershigh.service.studentnav.GuidanceRules.RecommendResult;
import com.runnershigh.service.studentnav.GuidanceRules.SelfReport;
import com.runnershigh.service.studentnav.GuidanceRules.TypeScore;
import com.runnershigh.service.studentnav.NavViews.MonthlyReport;
import com.runnershigh.service.studentnav.NavViews.SubjectMonthView;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 학습 성향 진단·선택과목 추천(SPEC-018-WI-07). 결과는 학생 본인만 본다(감독관 화면에 보이지 않음). */
@Service
@Transactional
public class GuidanceService {

    // ---- 화면 응답 ----
    public record QuestionView(String id, String text, List<OptionView> options) {
    }

    public record OptionView(String id, String text) {
    }

    public record ResultView(String resultId, String version, Instant submittedAt, boolean currentVersion, List<Map<String, Object>> top,
                             List<Map<String, Object>> scores) {
    }

    public record AssessmentView(String version, String title, boolean example, String notice, List<QuestionView> questions,
                                 ResultView latest, List<ResultView> history) {
    }

    public record SubjectView(String code, String name, String group, List<Integer> grades, List<String> prerequisites, String description) {
    }

    public record CareerView(String code, String name) {
    }

    public record RecommendationView(String recommendationId, Instant generatedAt, String algorithmVersion, String catalogVersion,
                                     boolean currentCatalog, Map<String, Object> weights, Map<String, Object> input, Map<String, Object> result) {
    }

    public record GuidanceView(String catalogVersion, boolean example, String curriculum, String notice, List<SubjectView> subjects,
                               List<CareerView> careerOptions, List<SelfReport> selfReports, List<String> careers,
                               Map<String, Double> weights, RecommendationView latest) {
    }

    private final GuidanceCatalog catalog;
    private final GuidanceRepository repo;
    private final ReportService reports;
    private final Clock clock;

    public GuidanceService(GuidanceCatalog catalog, GuidanceRepository repo, ReportService reports, Clock clock) {
        this.catalog = catalog;
        this.repo = repo;
        this.reports = reports;
        this.clock = clock;
    }

    // ---- 진단 ----

    @Transactional(readOnly = true)
    public AssessmentView assessment(Me me) {
        AssessmentBank b = catalog.assessment();
        List<QuestionView> qs = b.questions().stream().map(q -> new QuestionView(q.id(), q.text(),
                q.options().stream().map(o -> new OptionView(o.id(), o.text())).toList())).toList();
        List<ResultView> history = repo.results(me.facilityId(), me.studentId(), 5).stream().map(this::view).toList();
        return new AssessmentView(b.version(), b.title(), b.example(), b.notice(), qs, history.isEmpty() ? null : history.get(0), history);
    }

    public ResultView submit(Me me, Map<String, Object> raw) {
        Map<String, Object> body = NavInput.body(raw, Set.of("version", "answers"));
        String version = NavInput.text(body, "version", 64, true);
        AssessmentBank b = catalog.assessment();
        if (!b.version().equals(version)) throw NavException.conflict("assessment_changed", "진단 문항이 바뀌었어요. 화면을 새로 불러와 다시 답해 주세요.");
        if (!(body.get("answers") instanceof Map<?, ?> m)) throw NavException.bad("invalid_request", "answers 형식이 잘못되었습니다.");
        Map<String, String> answers = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            if (!(e.getKey() instanceof String k) || !(e.getValue() instanceof String v)) throw NavException.bad("invalid_request", "answers 형식이 잘못되었습니다.");
            answers.put(k, v);
        }
        List<TypeScore> scores = GuidanceRules.scoreAssessment(b, answers);
        String id = NavIds.next("assessment");
        Instant now = clock.instant();
        repo.saveResult(me.facilityId(), me.studentId(), id, b.version(), answers, scores, now);
        return view(repo.result(me.facilityId(), me.studentId(), id).orElseThrow());
    }

    private ResultView view(StoredResult r) {
        return new ResultView(r.resultId(), r.version(), r.submittedAt(), r.version().equals(catalog.assessment().version()),
                r.scores().subList(0, Math.min(3, r.scores().size())), r.scores());
    }

    // ---- 선택과목 ----

    @Transactional(readOnly = true)
    public GuidanceView guidance(Me me) {
        SubjectCatalog c = catalog.catalog();
        return new GuidanceView(c.version(), c.example(), c.curriculum(), c.notice(),
                c.subjects().stream().map(s -> new SubjectView(s.code(), s.name(), s.group(), s.grades(), s.prerequisites(), s.description())).toList(),
                c.careers().stream().map(k -> new CareerView(k.code(), k.name())).toList(),
                repo.selfReports(me.facilityId(), me.studentId()), repo.careers(me.facilityId(), me.studentId()), GuidanceRules.WEIGHTS,
                repo.latestRecommendation(me.facilityId(), me.studentId()).map(this::view).orElse(null));
    }

    public GuidanceView putSelfReports(Me me, Map<String, Object> raw) {
        Map<String, Object> body = NavInput.body(raw, Set.of("items"));
        if (!(body.get("items") instanceof List<?> list) || list.size() > catalog.catalog().subjects().size())
            throw NavException.bad("invalid_request", "items 형식이 잘못되었습니다.");
        Set<String> codes = new HashSet<>();
        catalog.catalog().subjects().forEach(s -> codes.add(s.code()));
        List<SelfReport> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> rawItem)) throw NavException.bad("invalid_request", "items 형식이 잘못되었습니다.");
            @SuppressWarnings("unchecked") Map<String, Object> item = NavInput.body((Map<String, Object>) rawItem,
                    Set.of("subjectCode", "interest", "achievementScale", "achievementValue", "completed"));
            String code = NavInput.id(item, "subjectCode");
            if (code == null || !codes.contains(code) || !seen.add(code)) throw NavException.bad("invalid_request", "과목 코드가 잘못되었습니다.");
            Integer interest = NavInput.integer(item, "interest", 1, 5);
            String scale = NavInput.member(item, "achievementScale", Set.of("SCORE_100", "LEVEL_AE"));
            Object rawValue = item.get("achievementValue");
            String value = null;
            if (scale != null) {
                value = rawValue == null ? null : String.valueOf(rawValue instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()) ? n.intValue() : rawValue);
                SelfReport probe = new SelfReport(code, null, scale, value, false);
                if (value == null || GuidanceRules.achievement(probe) == null)
                    throw NavException.bad("invalid_request", "SCORE_100".equals(scale) ? "성취 점수는 0~100 정수예요." : "성취도는 A~E 중 하나예요.");
            } else if (rawValue != null) {
                throw NavException.bad("invalid_request", "성취 척도를 함께 골라 주세요.");
            }
            Object completed = item.get("completed");
            if (completed != null && !(completed instanceof Boolean)) throw NavException.bad("invalid_request", "completed 형식이 잘못되었습니다.");
            boolean done = Boolean.TRUE.equals(completed);
            if (interest == null && scale == null && !done) continue;
            items.add(new SelfReport(code, interest, scale, value, done));
        }
        repo.replaceSelfReports(me.facilityId(), me.studentId(), catalog.catalog().version(), items, clock.instant());
        return guidance(me);
    }

    public GuidanceView putCareers(Me me, Map<String, Object> raw) {
        Map<String, Object> body = NavInput.body(raw, Set.of("careers"));
        if (!(body.get("careers") instanceof List<?> list) || list.size() > 3) throw NavException.bad("invalid_request", "희망 진로는 3개까지 고를 수 있어요.");
        Set<String> valid = new HashSet<>();
        catalog.catalog().careers().forEach(k -> valid.add(k.code()));
        List<String> codes = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof String s) || !valid.contains(s) || codes.contains(s)) throw NavException.bad("invalid_request", "진로 코드가 잘못되었습니다.");
            codes.add(s);
        }
        repo.replaceCareers(me.facilityId(), me.studentId(), catalog.catalog().version(), codes, clock.instant());
        return guidance(me);
    }

    public RecommendationView recommend(Me me, Map<String, Object> raw) {
        Map<String, Object> body = NavInput.body(raw, Set.of("grade"));
        Integer grade = NavInput.integer(body, "grade", 1, 3);
        if (grade == null) throw NavException.bad("invalid_request", "선택과목을 들을 학년을 골라 주세요.");
        List<String> careers = repo.careers(me.facilityId(), me.studentId());
        Map<String, SelfReport> reportsByCode = new HashMap<>();
        repo.selfReports(me.facilityId(), me.studentId()).forEach(r -> reportsByCode.put(r.subjectCode(), r));
        // 행동 몰입(보조): 이번 달·지난달 과목별 순공·몰입 관찰 비율
        YearMonth month = YearMonth.now(clock.withZone(StudyMetrics.ZONE));
        Map<String, double[]> agg = new HashMap<>();
        double baseNum = 0, baseDen = 0;
        for (YearMonth m : List.of(month.minusMonths(1), month)) {
            MonthlyReport r = reports.monthly(me, m);
            if (r.focusRate() != null && r.netStudySeconds() > 0) {
                baseNum += r.focusRate() * r.netStudySeconds();
                baseDen += r.netStudySeconds();
            }
            for (SubjectMonthView s : r.subjects()) {
                if (s.name() == null) continue;
                double[] a = agg.computeIfAbsent(s.name(), k -> new double[3]);
                a[0] += s.netStudySeconds();
                if (s.focusRate() != null) {
                    a[1] += s.focusRate() * s.netStudySeconds();
                    a[2] += s.netStudySeconds();
                }
            }
        }
        Map<String, Engagement> eng = new HashMap<>();
        agg.forEach((k, a) -> eng.put(k, new Engagement((long) a[0], a[2] > 0 ? a[1] / a[2] : null)));
        Double base = baseDen > 0 ? baseNum / baseDen : null;
        SubjectCatalog c = catalog.catalog();
        RecommendResult result = GuidanceRules.recommend(c, new RecommendInput(grade, careers, reportsByCode, eng, base));
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("grade", grade);
        input.put("careers", careers);
        input.put("selfReports", new ArrayList<>(reportsByCode.values()));
        input.put("baseFocusRate", base);
        Map<String, Object> engagement = new LinkedHashMap<>();
        eng.forEach((k, v) -> {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("netSeconds", v.netSeconds());
            e.put("rate", v.rate());
            engagement.put(k, e);
        });
        input.put("engagementBySubject", engagement);
        input.put("months", List.of(month.minusMonths(1).toString(), month.toString()));
        String id = NavIds.next("recommendation");
        repo.saveRecommendation(me.facilityId(), me.studentId(), id, clock.instant(), GuidanceRules.ALGORITHM_VERSION, c.version(),
                GuidanceRules.WEIGHTS, input, result);
        return repo.recommendation(me.facilityId(), me.studentId(), id).map(this::view).orElseThrow();
    }

    private RecommendationView view(StoredRecommendation r) {
        return new RecommendationView(r.recommendationId(), r.generatedAt(), r.algorithmVersion(), r.catalogVersion(),
                r.catalogVersion().equals(catalog.catalog().version()), r.weights(), r.input(), r.result());
    }
}
