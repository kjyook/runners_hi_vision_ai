package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.DayStatsService.FocusTotals;
import com.runnershigh.service.supervision.metrics.StudyMetrics.Counts;
import com.runnershigh.service.studentnav.NavModels.Link;
import com.runnershigh.service.studentnav.NavModels.Plan;
import com.runnershigh.service.studentnav.NavModels.Progress;
import com.runnershigh.service.studentnav.NavModels.SessionSpan;
import com.runnershigh.service.studentnav.NavModels.Span;
import com.runnershigh.service.studentnav.NavModels.Subject;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** rhv_nav_* 테이블 읽기·쓰기와 팀 학습 세션 기록 읽기(SPEC-018-WI-04). 시각은 UTC, 날짜는 서울 학습일. */
@Repository
public class NavRepository {

    private static final Calendar UTC = Calendar.getInstance(TimeZone.getTimeZone("UTC"));

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public NavRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    // ------------------------------------------------------------------ 과목

    public List<Subject> subjects(String facilityId) {
        return jdbc.query("SELECT subject_id, display_name FROM rhv_nav_subject WHERE facility_id IS NULL OR facility_id=?"
                + " ORDER BY display_order, display_name", (r, n) -> new Subject(r.getString(1), r.getString(2)), facilityId);
    }

    public Map<String, String> subjectNames(String facilityId) {
        Map<String, String> m = new LinkedHashMap<>();
        for (Subject s : subjects(facilityId)) m.put(s.subjectId(), s.name());
        return m;
    }

    public void insertSubject(String id, String facilityId, String name, int order, Instant now) {
        jdbc.update("INSERT INTO rhv_nav_subject VALUES (?,?,?,?,?)", id, facilityId, name, order, ts(now));
    }

    // ------------------------------------------------------------------ 계획·진도

    public List<Plan> plans(String f, String s, LocalDate from, LocalDate to) {
        return jdbc.query("SELECT * FROM rhv_nav_study_plan WHERE facility_id=? AND student_id=? AND plan_date BETWEEN ? AND ?"
                + " AND deleted_at IS NULL ORDER BY plan_date, created_at, plan_id", this::plan, f, s, Date.valueOf(from), Date.valueOf(to));
    }

    public Optional<Plan> plan(String f, String s, String planId, boolean forUpdate) {
        return jdbc.query("SELECT * FROM rhv_nav_study_plan WHERE facility_id=? AND student_id=? AND plan_id=? AND deleted_at IS NULL"
                + (forUpdate ? " FOR UPDATE" : ""), this::plan, f, s, planId).stream().findFirst();
    }

    public List<Plan> plansById(String f, String s, Collection<String> ids) {
        if (ids.isEmpty()) return List.of();
        return named.query("SELECT * FROM rhv_nav_study_plan WHERE facility_id=:f AND student_id=:s AND plan_id IN (:ids)",
                new MapSqlParameterSource("f", f).addValue("s", s).addValue("ids", ids), this::plan);
    }

    public void insertPlan(Plan p, String f, String s) {
        jdbc.update("INSERT INTO rhv_nav_study_plan (plan_id, facility_id, student_id, subject_id, title, plan_date, target_amount,"
                        + " unit, difficulty, expected_minutes, status, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                p.planId(), f, s, p.subjectId(), p.title(), Date.valueOf(p.planDate()), p.targetAmount(), p.unit(), p.difficulty(),
                p.expectedMinutes(), p.status(), ts(p.updatedAt()), ts(p.updatedAt()));
    }

    public void updatePlan(Plan p) {
        jdbc.update("UPDATE rhv_nav_study_plan SET subject_id=?, title=?, plan_date=?, target_amount=?, unit=?, difficulty=?,"
                        + " expected_minutes=?, status=?, completed_at=?, updated_at=? WHERE plan_id=?",
                p.subjectId(), p.title(), Date.valueOf(p.planDate()), p.targetAmount(), p.unit(), p.difficulty(), p.expectedMinutes(),
                p.status(), ts(p.completedAt()), ts(p.updatedAt()), p.planId());
    }

