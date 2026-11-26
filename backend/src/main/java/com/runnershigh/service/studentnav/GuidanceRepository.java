package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.GuidanceRules.SelfReport;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 학생 본인의 진단·추천 이력과 입력 설정. */
@Repository
public class GuidanceRepository {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };
    private static final TypeReference<List<Map<String, Object>>> LIST = new TypeReference<>() {
    };

    private record SavedSelfReport(String subjectCode, String catalogVersion, Integer interest, String achievementScale,
                                   String achievementValue, boolean completed, long updatedAtMs) {
        SelfReport view() {
            return new SelfReport(subjectCode, interest, achievementScale, achievementValue, completed);
        }
    }

    private record SavedCareer(int priority, String code, String catalogVersion, long updatedAtMs) {}

    private static final TypeReference<List<SavedSelfReport>> SELF_REPORTS = new TypeReference<>() {};
    private static final TypeReference<List<SavedCareer>> CAREERS = new TypeReference<>() {};

    public record StoredResult(String resultId, String version, Map<String, Object> answers, List<Map<String, Object>> scores, Instant submittedAt) {
    }

    public record StoredRecommendation(String recommendationId, Instant generatedAt, String algorithmVersion, String catalogVersion,
                                       Map<String, Object> weights, Map<String, Object> input, Map<String, Object> result) {
    }

    private final JdbcTemplate jdbc;

    public GuidanceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static String json(Object v) {
        return JSON.writeValueAsString(v);
    }

    public void saveResult(String f, String s, String id, String version, Object answers, Object scores, Instant at) {
        jdbc.update("""
                INSERT INTO rhv_nav_guidance_history
                    (kind, history_id, facility_id, student_id, recorded_at, rules_version, input_json, result_json)
                VALUES ('ASSESSMENT',?,?,?,?,?,?,?)
                """, id, f, s, NavRepository.ts(at), version, json(answers), json(scores));
    }

    private static final String ASSESSMENT = """
            SELECT history_id, rules_version, input_json, result_json, recorded_at FROM rhv_nav_guidance_history
            WHERE facility_id=? AND student_id=? AND kind='ASSESSMENT'
            """;

    private StoredResult assessment(ResultSet r, int row) throws SQLException {
        return new StoredResult(r.getString(1), r.getString(2), JSON.readValue(r.getString(3), MAP),
                JSON.readValue(r.getString(4), LIST), NavRepository.time(r, "recorded_at"));
    }

    public List<StoredResult> results(String f, String s, int limit) {
        return jdbc.query(ASSESSMENT + " ORDER BY recorded_at DESC, history_id DESC LIMIT ?", this::assessment, f, s, limit);
    }

    public Optional<StoredResult> result(String f, String s, String id) {
        return jdbc.query(ASSESSMENT + " AND history_id=?", this::assessment, f, s, id).stream().findFirst();
    }

    public List<SelfReport> selfReports(String f, String s) {
        return jdbc.query("""
                SELECT self_reports FROM rhv_nav_preferences WHERE facility_id=? AND student_id=? AND self_reports IS NOT NULL
                """, (r, n) -> JSON.readValue(r.getString(1), SELF_REPORTS), f, s).stream().flatMap(List::stream)
                .sorted(Comparator.comparing(SavedSelfReport::subjectCode)).map(SavedSelfReport::view).toList();
    }

    public void replaceSelfReports(String f, String s, String catalogVersion, List<SelfReport> items, Instant at) {
        var saved = items.stream().map(r -> new SavedSelfReport(r.subjectCode(), catalogVersion, r.interest(),
                r.achievementScale(), r.achievementValue(), r.completed(), at.toEpochMilli())).toList();
        jdbc.update("""
                INSERT INTO rhv_nav_preferences (facility_id, student_id, self_reports)
                VALUES (?,?,?) ON DUPLICATE KEY UPDATE self_reports=VALUES(self_reports)
                """, f, s, json(saved));
    }

    public List<String> careers(String f, String s) {
        return jdbc.query("""
                SELECT careers FROM rhv_nav_preferences WHERE facility_id=? AND student_id=? AND careers IS NOT NULL
                """, (r, n) -> JSON.readValue(r.getString(1), CAREERS), f, s).stream().flatMap(List::stream)
                .sorted(Comparator.comparingInt(SavedCareer::priority)).map(SavedCareer::code).toList();
    }

    public void replaceCareers(String f, String s, String catalogVersion, List<String> codes, Instant at) {
        List<SavedCareer> saved = new ArrayList<>();
        for (int i = 0; i < codes.size(); i++) saved.add(new SavedCareer(i + 1, codes.get(i), catalogVersion, at.toEpochMilli()));
        jdbc.update("""
                INSERT INTO rhv_nav_preferences (facility_id, student_id, careers)
                VALUES (?,?,?) ON DUPLICATE KEY UPDATE careers=VALUES(careers)
                """, f, s, json(saved));
    }

    public void saveRecommendation(String f, String s, String id, Instant at, String algorithm, String catalogVersion, Object weights,
                                   Object input, Object result) {
        jdbc.update("""
                INSERT INTO rhv_nav_guidance_history
                    (kind, history_id, facility_id, student_id, recorded_at, rules_version, catalog_version, weights_json, input_json, result_json)
                VALUES ('RECOMMENDATION',?,?,?,?,?,?,?,?,?)
                """, id, f, s, NavRepository.ts(at), algorithm, catalogVersion, json(weights), json(input), json(result));
    }

    private static final String RECOMMENDATION = """
            SELECT history_id, recorded_at, rules_version, catalog_version, weights_json, input_json, result_json
            FROM rhv_nav_guidance_history WHERE facility_id=? AND student_id=? AND kind='RECOMMENDATION'
            """;

    private StoredRecommendation recommendationRow(ResultSet r, int row) throws SQLException {
        return new StoredRecommendation(r.getString(1), NavRepository.time(r, "recorded_at"), r.getString(3), r.getString(4),
                JSON.readValue(r.getString(5), MAP), JSON.readValue(r.getString(6), MAP), JSON.readValue(r.getString(7), MAP));
    }

    public Optional<StoredRecommendation> recommendation(String f, String s, String id) {
        return jdbc.query(RECOMMENDATION + " AND history_id=?", this::recommendationRow, f, s, id).stream().findFirst();
    }

    public Optional<StoredRecommendation> latestRecommendation(String f, String s) {
        return jdbc.query(RECOMMENDATION + " ORDER BY recorded_at DESC, history_id DESC LIMIT 1",
                this::recommendationRow, f, s).stream().findFirst();
    }
}
