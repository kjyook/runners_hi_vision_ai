package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.learning.LearningEnums.PlanStatus;
import com.runnershigh.supervisor.learning.LearningRules.Block;
import com.runnershigh.supervisor.learning.LearningRules.Eta;
import com.runnershigh.supervisor.learning.LearningRules.Task;
import com.runnershigh.supervisor.learning.LearningRules.Window;
import com.runnershigh.supervisor.learning.ReportViews.AvailabilityWindow;
import com.runnershigh.supervisor.learning.ReportViews.BlockUpdateRequest;
import com.runnershigh.supervisor.learning.ReportViews.BreakDecisionRequest;
import com.runnershigh.supervisor.learning.ReportViews.RoutineBlockView;
import com.runnershigh.supervisor.learning.ReportViews.RoutineView;
import com.runnershigh.supervisor.learning.ReportViews.TendencyHour;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Time;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 가능 시간·오늘의 루틴·휴식 제안 응답 기록(SPEC-005 WI-06, 데이터·알고리즘 설계 §7). 모두 학생 본인 것만 다룬다.
 * 루틴은 결정적 규칙으로 만든 초안이며 학생이 블록을 고치면 generated_by = EDITED 가 된다.
 */
@Service
@Transactional
public class RoutineService {

    static final String ALGORITHM_VERSION = "rule-v1";
    static final Set<String> BLOCK_STATUSES = Set.of("PLANNED", "DONE", "SKIPPED");

    private final JdbcTemplate jdbc;
    private final StudyPlanRepository plans;
    private final StudyPlanService planService;
    private final StudySessionRepository sessions;
    private final EtaService etas;
    private final TendencyService tendencies;
    private final Clock clock;

    public RoutineService(JdbcTemplate jdbc, StudyPlanRepository plans, StudyPlanService planService,
                          StudySessionRepository sessions, EtaService etas, TendencyService tendencies, Clock clock) {
        this.jdbc = jdbc;
        this.plans = plans;
        this.planService = planService;
        this.sessions = sessions;
        this.etas = etas;
        this.tendencies = tendencies;
        this.clock = clock;
    }

    // ---- 가능 시간 ----

    @Transactional(readOnly = true)
    public List<AvailabilityWindow> availabilities(AuthPrincipal p) {
        long me = LearningAccess.studentId(p);
        return jdbc.query("select weekday, start_time, end_time from nav_availabilities where student_id = ? order by weekday, start_time",
                (rs, i) -> new AvailabilityWindow(rs.getInt(1), rs.getTime(2).toLocalTime(), rs.getTime(3).toLocalTime()), me);
    }

    public List<AvailabilityWindow> replaceAvailabilities(AuthPrincipal p, List<AvailabilityWindow> windows) {
        long me = LearningAccess.studentId(p);
        List<AvailabilityWindow> ws = windows == null ? List.of() : windows;
        if (ws.size() > 50) {
            throw ApiException.badRequest("TOO_MANY_WINDOWS", "가능 시간은 50개까지 저장할 수 있습니다.");
        }
        for (AvailabilityWindow w : ws) {
            validate(w);
        }
        jdbc.update("delete from nav_availabilities where student_id = ?", me);
        for (AvailabilityWindow w : ws) {
            jdbc.update("insert into nav_availabilities (student_id, weekday, start_time, end_time) values (?,?,?,?)",
                    me, w.weekday(), Time.valueOf(w.start()), Time.valueOf(w.end()));
        }
        return availabilities(p);
    }

    private static void validate(AvailabilityWindow w) {
        if (w == null || w.weekday() < 1 || w.weekday() > 7 || w.start() == null || w.end() == null || !w.end().isAfter(w.start())) {
            throw ApiException.badRequest("INVALID_WINDOW", "요일(1~7)과 시작·끝 시각(시작 < 끝)이 필요합니다.");
        }
    }

    // ---- 루틴 ----