    public void deletePlan(String planId, Instant now) {
        jdbc.update("UPDATE rhv_nav_study_plan SET deleted_at=?, updated_at=? WHERE plan_id=?", ts(now), ts(now), planId);
    }

    private Plan plan(ResultSet r, int n) throws SQLException {
        return new Plan(r.getString("plan_id"), r.getString("subject_id"), r.getString("title"), r.getDate("plan_date").toLocalDate(),
                (Integer) r.getObject("target_amount", Integer.class), r.getString("unit"),
                (Integer) r.getObject("difficulty", Integer.class), (Integer) r.getObject("expected_minutes", Integer.class),
                r.getString("status"), time(r, "completed_at"), time(r, "updated_at"));
    }

    public int lastCompleted(String planId) {
        return jdbc.query("SELECT completed_amount FROM rhv_nav_progress_event WHERE plan_id=? ORDER BY recorded_at DESC, event_id DESC"
                + " LIMIT 1", (r, n) -> r.getInt(1), planId).stream().findFirst().orElse(0);
    }

    public Map<String, Integer> lastCompleted(Collection<String> planIds) {
        Map<String, Integer> m = new LinkedHashMap<>();
        if (planIds.isEmpty()) return m;
        named.query("SELECT e.plan_id, e.completed_amount FROM rhv_nav_progress_event e WHERE e.plan_id IN (:ids)"
                        + " ORDER BY e.plan_id, e.recorded_at, e.event_id",
                new MapSqlParameterSource("ids", planIds), (ResultSet r) -> {
                    m.put(r.getString(1), r.getInt(2));
                });
        return m;
    }

    public Optional<Progress> progressByRequest(String f, String s, String requestId) {
        return jdbc.query("SELECT * FROM rhv_nav_progress_event WHERE facility_id=? AND student_id=? AND request_id=?", this::progress,
                f, s, requestId).stream().findFirst();
    }

    public void insertProgress(Progress p, String f, String s, String requestId) {
        jdbc.update("INSERT INTO rhv_nav_progress_event VALUES (?,?,?,?,?,?,?)", p.eventId(), p.planId(), f, s, p.completedAmount(),
                ts(p.recordedAt()), requestId);
    }

    public List<Progress> progressSince(String f, String s, Instant from) {
        return jdbc.query("SELECT * FROM rhv_nav_progress_event WHERE facility_id=? AND student_id=? AND recorded_at>=?"
                + " ORDER BY recorded_at, event_id", this::progress, f, s, ts(from));
    }

    private Progress progress(ResultSet r, int n) throws SQLException {
        return new Progress(r.getString("event_id"), r.getString("plan_id"), r.getInt("completed_amount"), time(r, "recorded_at"));
    }

    // ------------------------------------------------------------------ 팀 학습 세션 + 연결

    /** 현재 팀 학습 세션(sessionId, state). 없으면 empty */
    public Optional<String[]> currentSession(String f, String s) {
        return jdbc.query("SELECT JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.sessionId')),"
                        + " JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.state')) FROM rhv_study_state WHERE facility_id=? AND student_id=?",
                (r, n) -> new String[] {r.getString(1), r.getString(2)}, f, s).stream()
                .filter(x -> x[0] != null && !"null".equals(x[0])).findFirst();
    }

