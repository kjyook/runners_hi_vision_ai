package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.GuidanceRules.SelfReport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 진단 결과·흥미·성취·진로·추천 이력(V24). 학생 본인 행만 읽고 쓴다. */
@Repository
public class GuidanceRepository {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };
    private static final TypeReference<List<Map<String, Object>>> LIST = new TypeReference<>() {
    };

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
        jdbc.update("INSERT INTO rhv_nav_assessment_result VALUES (?,?,?,?,?,?,?)", id, f, s, version, json(answers), json(scores), NavRepository.ts(at));
    }

    public List<StoredResult> results(String f, String s, int limit) {
        return jdbc.query("SELECT result_id, assessment_version, answers_json, scores_json, submitted_at FROM rhv_nav_assessment_result"
                        + " WHERE facility_id=? AND student_id=? ORDER BY submitted_at DESC, result_id DESC LIMIT ?",
                (r, n) -> new StoredResult(r.getString(1), r.getString(2), JSON.readValue(r.getString(3), MAP), JSON.readValue(r.getString(4), LIST),
                        r.getTimestamp(5).toInstant()), f, s, limit);
    }

    public Optional<StoredResult> result(String f, String s, String id) {
        return jdbc.query("SELECT result_id, assessment_version, answers_json, scores_json, submitted_at FROM rhv_nav_assessment_result"
                        + " WHERE facility_id=? AND student_id=? AND result_id=?",
                (r, n) -> new StoredResult(r.getString(1), r.getString(2), JSON.readValue(r.getString(3), MAP), JSON.readValue(r.getString(4), LIST),
                        r.getTimestamp(5).toInstant()), f, s, id).stream().findFirst();
    }

    public List<SelfReport> selfReports(String f, String s) {
        return jdbc.query("SELECT subject_code, interest_rating, achievement_scale, achievement_value, completed FROM rhv_nav_subject_self_report"
                        + " WHERE facility_id=? AND student_id=? ORDER BY subject_code",
                (r, n) -> new SelfReport(r.getString(1), (Integer) r.getObject(2, Integer.class), r.getString(3), r.getString(4), r.getBoolean(5)), f, s);
    }

    /** 자기보고를 통째로 바꾼다(빈 항목은 지운다). 행 삭제만 하고 테이블 구조는 그대로다. */
    public void replaceSelfReports(String f, String s, String catalogVersion, List<SelfReport> items, Instant at) {
        jdbc.update("DELETE FROM rhv_nav_subject_self_report WHERE facility_id=? AND student_id=?", f, s);
        for (SelfReport r : items) {
            jdbc.update("INSERT INTO rhv_nav_subject_self_report VALUES (?,?,?,?,?,?,?,?,?)", f, s, r.subjectCode(), catalogVersion, r.interest(),
                    r.achievementScale(), r.achievementValue(), r.completed(), NavRepository.ts(at));
        }
    }

    public List<String> careers(String f, String s) {
        return jdbc.queryForList("SELECT career_code FROM rhv_nav_career_choice WHERE facility_id=? AND student_id=? ORDER BY priority",
                String.class, f, s);
    }

    public void replaceCareers(String f, String s, String catalogVersion, List<String> codes, Instant at) {
        jdbc.update("DELETE FROM rhv_nav_career_choice WHERE facility_id=? AND student_id=?", f, s);
        for (int i = 0; i < codes.size(); i++) {
            jdbc.update("INSERT INTO rhv_nav_career_choice VALUES (?,?,?,?,?,?)", f, s, i + 1, codes.get(i), catalogVersion, NavRepository.ts(at));
        }
    }

    public void saveRecommendation(String f, String s, String id, Instant at, String algorithm, String catalogVersion, Object weights,
                                   Object input, Object result) {
        jdbc.update("INSERT INTO rhv_nav_subject_recommendation VALUES (?,?,?,?,?,?,?,?,?)", id, f, s, NavRepository.ts(at), algorithm,
                catalogVersion, json(weights), json(input), json(result));
    }

    public Optional<StoredRecommendation> recommendation(String f, String s, String id) {
        return jdbc.query("SELECT recommendation_id, generated_at, algorithm_version, catalog_version, weights_json, input_json, result_json"
                        + " FROM rhv_nav_subject_recommendation WHERE facility_id=? AND student_id=? AND recommendation_id=?",
                (r, n) -> new StoredRecommendation(r.getString(1), r.getTimestamp(2).toInstant(), r.getString(3), r.getString(4),
                        JSON.readValue(r.getString(5), MAP), JSON.readValue(r.getString(6), MAP), JSON.readValue(r.getString(7), MAP)), f, s, id)
                .stream().findFirst();
    }

    public Optional<StoredRecommendation> latestRecommendation(String f, String s) {
        return jdbc.query("SELECT recommendation_id, generated_at, algorithm_version, catalog_version, weights_json, input_json, result_json"
                        + " FROM rhv_nav_subject_recommendation WHERE facility_id=? AND student_id=? ORDER BY generated_at DESC, recommendation_id DESC LIMIT 1",
                (r, n) -> new StoredRecommendation(r.getString(1), r.getTimestamp(2).toInstant(), r.getString(3), r.getString(4),
                        JSON.readValue(r.getString(5), MAP), JSON.readValue(r.getString(6), MAP), JSON.readValue(r.getString(7), MAP)), f, s)
                .stream().findFirst();
    }
}
