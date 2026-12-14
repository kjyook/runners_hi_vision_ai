package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.LearningRules.Block;
import com.runnershigh.service.studentnav.LearningRules.Eta;
import com.runnershigh.service.studentnav.LearningRules.Task;
import com.runnershigh.service.studentnav.LearningRules.Window;
import com.runnershigh.service.studentnav.NavModels.Plan;
import com.runnershigh.service.studentnav.NavRepository.RoutineBlock;
import com.runnershigh.service.studentnav.NavViews.AvailabilityWindow;
import com.runnershigh.service.studentnav.NavViews.RoutineBlockView;
import com.runnershigh.service.studentnav.NavViews.RoutineView;
import com.runnershigh.service.studentnav.NavViews.TendencyHour;
import com.runnershigh.service.studentnav.StudentNavAccess.Me;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 공부 가능 시간·오늘의 루틴·휴식 제안 응답 기록. 루틴은 결정적 규칙 초안이며 학생이 고치면 EDITED. */
@Service
@Transactional
public class RoutineService {
    static final String ALGORITHM_VERSION = "rule-v1";
    static final Set<String> BLOCK_STATUSES = Set.of("PLANNED", "DONE", "SKIPPED");

    private final NavRepository repo;
    private final EtaService etas;
    private final TendencyService tendencies;
    private final Clock clock;