    @Transactional(readOnly = true)
    public Optional<RoutineView> find(AuthPrincipal p, LocalDate date) {
        long me = LearningAccess.studentId(p);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, generated_by, algorithm_version from nav_routines where student_id = ? and routine_date = ?", me, date);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        long id = ((Number) rows.get(0).get("id")).longValue();
        Map<Long, String> subjects = planService.subjectNames(p);
        Map<Long, String> titles = new HashMap<>();
        for (StudyPlan plan : plans.findByStudentIdAndPlanDateAndDeletedAtIsNullOrderByIdAsc(me, date)) {
            titles.put(plan.getId(), plan.getTitle());
        }
        List<RoutineBlockView> blocks = jdbc.query("""
                select id, plan_id, subject_id, starts_at, ends_at, block_type, label, status
                from nav_routine_blocks where routine_id = ? order by starts_at, id
                """, (rs, i) -> {
            Long planId = rs.getObject(2) == null ? null : rs.getLong(2);
            Long subjectId = rs.getObject(3) == null ? null : rs.getLong(3);
            return new RoutineBlockView(rs.getLong(1), planId, planId == null ? null : titles.get(planId), subjectId,
                    subjectId == null ? null : subjects.get(subjectId), UtcTime.read(rs, 4),
                    UtcTime.read(rs, 5), rs.getString(6), rs.getString(7), rs.getString(8));
        }, id);
        return Optional.of(new RoutineView(id, date, (String) rows.get(0).get("generated_by"),
                (String) rows.get(0).get("algorithm_version"), blocks));
    }

