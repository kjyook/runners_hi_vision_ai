package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentBank;
import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentOption;
import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentQuestion;
import com.runnershigh.service.studentnav.GuidanceCatalog.AssessmentType;
import com.runnershigh.service.studentnav.GuidanceCatalog.Career;
import com.runnershigh.service.studentnav.GuidanceCatalog.CareerPath;
import com.runnershigh.service.studentnav.GuidanceCatalog.CatalogSubject;
import com.runnershigh.service.studentnav.GuidanceCatalog.SubjectCatalog;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 진단 채점과 선택과목 추천 계산(순수 함수, DATA_AND_ALGORITHM_DESIGN 8장). 수치·과목명을 지어내지 않고 입력과 자료 파일에서만 만든다.
 */
public final class GuidanceRules {
    private GuidanceRules() {
    }

    // ---- 8.5 학습 성향 진단 ----

    public record TypeScore(String code, String label, String description, int points, int maxPoints, double ratio) {
    }

    /** 유형 점수 = 고른 보기 점수 합 / 유형 최대 점수. 높은 순(같으면 자료 순서). 모든 문항에 답해야 한다. */
    public static List<TypeScore> scoreAssessment(AssessmentBank bank, Map<String, String> answers) {
        if (answers == null || answers.size() != bank.questions().size())
            throw NavException.bad("incomplete_answers", "모든 문항에 답해 주세요.");
        Map<String, Integer> points = new HashMap<>(), max = new HashMap<>();
        for (AssessmentQuestion q : bank.questions()) {
            String chosen = answers.get(q.id());
            AssessmentOption picked = q.options().stream().filter(o -> o.id().equals(chosen)).findFirst()
                    .orElseThrow(() -> NavException.bad("incomplete_answers", "모든 문항에 답해 주세요."));
            picked.scores().forEach((t, v) -> points.merge(t, v, Integer::sum));
            for (AssessmentType t : bank.types()) {
                int best = q.options().stream().mapToInt(o -> o.scores().getOrDefault(t.code(), 0)).max().orElse(0);
                max.merge(t.code(), best, Integer::sum);
            }
        }
        List<TypeScore> out = new ArrayList<>();
        for (AssessmentType t : bank.types()) {
            int p = points.getOrDefault(t.code(), 0), m = max.getOrDefault(t.code(), 0);
            out.add(new TypeScore(t.code(), t.label(), t.description(), p, m, m == 0 ? 0 : round3((double) p / m)));
        }
        List<TypeScore> sorted = new ArrayList<>(out);
        sorted.sort(Comparator.comparingDouble(TypeScore::ratio).reversed().thenComparingInt(out::indexOf));
        return sorted;
    }

    // ---- 8.1~8.4 선택과목 추천 ----

    public static final String ALGORITHM_VERSION = "subject-rec-v1";
    public static final Map<String, Double> WEIGHTS = orderedWeights();
    public static final double MIN_SCORE = 0.5;
    public static final long ENGAGEMENT_MIN_SECONDS = 3 * 3600;
    /** 개인 평균 쪽으로 당기는 강도(시간). 순공 시간이 적을수록 개인 평균에 가깝다. */
    static final double SHRINK_HOURS = 3.0;

    private static Map<String, Double> orderedWeights() {
        Map<String, Double> w = new LinkedHashMap<>();
        w.put("career", 0.40);
        w.put("interest", 0.30);
        w.put("achievement", 0.20);
        w.put("engagement", 0.10);
        return java.util.Collections.unmodifiableMap(w);
    }

    public record SelfReport(String subjectCode, Integer interest, String achievementScale, String achievementValue, boolean completed) {
    }

    /** 학습 과목(학습관 과목 이름)별 순공 시간과 몰입 관찰 비율 */
    public record Engagement(long netSeconds, Double rate) {
    }

    public record RecommendInput(int grade, List<String> careers, Map<String, SelfReport> reports, Map<String, Engagement> byStudySubject,
                                 Double baseRate) {
    }

    public record Candidate(String subjectCode, String name, String group, Double score, Double career, String careerLevel,
                            String careerName, Double interest, Double achievement, Double engagement, String engagementNote, int signals,
                            boolean fewSignals, List<String> reasons) {
    }

    public record PathView(String careerCode, String careerName, String name, List<String> subjectCodes, List<String> subjectNames,
                           double score, double availableRatio) {
    }

    public record Excluded(String subjectCode, String name, String reason) {
    }

