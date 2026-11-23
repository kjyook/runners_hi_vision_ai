package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.DayStatsService.DayStats;
import com.runnershigh.supervisor.learning.LearningRules.Eta;
import com.runnershigh.supervisor.learning.LearningRules.PaceSample;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 학습 속도·예상 완료시간·개인 블록 길이(SPEC-016 WI-06, 데이터·알고리즘 설계 §6.2·§7.1).
 * 진도 구간의 시간은 벽시계가 아니라 그 계획 세션의 순공시간(휴식 제외)이다.
 */
@Service
@Transactional
public class EtaService {

    static final Duration HISTORY = Duration.ofDays(30);
    static final int BLOCK_HISTORY_DAYS = 14;

    private final ProgressEventRepository progress;
    private final StudyPlanRepository plans;
    private final StudySessionRepository sessions;
    private final StudyBreakRepository breaks;
    private final DayStatsService days;
    private final Clock clock;
    /** 학생·날짜별 블록 길이(지난 날짜만 쓰므로 하루 동안 바뀌지 않음) */
    private final java.util.concurrent.ConcurrentHashMap<String, int[]> blockCache = new java.util.concurrent.ConcurrentHashMap<>();

    public EtaService(ProgressEventRepository progress, StudyPlanRepository plans, StudySessionRepository sessions,
                      StudyBreakRepository breaks, DayStatsService days, Clock clock) {
        this.progress = progress;
        this.plans = plans;
        this.sessions = sessions;
        this.breaks = breaks;
        this.days = days;
        this.clock = clock;
    }

    /** 계획별 예상 순공시간 */
    public Map<Long, Eta> etas(long me, List<StudyPlan> targets, Map<Long, Integer> completed) {
        Instant now = clock.instant();
        List<PaceSample> samples = samples(me, now);
        Map<Long, Eta> out = new LinkedHashMap<>();
        for (StudyPlan p : targets) {
            out.put(p.getId(), LearningRules.eta(p.getId(), p.getSubjectId(), p.getUnit() == null ? null : p.getUnit().name(),
                    p.getTargetAmount(), completed.getOrDefault(p.getId(), 0), p.getExpectedMinutes(), samples, now));
        }
        return out;
    }

    /** 최근 30일 진도 구간 */
    List<PaceSample> samples(long me, Instant now) {
        Instant from = now.minus(HISTORY);
        List<ProgressEvent> events = progress.findByStudentIdAndRecordedAtGreaterThanEqualOrderByRecordedAtAscIdAsc(me, from);
        if (events.isEmpty()) {
            return List.of();
        }
        Map<Long, List<ProgressEvent>> byPlan = new LinkedHashMap<>();
        for (ProgressEvent e : events) {
            byPlan.computeIfAbsent(e.getPlanId(), k -> new ArrayList<>()).add(e);
        }
        Map<Long, StudyPlan> info = new HashMap<>();
        for (StudyPlan p : plans.findByIdIn(byPlan.keySet())) {
            info.put(p.getId(), p);
        }
        List<StudySession> ss = sessions.findOverlapping(me, from.minus(Duration.ofDays(1)), now);
        Map<Long, List<StudyBreak>> bs = new HashMap<>();
        if (!ss.isEmpty()) {
            for (StudyBreak b : breaks.findBySessionIdInOrderByStartedAtAsc(ss.stream().map(StudySession::getId).toList())) {
                bs.computeIfAbsent(b.getSessionId(), k -> new ArrayList<>()).add(b);
            }
        }
        List<PaceSample> out = new ArrayList<>();
        for (Map.Entry<Long, List<ProgressEvent>> en : byPlan.entrySet()) {
            StudyPlan plan = info.get(en.getKey());
            if (plan == null) {
                continue;
            }
            List<StudySession> mine = ss.stream().filter(s -> en.getKey().equals(s.getPlanId())).toList();
            Instant prevAt = mine.stream().map(StudySession::getStartedAt).min(Instant::compareTo).orElse(null);
            int prevAmount = 0;
            for (ProgressEvent e : en.getValue()) {
                if (prevAt != null && e.getRecordedAt().isAfter(prevAt)) {
                    long net = netSeconds(mine, bs, prevAt, e.getRecordedAt(), now);
                    out.add(new PaceSample(plan.getId(), plan.getSubjectId(), plan.getUnit() == null ? null : plan.getUnit().name(),
                            e.getCompletedAmount() - prevAmount, net, e.getRecordedAt()));
                }
                prevAt = e.getRecordedAt();
                prevAmount = e.getCompletedAmount();
            }
        }
        return out;
    }

    static long netSeconds(List<StudySession> ss, Map<Long, List<StudyBreak>> bs, Instant a, Instant b, Instant now) {
        long total = 0;
        for (StudySession s : ss) {
            Instant end = s.getEndedAt() == null ? now : s.getEndedAt();
            long st = StudyMetrics.overlapSeconds(s.getStartedAt(), end, a, b);
            if (st == 0) {
                continue;
            }
            long br = 0;
            for (StudyBreak x : bs.getOrDefault(s.getId(), List.of())) {
                Instant xe = x.getEndedAt() == null ? now : x.getEndedAt();
                Instant xs = x.getStartedAt().isBefore(s.getStartedAt()) ? s.getStartedAt() : x.getStartedAt();
                xe = xe.isAfter(end) ? end : xe;
                br += StudyMetrics.overlapSeconds(xs, xe, a, b);
            }
            total += Math.max(0, st - br);
        }
        return total;
    }

    /** [L, B] 분: 최근 14일 하루 최장 연속 몰입으로 정한다(3일 미만이면 50·8) */
    public int[] blockAndBreak(long me) {
        LocalDate today = LocalDate.now(clock.withZone(StudyMetrics.ZONE));
        String key = me + ":" + today;
        int[] cached = blockCache.get(key);
        if (cached != null) {
            return cached;
        }
        List<Long> streaks = new ArrayList<>();
        for (DayStats d : days.summaries(me, today.minusDays(BLOCK_HISTORY_DAYS), today.minusDays(1))) {
            streaks.add(d.longestStreakSeconds());
        }
        int l = LearningRules.blockMinutes(streaks);
        int[] out = {l, LearningRules.breakMinutes(l)};
        if (blockCache.size() > 10_000) {
            blockCache.clear();
        }
        blockCache.put(key, out);
        return out;
    }
}