    /** 규칙으로 새로 만든다(같은 날짜 루틴은 바꿔 쓴다). windows 가 없으면 그 요일의 가능 시간 */
    public RoutineView generate(AuthPrincipal p, LocalDate date, List<AvailabilityWindow> override) {
        long me = LearningAccess.studentId(p);
        int weekday = date.getDayOfWeek().getValue();
        List<AvailabilityWindow> source = override != null && !override.isEmpty() ? override
                : availabilities(p).stream().filter(w -> w.weekday() == weekday).toList();
        for (AvailabilityWindow w : source) {
            validate(w);
        }
        if (source.isEmpty()) {
            throw ApiException.badRequest("NO_AVAILABILITY", "공부할 수 있는 시간을 먼저 입력해 주세요.");
        }
        List<Window> windows = source.stream().map(w -> new Window(w.start(), w.end())).toList();
        List<StudyPlan> todo = plans.findByStudentIdAndPlanDateAndDeletedAtIsNullOrderByIdAsc(me, date).stream()
                .filter(x -> x.getStatus() != PlanStatus.DONE && x.getStatus() != PlanStatus.SKIPPED).toList();
        Map<Long, Integer> done = new HashMap<>();
        for (StudyPlan x : todo) {
            done.put(x.getId(), planService.view(x, Map.of()).completedAmount());
        }
        int[] lb = etas.blockAndBreak(me);
        Map<Long, Eta> e = etas.etas(me, todo, done);
        List<Task> tasks = new ArrayList<>();
        for (StudyPlan x : todo) {
            Eta eta = e.get(x.getId());
            long minutes = eta != null && eta.seconds() != null ? Math.max(1, (eta.seconds() + 59) / 60)
                    : x.getExpectedMinutes() != null ? x.getExpectedMinutes() : lb[0];
            tasks.add(new Task(x.getId(), x.getSubjectId(), x.getTitle(), x.getDifficulty() == null ? 2 : x.getDifficulty(), minutes));
        }
        TendencyService.Tendency t = tendencies.tendency(me, date);
        Map<Integer, Double> hourTendency = new HashMap<>();
        for (TendencyHour h : t.hours().values()) {
            hourTendency.put(h.hour(), h.value());
        }
        List<Block> blocks = LearningRules.routine(date, StudyMetrics.ZONE, windows, tasks, hourTendency,
                t.overall() == null ? 0.5 : t.overall(), lb[0], lb[1]);

        Instant now = clock.instant();
        List<Long> old = jdbc.queryForList("select id from nav_routines where student_id = ? and routine_date = ?", Long.class, me, date);
        for (Long id : old) {
            jdbc.update("delete from nav_routine_blocks where routine_id = ?", id);
            jdbc.update("delete from nav_routines where id = ?", id);
        }
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    insert into nav_routines (student_id, routine_date, generated_by, algorithm_version, created_at, updated_at)
                    values (?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, me);
            ps.setObject(2, date);
            ps.setString(3, "RULE");
            ps.setString(4, ALGORITHM_VERSION);
            ps.setObject(5, UtcTime.of(now));
            ps.setObject(6, UtcTime.of(now));
            return ps;
        }, kh);
        long routineId = kh.getKey().longValue();
        for (Block b : blocks) {
            jdbc.update("""
                    insert into nav_routine_blocks (routine_id, plan_id, subject_id, starts_at, ends_at, block_type, label, status)
                    values (?,?,?,?,?,?,?,'PLANNED')""", routineId, b.planId(), b.subjectId(), UtcTime.of(b.startsAt()),
                    UtcTime.of(b.endsAt()), b.type().name(), b.label());
        }
        return find(p, date).orElseThrow();
    }

    public RoutineView updateBlock(AuthPrincipal p, long blockId, BlockUpdateRequest req) {
        long me = LearningAccess.studentId(p);
        record BlockRow(long routineId, Instant start, Instant end, LocalDate date) {
        }
        List<BlockRow> rows = jdbc.query("""
                select b.routine_id, b.starts_at, b.ends_at, r.routine_date from nav_routine_blocks b
                join nav_routines r on r.id = b.routine_id where b.id = ? and r.student_id = ?""",
                (rs, i) -> new BlockRow(rs.getLong(1), UtcTime.read(rs, 2), UtcTime.read(rs, 3),
                        rs.getObject(4, LocalDate.class)), blockId, me);
        if (rows.isEmpty()) {
            throw ApiException.notFound("루틴 블록");
        }
        BlockRow row = rows.get(0);
        Instant start = req.startsAt() != null ? req.startsAt() : row.start();
        Instant end = req.endsAt() != null ? req.endsAt() : row.end();
        if (!end.isAfter(start)) {
            throw ApiException.badRequest("INVALID_BLOCK_TIME", "끝 시각은 시작 시각보다 늦어야 합니다.");
        }
        if (req.status() != null && !BLOCK_STATUSES.contains(req.status())) {
            throw ApiException.badRequest("INVALID_BLOCK_STATUS", "상태는 PLANNED·DONE·SKIPPED 중 하나입니다.");
        }
        jdbc.update("update nav_routine_blocks set starts_at = ?, ends_at = ?, status = coalesce(?, status) where id = ?",
                UtcTime.of(start), UtcTime.of(end), req.status(), blockId);
        jdbc.update("update nav_routines set generated_by = 'EDITED', updated_at = ? where id = ?",
                UtcTime.of(clock.instant()), row.routineId());
        return find(p, row.date()).orElseThrow();
    }

    // ---- 휴식 제안 응답 ----

    public void recordBreakDecision(AuthPrincipal p, BreakDecisionRequest req) {
        long me = LearningAccess.studentId(p);
        sessions.findByIdAndStudentId(req.sessionId(), me).orElseThrow(() -> ApiException.notFound("학습 세션"));
        if (!Set.of("TIME", "DROP").contains(req.trigger()) || !Set.of("ACCEPTED", "SKIPPED").contains(req.decision())) {
            throw ApiException.badRequest("INVALID_DECISION", "trigger 는 TIME·DROP, decision 은 ACCEPTED·SKIPPED 입니다.");
        }
        java.time.LocalDateTime now = UtcTime.of(clock.instant());
        jdbc.update("""
                insert into nav_break_suggestions (session_id, suggested_at, trigger_type, decision, decided_at)
                values (?,?,?,?,?)""", req.sessionId(), now, req.trigger(), req.decision(), now);
    }

    @Transactional(readOnly = true)
    public Instant lastDecisionAt(long sessionId) {
        List<Instant> ts = jdbc.query("select max(decided_at) from nav_break_suggestions where session_id = ?",
                (rs, i) -> UtcTime.read(rs, 1), sessionId);
        return ts.isEmpty() ? null : ts.get(0);
    }
}