    public record RecommendResult(String status, String message, List<Candidate> recommendations, List<Candidate> candidates,
                                  List<PathView> paths, List<Excluded> excluded) {
    }

    static final Map<String, Double> LINK_VALUE = Map.of("CORE", 1.0, "RECOMMENDED", 0.6, "RELATED", 0.3);
    static final Map<String, String> LINK_TEXT = Map.of("CORE", "핵심", "RECOMMENDED", "권장", "RELATED", "관련");
    static final Map<String, Double> LEVEL_AE = Map.of("A", 1.0, "B", 0.8, "C", 0.6, "D", 0.4, "E", 0.2);

    public static RecommendResult recommend(SubjectCatalog catalog, RecommendInput in) {
        Map<String, CatalogSubject> byCode = new LinkedHashMap<>();
        catalog.subjects().forEach(s -> byCode.put(s.code(), s));
        Map<String, SelfReport> reports = in.reports() == null ? Map.of() : in.reports();
        List<Career> careers = in.careers().stream().map(c -> catalog.careers().stream().filter(k -> k.code().equals(c)).findFirst().orElse(null))
                .filter(java.util.Objects::nonNull).toList();
        boolean anyInterest = reports.values().stream().anyMatch(r -> r.interest() != null);
        if (careers.isEmpty() && !anyInterest) {
            return new RecommendResult("needs_input", "희망 진로나 과목 흥미를 먼저 입력해 주세요.", List.of(), List.of(), List.of(), List.of());
        }
        List<Candidate> candidates = new ArrayList<>();
        List<Excluded> excluded = new ArrayList<>();
        Map<String, Candidate> scored = new HashMap<>();
        for (CatalogSubject s : catalog.subjects()) {
            SelfReport r = reports.get(s.code());
            if (r != null && r.completed()) {
                excluded.add(new Excluded(s.code(), s.name(), "이미 이수한 과목"));
                continue;
            }
            if (!s.grades().contains(in.grade())) {
                excluded.add(new Excluded(s.code(), s.name(), in.grade() + "학년 개설 과목이 아님"));
                continue;
            }
            List<String> missing = s.prerequisites().stream().filter(p -> reports.get(p) == null || !reports.get(p).completed())
                    .map(p -> byCode.get(p).name()).toList();
            if (!missing.isEmpty()) {
                excluded.add(new Excluded(s.code(), s.name(), "선수 과목 미이수: " + String.join(", ", missing)));
                continue;
            }
            Candidate c = candidate(s, r, careers, in);
            candidates.add(c);
            scored.put(s.code(), c);
        }
        List<Candidate> ranked = new ArrayList<>(candidates);
        ranked.sort(Comparator.comparing((Candidate c) -> c.score() == null ? -1.0 : c.score()).reversed()
                .thenComparingInt(c -> indexOf(catalog, c.subjectCode())));
        List<Candidate> recs = ranked.stream().filter(c -> c.score() != null && c.score() >= MIN_SCORE).limit(3).toList();
        List<PathView> paths = paths(catalog, careers, scored, reports, in.grade());
        String message = recs.isEmpty() ? "기준 점수(0.5) 이상인 과목이 아직 없어요. 흥미·성취를 더 입력하면 달라질 수 있어요." : null;
        return new RecommendResult("ok", message, recs, ranked, paths, excluded);
    }

