package com.runnershigh.service.studentnav;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 학습 성향 진단 문항·채점표와 선택과목 카탈로그·진로 연계표(SPEC-017 WI-09·10, SPEC-018-WI-07).
 * 버전이 붙은 자료 파일(resources/student-nav/*.json)에서 읽는다. 실제 자료가 오면 파일만 바꾼다.
 * 지금 파일은 "예시(검증 전)" 자료이며 화면에 그렇게 표시한다. 시작할 때 형식·참조를 검사하고 틀리면 서버를 띄우지 않는다.
 */
@Component
public class GuidanceCatalog {

    public record AssessmentType(String code, String label, String description) {
    }

    public record AssessmentOption(String id, String text, Map<String, Integer> scores) {
    }

    public record AssessmentQuestion(String id, String text, List<AssessmentOption> options) {
    }

    public record AssessmentBank(String version, String title, boolean example, String notice, List<AssessmentType> types,
                                 List<AssessmentQuestion> questions) {
    }

    public record CatalogSubject(String code, String name, String group, List<Integer> grades, List<String> prerequisites,
                                 List<String> studySubjects, String description) {
    }

    public record CareerPath(String name, List<String> subjects) {
    }

    public record Career(String code, String name, Map<String, List<String>> links, List<CareerPath> paths) {
    }

    public record SubjectCatalog(String version, boolean example, String curriculum, String notice, List<CatalogSubject> subjects,
                                 List<Career> careers) {
    }

    static final String ASSESSMENT_FILE = "/student-nav/assessment-example-v1.json";
    static final String CATALOG_FILE = "/student-nav/subject-catalog-example-v1.json";
    static final Set<String> LINK_LEVELS = Set.of("CORE", "RECOMMENDED", "RELATED");

    private final AssessmentBank assessment;
    private final SubjectCatalog catalog;

    public GuidanceCatalog() {
        this(read(ASSESSMENT_FILE, AssessmentBank.class), read(CATALOG_FILE, SubjectCatalog.class));
    }

    GuidanceCatalog(AssessmentBank assessment, SubjectCatalog catalog) {
        this.assessment = validate(assessment);
        this.catalog = validate(catalog);
    }

    public AssessmentBank assessment() {
        return assessment;
    }

    public SubjectCatalog catalog() {
        return catalog;
    }

    private static <T> T read(String path, Class<T> type) {
        try (InputStream in = GuidanceCatalog.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("자료 파일 없음: " + path);
            return JsonMapper.builder().build().readValue(in, type);
        } catch (IOException e) {
            throw new IllegalStateException("자료 파일을 읽지 못함: " + path, e);
        }
    }

    static AssessmentBank validate(AssessmentBank b) {
        require(b != null && text(b.version()) && NavInput.ID.matcher(b.version()).matches() && text(b.title()), "진단 버전·제목");
        require(b.types() != null && b.types().size() >= 3, "진단 유형은 3개 이상");
        Set<String> types = new HashSet<>();
        for (AssessmentType t : b.types()) require(text(t.code()) && text(t.label()) && types.add(t.code()), "진단 유형 " + t.code());
        require(b.questions() != null && !b.questions().isEmpty(), "진단 문항");
        Set<String> qids = new HashSet<>();
        for (AssessmentQuestion q : b.questions()) {
            require(text(q.id()) && text(q.text()) && qids.add(q.id()), "문항 " + q.id());
            require(q.options() != null && q.options().size() >= 2, "문항 보기 " + q.id());
            Set<String> oids = new HashSet<>();
            for (AssessmentOption o : q.options()) {
                require(text(o.id()) && text(o.text()) && oids.add(o.id()) && o.scores() != null, "보기 " + q.id() + "/" + o.id());
                o.scores().forEach((k, v) -> require(types.contains(k) && v != null && v >= 0, "보기 점수 " + q.id() + "/" + o.id()));
            }
        }
        for (String t : types) {
            require(b.questions().stream().anyMatch(q -> q.options().stream().anyMatch(o -> o.scores().getOrDefault(t, 0) > 0)),
                    "점수를 받을 수 없는 유형 " + t);
        }
        return b;
    }

    static SubjectCatalog validate(SubjectCatalog c) {
        require(c != null && text(c.version()) && NavInput.ID.matcher(c.version()).matches(), "카탈로그 버전");
        require(c.subjects() != null && !c.subjects().isEmpty() && c.careers() != null && !c.careers().isEmpty(), "카탈로그 과목·진로");
        Set<String> codes = new HashSet<>();
        for (CatalogSubject s : c.subjects()) {
            require(text(s.code()) && NavInput.ID.matcher(s.code()).matches() && text(s.name()) && codes.add(s.code()), "과목 " + s.code());
            require(s.grades() != null && !s.grades().isEmpty() && s.grades().stream().allMatch(g -> g != null && g >= 1 && g <= 3), "과목 학년 " + s.code());
            require(s.prerequisites() != null && s.studySubjects() != null, "과목 선수·관련 과목 " + s.code());
        }
        for (CatalogSubject s : c.subjects()) for (String p : s.prerequisites()) require(codes.contains(p) && !p.equals(s.code()), "선수 과목 " + s.code());
        Set<String> careers = new HashSet<>();
        for (Career k : c.careers()) {
            require(text(k.code()) && NavInput.ID.matcher(k.code()).matches() && text(k.name()) && careers.add(k.code()), "진로 " + k.code());
            require(k.links() != null && LINK_LEVELS.containsAll(k.links().keySet()), "진로 연계 수준 " + k.code());
            Set<String> linked = new HashSet<>();
            k.links().values().forEach(v -> v.forEach(x -> require(codes.contains(x) && linked.add(x), "진로 연계 과목 " + k.code() + "/" + x)));
            require(k.paths() != null, "진로 경로 " + k.code());
            for (CareerPath p : k.paths()) require(text(p.name()) && p.subjects() != null && p.subjects().size() >= 2
                    && codes.containsAll(p.subjects()), "진로 경로 " + k.code() + "/" + p.name());
        }
        return c;
    }

    private static boolean text(String s) {
        return s != null && !s.isBlank();
    }

    private static void require(boolean ok, String what) {
        if (!ok) throw new IllegalStateException("진단·과목 자료 형식 오류: " + what);
    }
}