    public RoutineService(NavRepository repo, EtaService etas, TendencyService tendencies, Clock clock) {
        this.repo = repo;
        this.etas = etas;
        this.tendencies = tendencies;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<AvailabilityWindow> availabilities(Me me) {
        return repo.availabilities(me.facilityId(), me.studentId()).stream()
                .map(w -> new AvailabilityWindow((Integer) w[0], (LocalTime) w[1], (LocalTime) w[2])).toList();
    }

    @SuppressWarnings("unchecked")
    static List<AvailabilityWindow> parseWindows(Object raw) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list) || list.size() > 50) throw NavException.bad("too_many_windows", "가능 시간은 50개까지 저장할 수 있습니다.");
        List<AvailabilityWindow> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) throw NavException.bad("invalid_window", "가능 시간 형식이 잘못되었습니다.");
            Map<String, Object> w = NavInput.body((Map<String, Object>) m, Set.of("weekday", "start", "end"));
            Integer day = NavInput.integer(w, "weekday", 1, 7);
            LocalTime start = NavInput.time(w.get("start"), "start"), end = NavInput.time(w.get("end"), "end");
            if (day == null || !end.isAfter(start)) throw NavException.bad("invalid_window", "요일(1~7)과 시작·끝 시각(시작 < 끝)이 필요합니다.");
            out.add(new AvailabilityWindow(day, start, end));
        }
        return out;
    }

    public List<AvailabilityWindow> replaceAvailabilities(Me me, Map<String, Object> raw) {
        Map<String, Object> b = NavInput.body(raw, Set.of("windows"));
        List<AvailabilityWindow> ws = parseWindows(b.get("windows"));
        if (ws.stream().anyMatch(w -> !w.end().withNano(0).isAfter(w.start().withNano(0)))) {
            throw NavException.bad("invalid_window", "시작과 끝은 초 단위에서 서로 달라야 합니다.");
        }
        repo.replaceAvailabilities(me.facilityId(), me.studentId(), ws.stream().map(w -> new Object[] {w.weekday(), w.start(), w.end()}).toList());
        return availabilities(me);
    }

    @Transactional(readOnly = true)
    public Optional<RoutineView> find(Me me, LocalDate date) {
        return repo.routine(me.facilityId(), me.studentId(), date).map(routine -> {
            Map<String, String> subjects = repo.subjectNames(me.facilityId());
            Map<String, String> titles = new HashMap<>();
            for (Plan p : repo.plans(me.facilityId(), me.studentId(), date, date)) titles.put(p.planId(), p.title());
            List<RoutineBlockView> blocks = routine.blocks().stream().map(b -> new RoutineBlockView(b.id(), b.planId(),
                    b.planId() == null ? null : titles.get(b.planId()), b.subjectId(),
                    b.subjectId() == null ? null : subjects.get(b.subjectId()),
                    Instant.ofEpochMilli(b.startMs()), Instant.ofEpochMilli(b.endMs()), b.type(), b.label(), b.status()))
                    .toList();
            return new RoutineView(routine.id(), date, routine.generatedBy(), routine.algorithmVersion(), blocks);
        });
    }

    /** 규칙으로 새로 만든다(같은 날짜 루틴은 바꿔 쓴다). windows 가 없으면 그 요일의 가능 시간 */
    public RoutineView generate(Me me, LocalDate date, Map<String, Object> raw) {
        List<AvailabilityWindow> override = raw == null ? List.of() : parseWindows(NavInput.body(raw, Set.of("windows")).get("windows"));
        int weekday = date.getDayOfWeek().getValue();
        List<AvailabilityWindow> source = !override.isEmpty() ? override
                : availabilities(me).stream().filter(w -> w.weekday() == weekday).toList();
        if (source.isEmpty()) throw NavException.bad("no_availability", "공부할 수 있는 시간을 먼저 입력해 주세요.");
        String f = me.facilityId(), s = me.studentId();
        List<Plan> todo = repo.plans(f, s, date, date).stream().filter(p -> !"DONE".equals(p.status()) && !"SKIPPED".equals(p.status())).toList();
        Map<String, Integer> done = repo.lastCompleted(todo.stream().map(Plan::planId).toList());
        int[] lb = etas.blockAndBreak(f, s);
        Map<String, Eta> e = etas.etas(f, s, todo, done);
        List<Task> tasks = new ArrayList<>();
        for (Plan p : todo) {
            Eta eta = e.get(p.planId());
            long minutes = eta != null && eta.seconds() != null ? Math.max(1, (eta.seconds() + 59) / 60)
                    : p.expectedMinutes() != null ? p.expectedMinutes() : lb[0];
            tasks.add(new Task(p.planId(), p.subjectId(), p.title(), p.difficulty() == null ? 2 : p.difficulty(), minutes));
        }
        TendencyService.Tendency t = tendencies.tendency(f, s, date);
        Map<Integer, Double> hourTendency = new HashMap<>();
        for (TendencyHour h : t.hours().values()) hourTendency.put(h.hour(), h.value());
        List<Block> blocks = LearningRules.routine(date, StudyMetrics.ZONE, source.stream().map(w -> new Window(w.start(), w.end())).toList(),
                tasks, hourTendency, t.overall() == null ? 0.5 : t.overall(), lb[0], lb[1]);
        Instant now = clock.instant();
        List<RoutineBlock> saved = blocks.stream().map(b -> new RoutineBlock(NavIds.next("block"), b.planId(), b.subjectId(),
                b.startsAt().toEpochMilli(), b.endsAt().toEpochMilli(), b.type().name(), b.label(), "PLANNED")).toList();
        repo.putRoutine(f, s, date, NavIds.next("routine"), ALGORITHM_VERSION, saved, now);
        return find(me, date).orElseThrow();
    }

    public RoutineView updateBlock(Me me, String blockId, Map<String, Object> raw) {
        Map<String, Object> b = NavInput.body(raw, Set.of("startsAt", "endsAt", "status"));
        if (blockId == null || !NavInput.ID.matcher(blockId).matches()) throw NavException.notFound("루틴 블록");
        String f = me.facilityId(), s = me.studentId();
        var routine = repo.lockRoutineByBlock(f, s, blockId).orElseThrow(() -> NavException.notFound("루틴 블록"));
        var block = routine.blocks().stream().filter(saved -> saved.id().equals(blockId)).findFirst().orElseThrow();
        Instant start = b.get("startsAt") != null ? NavInput.instant(b.get("startsAt"), "startsAt") : Instant.ofEpochMilli(block.startMs());
        Instant end = b.get("endsAt") != null ? NavInput.instant(b.get("endsAt"), "endsAt") : Instant.ofEpochMilli(block.endMs());
        if (!end.truncatedTo(ChronoUnit.MILLIS).isAfter(start.truncatedTo(ChronoUnit.MILLIS))) {
            throw NavException.bad("invalid_block_time", "끝 시각은 시작 시각보다 늦어야 합니다.");
        }
        String status = NavInput.member(b, "status", BLOCK_STATUSES);
        var edited = new RoutineBlock(block.id(), block.planId(), block.subjectId(), start.toEpochMilli(), end.toEpochMilli(),
                block.type(), block.label(), status == null ? block.status() : status);
        var blocks = routine.blocks().stream().map(saved -> saved.id().equals(blockId) ? edited : saved).toList();
        repo.updateRoutineBlocks(f, s, routine, blocks, clock.instant());
        return find(me, routine.date()).orElseThrow();
    }

    public void recordBreakDecision(Me me, Map<String, Object> raw) {
        Map<String, Object> b = NavInput.body(raw, Set.of("sessionId", "trigger", "decision"));
        String sessionId = NavInput.id(b, "sessionId");
        if (sessionId == null || !repo.ownsSession(me.facilityId(), me.studentId(), sessionId)) throw NavException.notFound("학습 세션");
        String trigger = NavInput.member(b, "trigger", Set.of("TIME", "DROP"));
        String decision = NavInput.member(b, "decision", Set.of("ACCEPTED", "SKIPPED"));
        if (trigger == null || decision == null) throw NavException.bad("invalid_decision", "trigger 는 TIME·DROP, decision 은 ACCEPTED·SKIPPED 입니다.");
        repo.insertSuggestion(me.facilityId(), me.studentId(), sessionId, trigger, decision, clock.instant());
    }
}
