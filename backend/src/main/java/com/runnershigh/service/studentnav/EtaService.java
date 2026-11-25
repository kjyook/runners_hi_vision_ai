package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.DayStatsService.DayStats;
import com.runnershigh.service.studentnav.LearningRules.Eta;
import com.runnershigh.service.studentnav.LearningRules.PaceSample;
import com.runnershigh.service.studentnav.NavModels.Plan;
import com.runnershigh.service.studentnav.NavModels.Progress;
import com.runnershigh.service.studentnav.NavModels.SessionSpan;
import com.runnershigh.service.studentnav.NavModels.Span;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 학습 속도·예상 완료시간·개인 블록 길이. 진도 구간의 시간은 그 계획 세션의 순공시간(휴식 제외)이다. */
@Service
@Transactional
public class EtaService {
    static final Duration HISTORY = Duration.ofDays(30);
    static final int BLOCK_HISTORY_DAYS = 14;

    private final NavRepository repo;
    private final DayStatsService days;
    private final Clock clock;
    private final ConcurrentHashMap<String, int[]> blockCache = new ConcurrentHashMap<>();

    public EtaService(NavRepository repo, DayStatsService days, Clock clock) {
        this.repo = repo;
        this.days = days;
        this.clock = clock;
    }

    public Map<String, Eta> etas(String f, String s, List<Plan> targets, Map<String, Integer> completed) {
        Instant now = clock.instant();
        List<PaceSample> samples = samples(f, s, now);
        Map<String, Eta> out = new LinkedHashMap<>();
        for (Plan p : targets) {
            out.put(p.planId(), LearningRules.eta(p.planId(), p.subjectId(), p.unit(), p.targetAmount(),
                    completed.getOrDefault(p.planId(), 0), p.expectedMinutes(), samples, now));
        }
        return out;
    }

    List<PaceSample> samples(String f, String s, Instant now) {
        Instant from = now.minus(HISTORY);
        List<Progress> events = repo.progressSince(f, s, from);
        if (events.isEmpty()) return List.of();
        Map<String, List<Progress>> byPlan = new LinkedHashMap<>();
        for (Progress e : events) byPlan.computeIfAbsent(e.planId(), k -> new ArrayList<>()).add(e);
        Map<String, Plan> info = new HashMap<>();
        for (Plan p : repo.plansById(f, s, byPlan.keySet())) info.put(p.planId(), p);
        List<SessionSpan> ss = repo.sessions(f, s, from.minus(Duration.ofDays(1)), now, now);
        List<PaceSample> out = new ArrayList<>();
        for (Map.Entry<String, List<Progress>> en : byPlan.entrySet()) {
            Plan plan = info.get(en.getKey());
            if (plan == null) continue;
            List<SessionSpan> mine = ss.stream().filter(x -> en.getKey().equals(x.planId())).toList();
            Instant prevAt = mine.stream().map(SessionSpan::startedAt).min(Instant::compareTo).orElse(null);
            int prevAmount = 0;
            for (Progress e : en.getValue()) {
                if (prevAt != null && e.recordedAt().isAfter(prevAt)) {
                    out.add(new PaceSample(plan.planId(), plan.subjectId(), plan.unit(), e.completedAmount() - prevAmount,
                            netSeconds(mine, prevAt, e.recordedAt(), now), e.recordedAt()));
                }
                prevAt = e.recordedAt();
                prevAmount = e.completedAmount();
            }
        }
        return out;
    }

    static long netSeconds(List<SessionSpan> ss, Instant a, Instant b, Instant now) {
        long total = 0;
        for (SessionSpan x : ss) {
            Instant end = x.end(now);
            long st = StudyMetrics.overlapSeconds(x.startedAt(), end, a, b);
            if (st == 0) continue;
            long br = 0;
            for (Span p : x.pauses()) {
                Instant ps = p.from().isBefore(x.startedAt()) ? x.startedAt() : p.from();
                Instant pe = p.to().isAfter(end) ? end : p.to();
                br += StudyMetrics.overlapSeconds(ps, pe, a, b);
            }
            total += Math.max(0, st - br);
        }
        return total;
    }

    /** [L, B] 분: 최근 14일 하루 최장 연속 몰입으로 정한다(3일 미만이면 기본값) */
    public int[] blockAndBreak(String f, String s) {
        LocalDate today = LocalDate.now(clock.withZone(StudyMetrics.ZONE));
        String key = f + ":" + s + ":" + today;
        int[] cached = blockCache.get(key);
        if (cached != null) return cached;
        List<Long> streaks = new ArrayList<>();
        for (DayStats d : days.summaries(f, s, today.minusDays(BLOCK_HISTORY_DAYS), today.minusDays(1))) streaks.add(d.longestStreakSeconds());
        int l = LearningRules.blockMinutes(streaks);
        int[] out = {l, LearningRules.breakMinutes(l)};
        if (blockCache.size() > 10_000) blockCache.clear();
        blockCache.put(key, out);
        return out;
    }
}
