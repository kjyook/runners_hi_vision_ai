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
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** rhv_nav_* 테이블 읽기·쓰기와 팀 학습 세션 기록 읽기(SPEC-018-WI-04). 시각은 UTC, 날짜는 서울 학습일. */
@Repository
public class NavRepository {

    private static final Calendar UTC = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<RoutineBlock>> ROUTINE_BLOCKS = new TypeReference<>() {};
    private static final TypeReference<List<SavedAvailability>> AVAILABILITIES = new TypeReference<>() {};
    private static final TypeReference<Map<Integer, long[]>> HOURS = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public NavRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    void lockFacilityForDayStats(String facilityId) {
        jdbc.queryForObject("SELECT facility_id FROM rhv_facility WHERE facility_id=? FOR SHARE", String.class, facilityId);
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
                        + " JSON_UNQUOTE(JSON_EXTRACT(record_json,'$.session.state')) FROM rhv_study_session"
                        + " WHERE current_facility_id=? AND current_student_id=?",
                (r, n) -> new String[] {r.getString(1), r.getString(2)}, f, s).stream()
                .filter(x -> x[0] != null && !"null".equals(x[0])).findFirst();
    }

    /** [from, to) 와 겹칠 수 있는 이 학생의 팀 학습 세션(이벤트 순서대로 재구성) */
    public List<SessionSpan> sessions(String f, String s, Instant from, Instant to, Instant now) {
        List<String> ids = new ArrayList<>(jdbc.queryForList(
                "SELECT DISTINCT session_id FROM rhv_study_event"
                        + " WHERE facility_id=? AND student_id=? AND occurred_at_ms>=? AND occurred_at_ms<?",
                String.class, f, s, from.minusSeconds(86_400).toEpochMilli(), to.toEpochMilli()));
        currentSession(f, s).ifPresent(c -> {
            if (!ids.contains(c[0])) ids.add(c[0]);
        });
        if (ids.isEmpty()) return List.of();
        Map<String, List<Object[]>> events = new LinkedHashMap<>();
        named.query("SELECT e.session_id, e.sequence, e.occurred_at_ms, JSON_UNQUOTE(JSON_EXTRACT(e.record_json,'$.kind')) kind"
                        + " FROM rhv_study_event e"
                        + " WHERE e.event_revision=(SELECT MAX(x.event_revision) FROM rhv_study_event x WHERE x.event_id=e.event_id)"
                        + " AND e.facility_id=:f AND e.student_id=:s AND e.session_id IN (:ids) ORDER BY e.session_id, e.sequence",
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
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_session WHERE facility_id=? AND student_id=? AND session_id=?",
                Integer.class, f, s, sessionId);
        return n != null && n > 0;
    }

    public Map<String, Link> links(String f, String s, Collection<String> sessionIds) {
        Map<String, Link> m = new LinkedHashMap<>();
        if (sessionIds.isEmpty()) return m;
        named.query("SELECT session_id, plan_id, subject_id, session_type FROM rhv_study_session WHERE facility_id=:f AND student_id=:s"
                        + " AND session_id IN (:ids) AND session_type IS NOT NULL",
                new MapSqlParameterSource("f", f).addValue("s", s).addValue("ids", sessionIds),
                (ResultSet r) -> {
                    m.put(r.getString(1), new Link(r.getString(2), r.getString(3), r.getString(4)));
                });
        return m;
    }

    public void upsertLink(String sessionId, String f, String s, Link l, Instant now) {
        jdbc.update("""
                UPDATE rhv_study_session SET plan_id=?,subject_id=?,session_type=?,linked_at=?
                WHERE session_id=? AND facility_id=? AND student_id=?
                """, l.planId(), l.subjectId(), l.sessionType(), ts(now), sessionId, f, s);
    }

    // ------------------------------------------------------------------ 하루 메모

    public Optional<Object[]> reflection(String f, String s, LocalDate d) {
        return jdbc.query("""
                SELECT satisfaction, memo, reflection_updated_at
                FROM rhv_nav_day_plan WHERE facility_id=? AND student_id=? AND study_date=? AND reflection_updated_at IS NOT NULL
                """, (r, n) -> new Object[] {r.getObject(1, Integer.class), r.getString(2), time(r, "reflection_updated_at")},
                f, s, Date.valueOf(d)).stream().findFirst();
    }

    public void putReflection(String f, String s, LocalDate d, Integer satisfaction, String memo, Instant now) {
        jdbc.update("""
                INSERT INTO rhv_nav_day_plan (facility_id, student_id, study_date, satisfaction, memo, reflection_updated_at)
                VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE satisfaction=VALUES(satisfaction), memo=VALUES(memo),
                    reflection_updated_at=VALUES(reflection_updated_at)
                """, f, s, Date.valueOf(d), satisfaction, memo, ts(now));
    }

    // ------------------------------------------------------------------ 가능 시간·루틴·휴식 제안

    private record SavedAvailability(String id, int weekday, String start, String end) {}

    public List<Object[]> availabilities(String f, String s) {
        return jdbc.query("""
                SELECT availability FROM rhv_nav_preferences WHERE facility_id=? AND student_id=? AND availability IS NOT NULL
                """, (r, n) -> JSON.readValue(r.getString(1), AVAILABILITIES), f, s)
                .stream().flatMap(List::stream)
                .sorted(Comparator.comparingInt(SavedAvailability::weekday).thenComparing(SavedAvailability::start)
                        .thenComparing(SavedAvailability::id))
                .map(w -> new Object[] {w.weekday(), LocalTime.parse(w.start()), LocalTime.parse(w.end())})
                .toList();
    }

    public void replaceAvailabilities(String f, String s, List<Object[]> windows) {
        var rows = windows.stream().map(w -> new SavedAvailability(NavIds.next("avail"), (int) w[0],
                ((LocalTime) w[1]).withNano(0).toString(), ((LocalTime) w[2]).withNano(0).toString())).toList();
        jdbc.update("""
                INSERT INTO rhv_nav_preferences (facility_id, student_id, availability)
                VALUES (?,?,?) ON DUPLICATE KEY UPDATE availability=VALUES(availability)
                """, f, s, JSON.writeValueAsString(rows));
    }

    record RoutineBlock(String id, String planId, String subjectId, long startMs, long endMs, String type, String label, String status) {}

    record SavedRoutine(String id, LocalDate date, String generatedBy, String algorithmVersion, List<RoutineBlock> blocks) {}

    private static SavedRoutine routineRow(ResultSet r, int index) throws SQLException {
        var blocks = JSON.readValue(r.getString("routine_blocks"), ROUTINE_BLOCKS).stream()
                .sorted(Comparator.comparingLong(RoutineBlock::startMs).thenComparing(RoutineBlock::id)).toList();
        return new SavedRoutine(r.getString("routine_id"), r.getDate("study_date").toLocalDate(),
                r.getString("routine_generated_by"), r.getString("routine_algorithm_version"), blocks);
    }

    Optional<SavedRoutine> routine(String f, String s, LocalDate d) {
        return jdbc.query("""
                SELECT routine_id, study_date, routine_generated_by, routine_algorithm_version, routine_blocks
                FROM rhv_nav_day_plan WHERE facility_id=? AND student_id=? AND study_date=? AND routine_id IS NOT NULL
                """, NavRepository::routineRow, f, s, Date.valueOf(d)).stream().findFirst();
    }

    void putRoutine(String f, String s, LocalDate d, String id, String version, List<RoutineBlock> blocks, Instant now) {
        jdbc.update("""
                INSERT INTO rhv_nav_day_plan (facility_id, student_id, study_date, routine_id, routine_generated_by,
                    routine_algorithm_version, routine_created_at, routine_updated_at, routine_blocks)
                VALUES (?,?,?,?,'RULE',?,?,?,?) ON DUPLICATE KEY UPDATE routine_id=VALUES(routine_id),
                    routine_generated_by=VALUES(routine_generated_by), routine_algorithm_version=VALUES(routine_algorithm_version),
                    routine_created_at=VALUES(routine_created_at), routine_updated_at=VALUES(routine_updated_at),
                    routine_blocks=VALUES(routine_blocks)
                """, f, s, Date.valueOf(d), id, version, ts(now), ts(now), JSON.writeValueAsString(blocks));
    }

    Optional<SavedRoutine> lockRoutineByBlock(String f, String s, String blockId) {
        return jdbc.query("""
                SELECT routine_id, study_date, routine_generated_by, routine_algorithm_version, routine_blocks
                FROM rhv_nav_day_plan WHERE facility_id=? AND student_id=?
                    AND JSON_CONTAINS(routine_blocks, JSON_OBJECT('id', ?)) FOR UPDATE
                """, NavRepository::routineRow, f, s, blockId).stream().findFirst();
    }

    void updateRoutineBlocks(String f, String s, SavedRoutine routine, List<RoutineBlock> blocks, Instant now) {
        jdbc.update("""
                UPDATE rhv_nav_day_plan SET routine_blocks=?, routine_generated_by='EDITED', routine_updated_at=?
                WHERE facility_id=? AND student_id=? AND study_date=? AND routine_id=?
                """, JSON.writeValueAsString(blocks), ts(now), f, s, Date.valueOf(routine.date()), routine.id());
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
        long[] totals = new long[10];
        for (var hour : cachedHours(f, s, d).values()) {
            for (int i = 0; i < totals.length; i++) totals[i] += hour[i];
        }
        return new FocusTotals(new Counts(totals[0], totals[1], totals[2], totals[3], totals[4]), totals[5], totals[9]);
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
        jdbc.update("UPDATE rhv_nav_focus_day SET hourly_stats=NULL WHERE facility_id=? AND student_id=? AND study_date=?",
                f, s, Date.valueOf(d));
    }

    /** Hour data ends with its original computation timestamp in epoch milliseconds. */
    public Map<Integer, long[]> cachedHours(String f, String s, LocalDate d) {
        return jdbc.query("""
                SELECT hourly_stats FROM rhv_nav_focus_day
                WHERE facility_id=? AND student_id=? AND study_date=? AND hourly_stats IS NOT NULL
                """, (r, n) -> JSON.readValue(r.getString(1), HOURS), f, s, Date.valueOf(d))
                .stream().findFirst().orElse(Map.of());
    }

    void storeHours(String f, String s, LocalDate d, Map<Integer, long[]> hours) {
        jdbc.update("UPDATE rhv_nav_focus_day SET hourly_stats=? WHERE facility_id=? AND student_id=? AND study_date=?",
                hours.isEmpty() ? null : JSON.writeValueAsString(hours), f, s, Date.valueOf(d));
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
        return jdbc.update("DELETE FROM rhv_nav_focus_day WHERE study_date <= ? LIMIT 5000", Date.valueOf(before));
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
