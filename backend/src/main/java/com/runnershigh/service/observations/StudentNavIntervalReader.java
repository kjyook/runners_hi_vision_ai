package com.runnershigh.service.observations;

import com.runnershigh.service.intervals.StudyIntervalWire;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

    private final JdbcTemplate jdbc;

    public StudentNavIntervalReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 서울 학습일(serviceDate) 하루의 최신 revision. 형식이 맞지 않는 행은 건너뛴다(보고 한계로 처리). */
    public List<Batch> latest(String facilityId, String studentId, String serviceDate) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT root.session_id, r.canonical_bytes, r.content_hash, r.packed_payload FROM rhv_study_interval_root root"
                        + " JOIN rhv_study_interval_revision r ON r.interval_id=root.interval_id AND r.interval_revision=root.latest_revision"
                        + " WHERE root.facility_id=? AND root.student_id=? AND root.service_date=? AND root.latest_revision>0"
                        + " ORDER BY root.window_start_ms, root.interval_id LIMIT ?",
                facilityId, studentId, serviceDate, MAX_INTERVALS);
        List<Batch> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            try {
                int declared = ((Number) row.get("canonical_bytes")).intValue();
                Map<String, Object> body = StudyIntervalWire.batch(StudyIntervalPayload.unpack((byte[]) row.get("packed_payload"),
                        declared, StudyIntervalWire.MAX_BYTES, (String) row.get("content_hash")));
                out.add(new Batch((String) row.get("session_id"), body));
            } catch (RuntimeException invalid) {
                // 손상·형식 불일치 행은 관찰 없음으로 둔다(0 으로 만들지 않음).
            }
        }
        return out;
    }
}
