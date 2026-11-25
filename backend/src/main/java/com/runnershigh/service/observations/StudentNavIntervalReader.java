package com.runnershigh.service.observations;

import com.runnershigh.service.intervals.StudyIntervalWire;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 학생 학습 내비게이션(SPEC-018-WI-04)이 팀 15분 구간의 최신 revision 을 읽는 어댑터.
 * 팀 저장 형식(압축·해시 검증)은 {@link StudyIntervalPayload}·{@link StudyIntervalWire} 를 그대로 쓴다.
 * 권한 확인은 호출하는 쪽(학생 본인·담당 교사)이 먼저 한다. 이 클래스는 읽기만 하며 팀 테이블을 바꾸지 않는다.
 */
@Component
public final class StudentNavIntervalReader {

    /** 한 학생·하루에 읽는 구간 수 상한(15분 × 96 = 하루, 여유 포함) */
    static final int MAX_INTERVALS = 400;

    /** 구간 하나: 팀 학습 세션 ID 와 검증된 batch 본문(scope·policy·runs·summary …) */
    public record Batch(String sessionId, Map<String, Object> body) {
    }

    public static final class IncompleteHistory extends RuntimeException {
        public IncompleteHistory() { super("student_nav_history_incomplete"); }
    }

    private final JdbcTemplate jdbc;

    public StudentNavIntervalReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean overlaps(String facilityId, String studentId, String serviceDate, long from, long to) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM rhv_study_interval_root r
                    WHERE r.facility_id=? AND r.student_id=? AND r.service_date=? AND r.latest_revision>0
                        AND r.window_end_ms>? AND r.window_start_ms<?)
                """, Boolean.class, facilityId, studentId, serviceDate, from, to));
    }

    /** An older retention build may already have removed part of a day before the archive existed. */
    public boolean incomplete(String facilityId, String studentId, String serviceDate) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM rhv_study_interval_student_day d
                    WHERE d.facility_id=? AND d.student_id=? AND d.service_date=? AND d.interval_count> (
                        SELECT COUNT(*) FROM rhv_study_interval_root r
                            JOIN rhv_study_interval_revision v ON v.interval_id=r.interval_id AND v.interval_revision=r.latest_revision
                            WHERE r.facility_id=d.facility_id AND r.student_id=d.student_id AND r.service_date=d.service_date))
                """, Boolean.class, facilityId, studentId, serviceDate));
    }

    private static final String LATEST = """
            SELECT root.session_id, r.canonical_bytes, r.content_hash, r.packed_payload
            FROM rhv_study_interval_root root JOIN rhv_study_interval_revision r
                ON r.interval_id=root.interval_id AND r.interval_revision=root.latest_revision
            WHERE root.facility_id=? AND root.student_id=? AND root.service_date=? AND root.latest_revision>0
            ORDER BY root.window_start_ms, root.interval_id
            """;

    /** 서울 학습일의 요청용 최신 revision. 형식이 맞지 않는 행은 관찰 없음으로 둔다. */
    public List<Batch> latest(String facilityId, String studentId, String serviceDate) {
        List<Batch> out = new ArrayList<>();
        jdbc.query(LATEST + " LIMIT ?", rs -> {
            var batch = decode(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getBytes(4));
            if (batch != null) out.add(batch);
        }, facilityId, studentId, serviceDate, MAX_INTERVALS);
        return out;
    }

    /** The archive must visit all latest revisions. Connector/J streams one bounded payload at a time. */
    public void eachLatest(String facilityId, String studentId, String serviceDate, Consumer<Batch> accept) {
        jdbc.query(connection -> {
            var stmt = connection.prepareStatement(LATEST);
            stmt.setFetchSize(Integer.MIN_VALUE);
            stmt.setString(1, facilityId);
            stmt.setString(2, studentId);
            stmt.setString(3, serviceDate);
            return stmt;
        }, rs -> {
            var batch = decode(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getBytes(4));
            if (batch == null) throw new IncompleteHistory();
            accept.accept(batch);
        });
    }

    private static Batch decode(String sessionId, int canonicalBytes, String hash, byte[] packed) {
        try {
            return new Batch(sessionId, StudyIntervalWire.batch(
                    StudyIntervalPayload.unpack(packed, canonicalBytes, StudyIntervalWire.MAX_BYTES, hash)));
        } catch (RuntimeException invalid) {
            return null;
        }
    }
}