    /** [from, to) 와 겹칠 수 있는 이 학생의 팀 학습 세션(이벤트 순서대로 재구성) */
    public List<SessionSpan> sessions(String f, String s, Instant from, Instant to, Instant now) {
        List<String> ids = new ArrayList<>(jdbc.queryForList(
                "SELECT DISTINCT i.session_id FROM rhv_session_event_identity i JOIN rhv_session_event_revision r ON r.event_id=i.event_id"
                        + " WHERE i.facility_id=? AND i.student_id=? AND r.occurred_at_ms>=? AND r.occurred_at_ms<?",
                String.class, f, s, from.minusSeconds(86_400).toEpochMilli(), to.toEpochMilli()));
        currentSession(f, s).ifPresent(c -> {
            if (!ids.contains(c[0])) ids.add(c[0]);
        });
        if (ids.isEmpty()) return List.of();
        Map<String, List<Object[]>> events = new LinkedHashMap<>();
        named.query("SELECT i.session_id, i.sequence, r.occurred_at_ms, JSON_UNQUOTE(JSON_EXTRACT(r.record_json,'$.kind')) kind"
                        + " FROM rhv_session_event_identity i JOIN rhv_session_event_revision r ON r.event_id=i.event_id"
                        + " AND r.event_revision=(SELECT MAX(x.event_revision) FROM rhv_session_event_revision x WHERE x.event_id=i.event_id)"
                        + " WHERE i.facility_id=:f AND i.student_id=:s AND i.session_id IN (:ids) ORDER BY i.session_id, i.sequence",
                new MapSqlParameterSource("f", f).addValue("s", s).addValue("ids", ids), (ResultSet r) -> {
                    events.computeIfAbsent(r.getString(1), k -> new ArrayList<>())
                            .add(new Object[] {Instant.ofEpochMilli(r.getLong(3)), r.getString(4)});
                });
        Map<String, Link> links = links(f, s, events.keySet());
        List<SessionSpan> out = new ArrayList<>();
        for (Map.Entry<String, List<Object[]>> e : events.entrySet()) {
            Instant start = null, end = null, pauseAt = null;
            List<Span> pauses = new ArrayList<>();
            for (Object[] ev : e.getValue()) {
                Instant at = (Instant) ev[0];
                switch ((String) ev[1]) {
                    case "start" -> start = at;
                    case "pause" -> pauseAt = at;
                    case "resume" -> {
                        if (pauseAt != null) pauses.add(new Span(pauseAt, at));
                        pauseAt = null;
                    }
                    case "end" -> end = at;
                    default -> {
                    }
                }
            }
            if (start == null) continue;
            if (pauseAt != null) pauses.add(new Span(pauseAt, end == null ? now : end));
            Instant stop = end == null ? now : end;
            if (!stop.isAfter(from) || !start.isBefore(to)) continue;
            String state = end != null ? "ended" : pauseAt != null ? "paused" : "active";
            out.add(new SessionSpan(e.getKey(), start, end, state, pauses, links.get(e.getKey())));
        }
        out.sort((a, b) -> a.startedAt().compareTo(b.startedAt()));
        return out;
    }

