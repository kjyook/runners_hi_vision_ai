package com.runnershigh.service.supervision;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.supervision.engine.Behavior;
import com.runnershigh.service.supervision.engine.MonitoringSnapshot;
import com.runnershigh.service.supervision.engine.Observation;
import com.runnershigh.service.supervision.engine.StudyFactors;
import com.runnershigh.service.supervision.metrics.FocusMetrics;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** rhv_supervision_* 테이블과 팀 rhv_study_session·rhv_student 읽기. 모든 시각은 UTC. */
@Repository
public class SupervisionRepository {

    private static final Calendar UTC = Calendar.getInstance(TimeZone.getTimeZone("UTC"));

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public SupervisionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    // ------------------------------------------------------------------ 팀 학습 세션(읽기 전용)

    /** 팀 학습 세션의 현재 상태. state 는 active·paused·ended, 세션이 없으면 empty. */
    public record StudySession(String sessionId, String deviceId, String state, Instant changedAt) {
        public StudySession(String sessionId, String deviceId, String state) {
            this(sessionId, deviceId, state, null);
        }
    }

    public Optional<StudySession> studySession(String facilityId, String studentId) {
        return studySession(facilityId, studentId, false);
    }

    Optional<StudySession> lockStudySession(String facilityId, String studentId) {
        return studySession(facilityId, studentId, true);
    }