    private static Candidate candidate(CatalogSubject s, SelfReport r, List<Career> careers, RecommendInput in) {
        Double career = null;
        String level = null, careerName = null;
        if (!careers.isEmpty()) {
            career = 0.0;
            for (Career k : careers) {
                for (Map.Entry<String, List<String>> e : k.links().entrySet()) {
                    double v = LINK_VALUE.get(e.getKey());
                    if (e.getValue().contains(s.code()) && v > career) {
                        career = v;
                        level = e.getKey();
                        careerName = k.name();
                    }
                }
            }
        }
        Double interest = r == null || r.interest() == null ? null : round3((r.interest() - 1) / 4.0);
        Double achievement = r == null ? null : achievement(r);
        String note = null;
        Double engagement = null;
        long net = 0;
        double weighted = 0;
        long rated = 0;
        for (String name : s.studySubjects()) {
            Engagement e = in.byStudySubject() == null ? null : in.byStudySubject().get(name);
            if (e == null) continue;
            net += e.netSeconds();
            if (e.rate() != null) {
                weighted += e.rate() * e.netSeconds();
                rated += e.netSeconds();
            }
        }
        if (net < ENGAGEMENT_MIN_SECONDS) note = "관련 과목 순공 3시간 미만";
        else if (rated == 0 || in.baseRate() == null) note = "몰입 측정 부족";
        else {
            double hours = rated / 3600.0, p = weighted / rated, base = in.baseRate();
            double shrunk = (hours * p + SHRINK_HOURS * base) / (hours + SHRINK_HOURS);
            engagement = round3(Math.max(0, Math.min(1, 0.5 + (shrunk - base))));
        }
        Map<String, Double> present = new LinkedHashMap<>();
        if (career != null) present.put("career", career);
        if (interest != null) present.put("interest", interest);
        if (achievement != null) present.put("achievement", achievement);
        if (engagement != null) present.put("engagement", engagement);
        Double score = null;
        List<String> reasons = new ArrayList<>();
        if (present.size() >= 2 && (career != null || interest != null)) {
            double num = 0, den = 0;
            for (Map.Entry<String, Double> e : present.entrySet()) {
                num += WEIGHTS.get(e.getKey()) * e.getValue();
                den += WEIGHTS.get(e.getKey());
            }
            score = round3(num / den);
            List<Map.Entry<String, Double>> contrib = new ArrayList<>(present.entrySet());
            contrib.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) -> WEIGHTS.get(e.getKey()) * e.getValue()).reversed());
            for (Map.Entry<String, Double> e : contrib) {
                if (reasons.size() == 2 || e.getValue() <= 0) break;
                switch (e.getKey()) {
                    case "career" -> reasons.add("희망 진로(" + careerName + ") " + LINK_TEXT.get(level) + " 과목");
                    case "interest" -> reasons.add("흥미 " + r.interest() + "/5");
                    case "achievement" -> reasons.add("SCORE_100".equals(r.achievementScale()) ? "성취 " + r.achievementValue() + "점" : "성취도 " + r.achievementValue());
                    default -> reasons.add("관련 과목 몰입(AI 추정·보조) 평소 대비 " + signed(engagement - 0.5));
                }
            }
        } else {
            note = note == null ? "근거 부족" : note;
        }
        return new Candidate(s.code(), s.name(), s.group(), score, career, level, careerName, interest, achievement, engagement, note,
                present.size(), present.size() == 2, reasons);
    }

    static Double achievement(SelfReport r) {
        if (r.achievementScale() == null || r.achievementValue() == null) return null;
        if ("LEVEL_AE".equals(r.achievementScale())) return LEVEL_AE.get(r.achievementValue());
        try {
            int v = Integer.parseInt(r.achievementValue());
            return v < 0 || v > 100 ? null : round3(v / 100.0);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static List<PathView> paths(SubjectCatalog catalog, List<Career> careers, Map<String, Candidate> scored,
                                        Map<String, SelfReport> reports, int grade) {
        List<PathView> out = new ArrayList<>();
        for (Career k : careers) {
            for (CareerPath p : k.paths()) {
                int available = 0;
                double sum = 0;
                int n = 0;
                for (String code : p.subjects()) {
                    SelfReport r = reports.get(code);
                    if (r != null && r.completed()) {
                        available++;
                        continue;
                    }
                    Candidate c = scored.get(code);
                    if (c == null) continue;
                    available++;
                    if (c.score() != null) {
                        sum += c.score();
                        n++;
                    }
                }
                double ratio = round3((double) available / p.subjects().size());
                if (ratio < 0.5 || n == 0) continue;
                List<String> names = p.subjects().stream().map(code -> catalog.subjects().stream().filter(s -> s.code().equals(code))
                        .findFirst().map(CatalogSubject::name).orElse(code)).toList();
                out.add(new PathView(k.code(), k.name(), p.name(), p.subjects(), names, round3(sum / n * ratio), ratio));
            }
        }
        out.sort(Comparator.comparingDouble(PathView::score).reversed());
        return out.size() > 3 ? List.copyOf(out.subList(0, 3)) : out;
    }

    private static int indexOf(SubjectCatalog c, String code) {
        for (int i = 0; i < c.subjects().size(); i++) if (c.subjects().get(i).code().equals(code)) return i;
        return Integer.MAX_VALUE;
    }

    private static String signed(double v) {
        long pts = Math.round(v * 100);
        return (pts >= 0 ? "+" : "") + pts + "%p";
    }

    static double round3(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