    /** 이 학생의 팀 학습 세션인지 */
    public boolean ownsSession(String f, String s, String sessionId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM rhv_session_event_identity WHERE facility_id=? AND student_id=? AND session_id=?",
                Integer.class, f, s, sessionId);
        if (n != null && n > 0) return true;
        return currentSession(f, s).map(c -> c[0].equals(sessionId)).orElse(false);
    }

    public Map<String, Link> links(String f, String s, Collection<String> sessionIds) {
        Map<String, Link> m = new LinkedHashMap<>();
        if (sessionIds.isEmpty()) return m;
        named.query("SELECT session_id, plan_id, subject_id, session_type FROM rhv_nav_session_link WHERE facility_id=:f AND student_id=:s"
                        + " AND session_id IN (:ids)", new MapSqlParameterSource("f", f).addValue("s", s).addValue("ids", sessionIds),
                (ResultSet r) -> {
                    m.put(r.getString(1), new Link(r.getString(2), r.getString(3), r.getString(4)));
                });
        return m;
    }

    public void upsertLink(String sessionId, String f, String s, Link l, Instant now) {
        jdbc.update("INSERT INTO rhv_nav_session_link VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE plan_id=VALUES(plan_id),"
                + " subject_id=VALUES(subject_id), session_type=VALUES(session_type), linked_at=VALUES(linked_at)",
                sessionId, f, s, l.planId(), l.subjectId(), l.sessionType(), ts(now));
    }

    // ------------------------------------------------------------------ 하루 메모

    public Optional<Object[]> reflection(String f, String s, LocalDate d) {
        return jdbc.query("SELECT satisfaction, memo, updated_at FROM rhv_nav_daily_reflection WHERE facility_id=? AND student_id=?"
                        + " AND study_date=?", (r, n) -> new Object[] {r.getObject(1, Integer.class), r.getString(2), time(r, "updated_at")},
                f, s, Date.valueOf(d)).stream().findFirst();
    }

    public void putReflection(String f, String s, LocalDate d, Integer satisfaction, String memo, Instant now) {
        jdbc.update("INSERT INTO rhv_nav_daily_reflection VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE satisfaction=VALUES(satisfaction),"
                + " memo=VALUES(memo), updated_at=VALUES(updated_at)", f, s, Date.valueOf(d), satisfaction, memo, ts(now));
    }

    // ------------------------------------------------------------------ 가능 시간·루틴·휴식 제안

    public List<Object[]> availabilities(String f, String s) {
        return jdbc.query("SELECT weekday, start_time, end_time FROM rhv_nav_availability WHERE facility_id=? AND student_id=?"
                        + " ORDER BY weekday, start_time",
                (r, n) -> new Object[] {r.getInt(1), r.getTime(2).toLocalTime(), r.getTime(3).toLocalTime()}, f, s);
    }

    public void replaceAvailabilities(String f, String s, List<Object[]> windows) {
        jdbc.update("DELETE FROM rhv_nav_availability WHERE facility_id=? AND student_id=?", f, s);
        for (Object[] w : windows) {
            jdbc.update("INSERT INTO rhv_nav_availability VALUES (?,?,?,?,?,?)", NavIds.next("avail"), f, s, w[0],
                    Time.valueOf((LocalTime) w[1]), Time.valueOf((LocalTime) w[2]));
        }
    }

    public Optional<String[]> routine(String f, String s, LocalDate d) {
        return jdbc.query("SELECT routine_id, generated_by, algorithm_version FROM rhv_nav_routine WHERE facility_id=? AND student_id=?"
                        + " AND routine_date=?", (r, n) -> new String[] {r.getString(1), r.getString(2), r.getString(3)}, f, s, Date.valueOf(d))
                .stream().findFirst();
    }

    public List<Object[]> blocks(String routineId) {
        return jdbc.query("SELECT block_id, plan_id, subject_id, starts_at, ends_at, block_type, label, status FROM rhv_nav_routine_block"
                        + " WHERE routine_id=? ORDER BY starts_at, block_id",
                (r, n) -> new Object[] {r.getString(1), r.getString(2), r.getString(3), time(r, "starts_at"), time(r, "ends_at"),
                        r.getString(6), r.getString(7), r.getString(8)}, routineId);
    }

    public void deleteRoutine(String f, String s, LocalDate d) {
        for (String id : jdbc.queryForList("SELECT routine_id FROM rhv_nav_routine WHERE facility_id=? AND student_id=? AND routine_date=?",
                String.class, f, s, Date.valueOf(d))) {
            jdbc.update("DELETE FROM rhv_nav_routine_block WHERE routine_id=?", id);
            jdbc.update("DELETE FROM rhv_nav_routine WHERE routine_id=?", id);
        }
    }

    public void insertRoutine(String id, String f, String s, LocalDate d, String version, Instant now) {
        jdbc.update("INSERT INTO rhv_nav_routine VALUES (?,?,?,?,'RULE',?,?,?)", id, f, s, Date.valueOf(d), version, ts(now), ts(now));
    }

    public void insertBlock(String routineId, String planId, String subjectId, Instant start, Instant end, String type, String label) {
        jdbc.update("INSERT INTO rhv_nav_routine_block VALUES (?,?,?,?,?,?,?,?,'PLANNED')", NavIds.next("block"), routineId, planId,
                subjectId, ts(start), ts(end), type, label);
    }

    /** 블록의 (routineId, startsAt, endsAt, routineDate). 다른 학생 블록이면 empty */
    public Optional<Object[]> block(String f, String s, String blockId) {
        return jdbc.query("SELECT b.routine_id, b.starts_at, b.ends_at, r.routine_date FROM rhv_nav_routine_block b"
                        + " JOIN rhv_nav_routine r ON r.routine_id=b.routine_id WHERE b.block_id=? AND r.facility_id=? AND r.student_id=?",
                (r, n) -> new Object[] {r.getString(1), time(r, "starts_at"), time(r, "ends_at"), r.getDate(4).toLocalDate()},
                blockId, f, s).stream().findFirst();
    }

    public void updateBlock(String blockId, String routineId, Instant start, Instant end, String status, Instant now) {
        jdbc.update("UPDATE rhv_nav_routine_block SET starts_at=?, ends_at=?, status=COALESCE(?, status) WHERE block_id=?",
                ts(start), ts(end), status, blockId);
        jdbc.update("UPDATE rhv_nav_routine SET generated_by='EDITED', updated_at=? WHERE routine_id=?", ts(now), routineId);
    }

    public void insertSuggestion(String f, String s, String sessionId, String trigger, String decision, Instant now) {
        jdbc.update("INSERT INTO rhv_nav_break_suggestion VALUES (?,?,?,?,?,?,?,?)", NavIds.next("brk"), f, s, sessionId, ts(now),
                trigger, decision, ts(now));
    }

    public Instant lastDecisionAt(String sessionId) {
        return jdbc.query("SELECT MAX(decided_at) d FROM rhv_nav_break_suggestion WHERE session_id=?", (r, n) -> time(r, "d"), sessionId)
                .stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    // ------------------------------------------------------------------ 하루 요약 캐시(90일)

    record FocusDay(long longestStreak, int absences, int cadenceMs, Instant computedAt,
                    FocusTotals retained, Instant sourceAsOf) {
        boolean archived() { return retained != null; }
    }

    Optional<FocusDay> cachedDay(String f, String s, LocalDate d) {
        return jdbc.query("""
                SELECT longest_streak_seconds, absence_count, cadence_ms, computed_at, archived,
                       focused_frames, lying_frames, phone_frames, absence_frames, undetermined_frames,
                       focused_seconds, camera_net_seconds, source_as_of
                FROM rhv_nav_focus_day
                WHERE facility_id=? AND student_id=? AND study_date=?
                """, (row, n) -> new FocusDay(row.getLong(1), row.getInt(2), row.getInt(3), time(row, "computed_at"),
                        row.getBoolean("archived") ? focusTotals(row) : null, time(row, "source_as_of")),
                f, s, Date.valueOf(d)).stream().findFirst();
    }

    FocusTotals legacyTotals(String f, String s, LocalDate d) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(focused_frames),0) AS focused_frames, COALESCE(SUM(lying_frames),0) AS lying_frames,
                       COALESCE(SUM(phone_frames),0) AS phone_frames, COALESCE(SUM(absence_frames),0) AS absence_frames,
                       COALESCE(SUM(undetermined_frames),0) AS undetermined_frames, COALESCE(SUM(focused_seconds),0) AS focused_seconds,
                       COALESCE(SUM(camera_net_seconds),0) AS camera_net_seconds
                FROM rhv_nav_focus_hourly WHERE facility_id=? AND student_id=? AND study_date=?
                """, (row, n) -> focusTotals(row), f, s, Date.valueOf(d));
    }

    private static FocusTotals focusTotals(ResultSet row) throws SQLException {
        return new FocusTotals(new Counts(row.getLong("focused_frames"), row.getLong("lying_frames"), row.getLong("phone_frames"),
                row.getLong("absence_frames"), row.getLong("undetermined_frames")), row.getLong("focused_seconds"),
                row.getLong("camera_net_seconds"));
    }

    /** Serialize cached writes with the definitive archive before touching any hour rows. */
    boolean lockUnarchivedDay(String f, String s, LocalDate d, Instant now) {
        jdbc.update("""
                INSERT INTO rhv_nav_focus_day
                    (facility_id, student_id, study_date, longest_streak_seconds, absence_count, cadence_ms, computed_at)
                VALUES (?,?,?,0,0,20000,?) ON DUPLICATE KEY UPDATE computed_at=computed_at
                """, f, s, Date.valueOf(d), ts(now));
        return Boolean.FALSE.equals(jdbc.queryForObject("""
                SELECT archived FROM rhv_nav_focus_day WHERE facility_id=? AND student_id=? AND study_date=? FOR UPDATE
                """, Boolean.class, f, s, Date.valueOf(d)));
    }

    void markArchived(String f, String s, LocalDate d, FocusTotals totals, Instant sourceAsOf) {
        Counts counts = totals.counts();
        int updated = jdbc.update("""
                UPDATE rhv_nav_focus_day
                SET archived=TRUE, focused_frames=?, lying_frames=?, phone_frames=?, absence_frames=?,
                    undetermined_frames=?, focused_seconds=?, camera_net_seconds=?, source_as_of=?
                WHERE facility_id=? AND student_id=? AND study_date=? AND archived=FALSE
                """, counts.focused(), counts.lyingDown(), counts.phoneUsage(), counts.absence(), counts.undetermined(),
                totals.focusedSeconds(), totals.cameraNetSeconds(), ts(sourceAsOf), f, s, Date.valueOf(d));
        if (updated != 1) throw new IllegalStateException("student focus day was not archived");
    }

    void deleteCachedHours(String f, String s, LocalDate d) {
        jdbc.update("DELETE FROM rhv_nav_focus_hourly WHERE facility_id=? AND student_id=? AND study_date=?",
                f, s, Date.valueOf(d));
    }

    /** hour → [focused, lying, phone, absence, undetermined, focusedSec, observedSec, studySec, netSec, cameraNetSec] */
    public Map<Integer, long[]> cachedHours(String f, String s, LocalDate d) {
        Map<Integer, long[]> m = new LinkedHashMap<>();
        jdbc.query("SELECT * FROM rhv_nav_focus_hourly WHERE facility_id=? AND student_id=? AND study_date=?", (ResultSet r) -> {
            m.put(r.getInt("hour"), new long[] {r.getLong("focused_frames"), r.getLong("lying_frames"), r.getLong("phone_frames"),
                    r.getLong("absence_frames"), r.getLong("undetermined_frames"), r.getLong("focused_seconds"),
                    r.getLong("observed_seconds"), r.getLong("study_seconds"), r.getLong("net_seconds"), r.getLong("camera_net_seconds")});
        }, f, s, Date.valueOf(d));
        return m;
    }

    public void storeHour(String f, String s, LocalDate d, int hour, long[] v, Instant now) {
        jdbc.update("INSERT INTO rhv_nav_focus_hourly VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                        + " focused_frames=VALUES(focused_frames), lying_frames=VALUES(lying_frames), phone_frames=VALUES(phone_frames),"
                        + " absence_frames=VALUES(absence_frames), undetermined_frames=VALUES(undetermined_frames),"
                        + " focused_seconds=VALUES(focused_seconds), observed_seconds=VALUES(observed_seconds), study_seconds=VALUES(study_seconds),"
                        + " net_seconds=VALUES(net_seconds), camera_net_seconds=VALUES(camera_net_seconds), computed_at=VALUES(computed_at)",
                f, s, Date.valueOf(d), hour, v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9], ts(now));
    }

    public void storeDay(String f, String s, LocalDate d, long longest, int absences, long cadenceMs, Instant now) {
        jdbc.update("""
                INSERT INTO rhv_nav_focus_day
                    (facility_id, student_id, study_date, longest_streak_seconds, absence_count, cadence_ms, computed_at)
                VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE longest_streak_seconds=VALUES(longest_streak_seconds),
                    absence_count=VALUES(absence_count), cadence_ms=VALUES(cadence_ms), computed_at=VALUES(computed_at)
                """, f, s, Date.valueOf(d), longest, absences, cadenceMs, ts(now));
    }

    public int purgeSummaries(LocalDate before) {
        int n = jdbc.update("DELETE FROM rhv_nav_focus_hourly WHERE study_date <= ? LIMIT 5000", Date.valueOf(before));
        return n + jdbc.update("DELETE FROM rhv_nav_focus_day WHERE study_date <= ? LIMIT 5000", Date.valueOf(before));
    }

    // ------------------------------------------------------------------ 공통

    static Timestamp ts(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }

    static Instant time(ResultSet r, String column) throws SQLException {
        Timestamp t = r.getTimestamp(column, UTC);
        return t == null ? null : t.toInstant();
    }
}