    private Optional<StudySession> studySession(String facilityId, String studentId, boolean lock) {
        return jdbc.query("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.sessionId')) sid,
                       JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.deviceId')) did,
                       JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.state')) st,
                       JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.updatedAt')) changed_at
                FROM rhv_study_session WHERE current_facility_id=? AND current_student_id=?
                """ + (lock ? " FOR SHARE" : ""),
                (r, n) -> {
                    String id = r.getString("sid");
                    String changed = r.getString("changed_at");
                    return id == null || "null".equals(id) ? null
                            : new StudySession(id, r.getString("did"), r.getString("st"),
                                changed == null || "null".equals(changed) ? null : Instant.parse(changed));
                }, facilityId, studentId).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    /** 여러 학생의 현재 팀 학습 세션을 학생별로 읽는다. */
    public Map<String, StudySession> studySessions(String facilityId, Collection<String> studentIds) {
        Map<String, StudySession> result = new HashMap<>();
        if (studentIds.isEmpty()) return result;
        named.query("SELECT student_id, session_id, JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.deviceId')) did,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.state')) st FROM rhv_study_session"
                        + " WHERE current_facility_id=:f AND current_student_id IN (:ids)",
                new MapSqlParameterSource("f", facilityId).addValue("ids", studentIds),
                (ResultSet r) -> {
                    String state = r.getString("st");
                    if (state != null && !"null".equals(state)) {
                        result.put(r.getString("student_id"), new StudySession(r.getString("session_id"), r.getString("did"), state));
                    }
                });
        return result;
    }

    public record StudentName(String studentId, String displayName, String status) {
    }

    public List<StudentName> students(String facilityId, Collection<String> studentIds) {
        if (studentIds.isEmpty()) return List.of();
        return named.query("SELECT student_id, display_name, status FROM rhv_student WHERE facility_id=:f AND student_id IN (:ids)"
                        + " ORDER BY display_name, student_id",
                new MapSqlParameterSource("f", facilityId).addValue("ids", studentIds),
                (r, n) -> new StudentName(r.getString(1), r.getString(2), r.getString(3)));
    }

    public List<String> facilityStudentIds(String facilityId) {
        return jdbc.queryForList("SELECT student_id FROM rhv_student WHERE facility_id=? ORDER BY student_id", String.class, facilityId);
    }

    public boolean activeTeacher(String facilityId, String accountId, Instant now) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM rhv_access_grant WHERE grant_kind='membership' AND facility_id=? AND account_id=? AND role='teacher'"
                + " AND valid_from<=? AND (valid_until IS NULL OR valid_until>?)", Integer.class,
                facilityId, accountId, ts(now), ts(now));
        return n != null && n > 0;
    }

    // ------------------------------------------------------------------ 최신 상태

    public record LiveRow(String facilityId, String studentId, String sessionId, MonitoringSnapshot snapshot,
                          String lastReportId, Instant lastCapturedAt, Instant lastReceivedAt, StudyFactors factors,
                          FrameState frameState, String openAlertId, long revision, Instant updatedAt) {
    }

    /** 없으면 초기 행을 만든 뒤 행 잠금으로 읽는다(같은 학생 처리를 직렬화). */
    public LiveRow lockLive(String facilityId, String studentId, String sessionId, Instant now) {
        jdbc.update("INSERT IGNORE INTO rhv_supervision_live_state (facility_id, student_id, session_id, status, snapshot_json,"
                        + " revision, updated_at) VALUES (?,?,?,'FOCUSED',?,1,?)",
                facilityId, studentId, sessionId, SnapshotCodec.encode(MonitoringSnapshot.initial()), ts(now));
        return jdbc.query("SELECT * FROM rhv_supervision_live_state WHERE facility_id=? AND student_id=? FOR UPDATE",
                this::liveRow, facilityId, studentId).get(0);
    }

    public Optional<LiveRow> lockLiveIfPresent(String facilityId, String studentId) {
        return jdbc.query("SELECT * FROM rhv_supervision_live_state WHERE facility_id=? AND student_id=? FOR UPDATE",
                this::liveRow, facilityId, studentId).stream().findFirst();
    }

    public List<LiveRow> liveRows(String facilityId, Collection<String> studentIds) {
        if (studentIds.isEmpty()) return List.of();
        return named.query("SELECT * FROM rhv_supervision_live_state WHERE facility_id=:f AND student_id IN (:ids)",
                new MapSqlParameterSource("f", facilityId).addValue("ids", studentIds), this::liveRow);
    }

    public void saveLive(LiveRow row, Instant now) {
        StudyFactors f = row.factors();
        jdbc.update("UPDATE rhv_supervision_live_state SET session_id=?, status=?, reason=?, last_report_id=?, last_captured_at=?,"
                        + " last_received_at=?, person_visible=?, phone_interaction=?, head_down=?, reading_or_writing=?,"
                        + " desk_resting=?, frame_state=?, open_alert_id=?, snapshot_json=?, revision=revision+1, updated_at=?"
                        + " WHERE facility_id=? AND student_id=?",
                row.sessionId(), row.snapshot().status().name(), row.snapshot().reason() == null ? null : row.snapshot().reason().name(),
                row.lastReportId(), ts(row.lastCapturedAt()), ts(row.lastReceivedAt()),
                wire(f == null ? null : f.personVisible()), wire(f == null ? null : f.phoneInteraction()),
                wire(f == null ? null : f.headDown()), wire(f == null ? null : f.readingOrWriting()),
                wire(f == null ? null : f.deskResting()), row.frameState() == null ? null : row.frameState().name(),
                row.openAlertId(), SnapshotCodec.encode(row.snapshot()), ts(now), row.facilityId(), row.studentId());
    }

    /** 연결 끊김 후보: 최근 수신이 cutoff 이전이고 아직 확인 필요가 아닌 학생 */
    public List<String[]> staleCandidates(Instant cutoff, int limit) {
        return jdbc.query("SELECT facility_id, student_id FROM rhv_supervision_live_state WHERE last_received_at < ?"
                        + " AND status <> 'CHECK_REQUIRED' ORDER BY last_received_at LIMIT ?",
                (r, n) -> new String[] {r.getString(1), r.getString(2)}, ts(cutoff), limit);
    }

    private LiveRow liveRow(ResultSet r, int n) throws SQLException {
        String frame = r.getString("frame_state");
        return new LiveRow(r.getString("facility_id"), r.getString("student_id"), r.getString("session_id"),
                SnapshotCodec.decode(r.getString("snapshot_json")), r.getString("last_report_id"),
                time(r, "last_captured_at"), time(r, "last_received_at"), factors(r),
                frame == null ? null : FrameState.valueOf(frame), r.getString("open_alert_id"), r.getLong("revision"),
                time(r, "updated_at"));
    }

    // ------------------------------------------------------------------ 1분 보고 기록

    public record Sample(String reportId, String sessionId, Instant capturedAt, Instant receivedAt, boolean analysisOk,
                         StudyFactors factors, FrameState frameState, String evidenceRef, String outcome) {
        public Frame scoringFrame() {
            return new Frame(capturedAt, FocusMetrics.scoringState(frameState, analysisOk ? factors : null));
        }
    }

    record DeliveryKey(String facilityId, String studentId, String reportId) {}

    record Admission(String hash, String accountId, long authVersion, Instant issuedAt, String deviceId, Sample sample) {
        boolean pending() {
            return "queued".equals(sample.outcome());
        }

        LiveReport report(DeliveryKey key) {
            return new LiveReport(key.facilityId(), key.studentId(), sample.sessionId(), deviceId, sample.reportId(),
                    sample.capturedAt(), sample.analysisOk(), sample.factors(), sample.evidenceRef());
        }
    }

    String sampleOutcome(DeliveryKey key) {
        // V22 already has outcome; installations without V47 can still write direct samples.
        return jdbc.query("SELECT outcome FROM rhv_supervision_status_sample WHERE facility_id=? AND student_id=? AND report_id=?",
                (r, n) -> r.getString(1), key.facilityId(), key.studentId(), key.reportId()).stream().findFirst().orElse(null);
    }

    public void insertSample(String facilityId, String studentId, Sample s) {
        jdbc.update("INSERT INTO rhv_supervision_status_sample (facility_id, student_id, report_id, session_id, captured_at,"
                        + " received_at, analysis_status, person_visible, phone_interaction, head_down, reading_or_writing,"
                        + " desk_resting, frame_state, evidence_ref, outcome) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                sampleValues(facilityId, studentId, s).toArray());
    }

    record Pending(long fresh, long expired, Instant oldest) {}

    Pending pending(Instant cutoff) {
        var bound = Timestamp.from(cutoff);
        return jdbc.queryForObject("""
                SELECT COUNT(CASE WHEN received_at>=? THEN 1 END) AS fresh,
                       COUNT(CASE WHEN received_at<? THEN 1 END) AS expired,
                       MIN(CASE WHEN received_at>=? THEN received_at END) AS oldest
                FROM rhv_supervision_status_sample WHERE outcome='queued'
                """, (rs, row) -> new Pending(rs.getLong("fresh"), rs.getLong("expired"), time(rs, "oldest")),
                bound, bound, bound);
    }

    Admission reserve(DeliveryKey key, Sample pending, String hash, String deviceId, AccountPrincipal actor) {
        var bindings = new ArrayList<>(sampleValues(key.facilityId(), key.studentId(), pending));
        bindings.addAll(List.of(hash, deviceId, actor.accountId(), actor.authVersion(), ts(actor.issuedAt())));
        jdbc.update("""
                INSERT INTO rhv_supervision_status_sample
                    (facility_id, student_id, report_id, session_id, captured_at, received_at, analysis_status,
                     person_visible, phone_interaction, head_down, reading_or_writing, desk_resting, frame_state,
                     evidence_ref, outcome, delivery_hash, delivery_device_id, delivery_account_id,
                     delivery_auth_version, delivery_issued_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE report_id=rhv_supervision_status_sample.report_id
                """, bindings.toArray());
        return admission(key, false).orElseThrow();
    }

    Optional<Admission> admission(DeliveryKey key, boolean lock) {
        return jdbc.query("SELECT * FROM rhv_supervision_status_sample WHERE facility_id=? AND student_id=? AND report_id=?"
                        + (lock ? " FOR UPDATE" : ""),
                (r, n) -> new Admission(r.getString("delivery_hash"), r.getString("delivery_account_id"),
                        r.getLong("delivery_auth_version"), time(r, "delivery_issued_at"),
                        r.getString("delivery_device_id"), sample(r, n)),
                key.facilityId(), key.studentId(), key.reportId()).stream().findFirst();
    }

    void settle(DeliveryKey key, String hash, String outcome) {
        jdbc.update("""
                UPDATE rhv_supervision_status_sample SET outcome=?
                WHERE facility_id=? AND student_id=? AND report_id=? AND delivery_hash=? AND outcome='queued'
                """, outcome, key.facilityId(), key.studentId(), key.reportId(), hash);
    }

    private static List<Object> sampleValues(String facilityId, String studentId, Sample s) {
        StudyFactors f = s.factors();
        return Arrays.asList(facilityId, studentId, s.reportId(), s.sessionId(), ts(s.capturedAt()), ts(s.receivedAt()),
                s.analysisOk() ? "ok" : "unavailable",
                wire(f == null ? null : f.personVisible()), wire(f == null ? null : f.phoneInteraction()),
                wire(f == null ? null : f.headDown()), wire(f == null ? null : f.readingOrWriting()),
                wire(f == null ? null : f.deskResting()), s.frameState().name(), s.evidenceRef(), s.outcome());
    }

    /** 판정에 반영된 보고(시간순) */
    public List<Sample> appliedSamples(String facilityId, String studentId, Instant from, Instant to) {
        return jdbc.query("SELECT * FROM rhv_supervision_status_sample WHERE facility_id=? AND student_id=? AND outcome='applied'"
                        + " AND captured_at>=? AND captured_at<=? ORDER BY captured_at",
                this::sample, facilityId, studentId, ts(from), ts(to));
    }

    public record StudentSample(String studentId, Sample sample) {
    }

    public List<StudentSample> appliedSamples(String facilityId, Collection<String> studentIds, Instant from, Instant to) {
        if (studentIds.isEmpty()) return List.of();
        return named.query("SELECT * FROM rhv_supervision_status_sample WHERE facility_id=:f AND student_id IN (:ids)"
                        + " AND outcome='applied' AND captured_at>=:from AND captured_at<=:to ORDER BY student_id, captured_at",
                new MapSqlParameterSource("f", facilityId).addValue("ids", studentIds).addValue("from", ts(from)).addValue("to", ts(to)),
                (r, n) -> new StudentSample(r.getString("student_id"), sample(r, n)));
    }

    public int deleteSamplesBefore(Instant cutoff, int limit) {
        return jdbc.update("DELETE FROM rhv_supervision_status_sample WHERE received_at < ? ORDER BY received_at LIMIT ?",
                ts(cutoff), limit);
    }

    private Sample sample(ResultSet r, int n) throws SQLException {
        return new Sample(r.getString("report_id"), r.getString("session_id"), time(r, "captured_at"), time(r, "received_at"),
                "ok".equals(r.getString("analysis_status")), factors(r), FrameState.valueOf(r.getString("frame_state")),
                r.getString("evidence_ref"), r.getString("outcome"));
    }

    // ------------------------------------------------------------------ 알림

    public record Alert(String alertId, String facilityId, String studentId, String sessionId, String kind, Behavior behavior,
                        Instant startedAt, Instant confirmedAt, Instant endedAt, String endStatus, boolean notified,
                        String evidenceJson, String acknowledgedBy, Instant acknowledgedAt) {
    }

    public void insertAlert(Alert a, Instant now) {
        jdbc.update("INSERT INTO rhv_supervision_alert (alert_id, facility_id, student_id, session_id, kind, behavior, started_at,"
                        + " confirmed_at, notified, evidence_json, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                a.alertId(), a.facilityId(), a.studentId(), a.sessionId(), a.kind(), a.behavior() == null ? null : a.behavior().name(),
                ts(a.startedAt()), ts(a.confirmedAt()), a.notified(), a.evidenceJson(), ts(now));
    }

    /** 같은 학생·종류(·행동)로 띄운 마지막 알림 시각 */
    public Optional<Instant> lastNotified(String facilityId, String studentId, String kind, Behavior behavior) {
        return jdbc.query("SELECT confirmed_at FROM rhv_supervision_alert WHERE facility_id=? AND student_id=? AND kind=?"
                        + " AND (behavior <=> ?) AND notified=TRUE ORDER BY confirmed_at DESC LIMIT 1",
                (r, n) -> time(r, "confirmed_at"), facilityId, studentId, kind, behavior == null ? null : behavior.name())
                .stream().findFirst();
    }

    public void endAlert(String alertId, Instant at, String endStatus) {
        jdbc.update("UPDATE rhv_supervision_alert SET ended_at=?, end_status=? WHERE alert_id=? AND ended_at IS NULL",
                ts(at), endStatus, alertId);
    }

    /** 끝나지 않은 확인 필요 알림 */
    public Optional<String> openCheckAlert(String facilityId, String studentId) {
        return jdbc.queryForList("SELECT alert_id FROM rhv_supervision_alert WHERE facility_id=? AND student_id=?"
                + " AND kind='CHECK_NEEDED' AND ended_at IS NULL ORDER BY confirmed_at DESC LIMIT 1", String.class,
                facilityId, studentId).stream().findFirst();
    }

    /**
     * @param ack null 이면 전체, true 확인됨, false 미확인
     * @param studentIds null 이면 학습관 전체(관리자)
     */
    public List<Alert> alerts(String facilityId, Collection<String> studentIds, Boolean ack, Instant since, int limit) {
        if (studentIds != null && studentIds.isEmpty()) return List.of();
        StringBuilder sql = new StringBuilder("SELECT * FROM rhv_supervision_alert WHERE facility_id=:f AND notified=TRUE"
                + " AND confirmed_at>=:since");
        MapSqlParameterSource p = new MapSqlParameterSource("f", facilityId).addValue("since", ts(since)).addValue("limit", limit);
        if (studentIds != null) {
            sql.append(" AND student_id IN (:ids)");
            p.addValue("ids", studentIds);
        }
        if (ack != null) sql.append(ack ? " AND acknowledged_at IS NOT NULL" : " AND acknowledged_at IS NULL");
        sql.append(" ORDER BY confirmed_at DESC LIMIT :limit");
        return named.query(sql.toString(), p, this::alert);
    }

    public Optional<Alert> alertForUpdate(String facilityId, String alertId) {
        return jdbc.query("SELECT * FROM rhv_supervision_alert WHERE facility_id=? AND alert_id=? FOR UPDATE", this::alert,
                facilityId, alertId).stream().findFirst();
    }

    public void acknowledge(String alertId, String accountId, Instant at) {
        jdbc.update("UPDATE rhv_supervision_alert SET acknowledged_by=?, acknowledged_at=? WHERE alert_id=? AND acknowledged_at IS NULL",
                accountId, ts(at), alertId);
    }

    private Alert alert(ResultSet r, int n) throws SQLException {
        String b = r.getString("behavior");
        return new Alert(r.getString("alert_id"), r.getString("facility_id"), r.getString("student_id"), r.getString("session_id"),
                r.getString("kind"), b == null ? null : Behavior.valueOf(b), time(r, "started_at"), time(r, "confirmed_at"),
                time(r, "ended_at"), r.getString("end_status"), r.getBoolean("notified"), r.getString("evidence_json"),
                r.getString("acknowledged_by"), time(r, "acknowledged_at"));
    }

    // ------------------------------------------------------------------ 반

    public record Classroom(String classroomId, String facilityId, String displayName, String status) {
    }

    public List<Classroom> classrooms(String facilityId, String teacherAccountId) {
        if (teacherAccountId == null) {
            return jdbc.query("SELECT * FROM rhv_supervision_classroom WHERE facility_id=? AND status='active'"
                    + " ORDER BY display_name, classroom_id", this::classroom, facilityId);
        }
        return jdbc.query("SELECT c.* FROM rhv_supervision_classroom c JOIN rhv_access_grant t"
                + " ON t.classroom_id=c.classroom_id AND t.facility_id=c.facility_id WHERE c.facility_id=? AND c.status='active'"
                + " AND t.grant_kind='classroom_assignment' AND t.account_id=?"
                + " ORDER BY c.display_name, c.classroom_id", this::classroom, facilityId, teacherAccountId);
    }

    public Optional<Classroom> classroom(String facilityId, String classroomId, boolean forUpdate) {
        return jdbc.query("SELECT * FROM rhv_supervision_classroom WHERE facility_id=? AND classroom_id=?"
                + (forUpdate ? " FOR UPDATE" : ""), this::classroom, facilityId, classroomId).stream().findFirst();
    }

    public boolean teacherOf(String classroomId, String accountId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM rhv_access_grant WHERE grant_kind='classroom_assignment' AND classroom_id=?"
                + " AND account_id=?", Integer.class, classroomId, accountId);
        return n != null && n > 0;
    }

    public void insertClassroom(Classroom c, Instant now) {
        jdbc.update("INSERT INTO rhv_supervision_classroom VALUES (?,?,?,?,?,?)", c.classroomId(), c.facilityId(),
                c.displayName(), c.status(), ts(now), ts(now));
    }

    public void updateClassroom(Classroom c, Instant now) {
        jdbc.update("UPDATE rhv_supervision_classroom SET display_name=?, status=?, updated_at=? WHERE classroom_id=?",
                c.displayName(), c.status(), ts(now), c.classroomId());
    }

    public List<String> classroomStudentIds(String classroomId) {
        return jdbc.queryForList("SELECT student_id FROM rhv_student WHERE supervision_classroom_id=? ORDER BY student_id",
                String.class, classroomId);
    }

    public List<String> classroomTeacherIds(String classroomId) {
        return jdbc.queryForList("SELECT account_id FROM rhv_access_grant WHERE grant_kind='classroom_assignment' AND classroom_id=?"
                + " ORDER BY account_id", String.class, classroomId);
    }

    /** 이 반의 학생 목록을 바꾼다. 다른 반에 있던 학생은 이 반으로 옮긴다. */
    public void replaceClassroomStudents(String facilityId, String classroomId, List<String> studentIds, Instant now) {
        jdbc.update("""
                UPDATE rhv_student SET supervision_classroom_id=NULL, supervision_assigned_at=NULL
                WHERE supervision_classroom_id=? AND facility_id=?
                """, classroomId, facilityId);
        for (String id : studentIds) {
            int updated = jdbc.update("""
                    UPDATE rhv_student SET supervision_classroom_id=?, supervision_assigned_at=?
                    WHERE student_id=? AND facility_id=?
                    """, classroomId, ts(now), id, facilityId);
            if (updated != 1) throw new IllegalStateException("classroom_student_unavailable");
        }
    }

    public void replaceClassroomTeachers(String facilityId, String classroomId, List<String> accountIds, Instant now) {
        jdbc.update("DELETE FROM rhv_access_grant WHERE grant_kind='classroom_assignment' AND facility_id=? AND classroom_id=?", facilityId, classroomId);
        for (String id : accountIds) {
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,classroom_id,facility_id,account_id,valid_from) VALUES ('classroom_assignment',?,?,?,?)", classroomId, facilityId, id, ts(now));
        }
    }

    public Map<String, Integer> classroomSizes(String facilityId) {
        Map<String, Integer> sizes = new java.util.HashMap<>();
        jdbc.query("""
                SELECT supervision_classroom_id, COUNT(*)
                FROM rhv_student WHERE facility_id=? AND supervision_classroom_id IS NOT NULL
                GROUP BY supervision_classroom_id
                """,
                (ResultSet r) -> {
                    sizes.put(r.getString(1), r.getInt(2));
                }, facilityId);
        return sizes;
    }

    private Classroom classroom(ResultSet r, int n) throws SQLException {
        return new Classroom(r.getString("classroom_id"), r.getString("facility_id"), r.getString("display_name"), r.getString("status"));
    }

    // ------------------------------------------------------------------ 공통

    private static StudyFactors factors(ResultSet r) throws SQLException {
        String pv = r.getString("person_visible");
        if (pv == null) return null;
        return new StudyFactors(Observation.fromWire(pv), Observation.fromWire(r.getString("phone_interaction")),
                Observation.fromWire(r.getString("head_down")), Observation.fromWire(r.getString("reading_or_writing")),
                Observation.fromWire(r.getString("desk_resting")));
    }

    static String wire(Observation o) {
        return o == null ? null : o.name().toLowerCase(java.util.Locale.ROOT);
    }

    static Timestamp ts(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }

    static Instant time(ResultSet r, String column) throws SQLException {
        Timestamp t = r.getTimestamp(column, UTC);
        return t == null ? null : t.toInstant();
    }

    static List<String> ids(Collection<String> c) {
        return new ArrayList<>(c);
    }
}
