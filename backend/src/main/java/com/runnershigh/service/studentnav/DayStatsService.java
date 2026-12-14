package com.runnershigh.service.studentnav;

import com.runnershigh.service.observations.StudentNavIntervalReader.IncompleteHistory;
import com.runnershigh.service.studentnav.NavFrameSource.Frames;
import com.runnershigh.service.studentnav.NavModels.SessionSpan;
import com.runnershigh.service.studentnav.NavModels.Span;
import com.runnershigh.service.supervision.metrics.FocusMetrics;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Cell;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.FocusMetrics.FrameState;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import com.runnershigh.service.supervision.metrics.StudyMetrics.Counts;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 학생 하루 집계(SPEC-017 WI-07·08 이식, SPEC-018-WI-04). 공부·순공·휴식은 팀 학습 세션(시작·일시정지·종료)에서,
 * AI 추정 지표는 팀 15분 구간의 관찰별 값에서 서울 시간별로 만든다. 시간대별 몰입도는 5분 칸·3분류(Q-01).
 * <p>
 * 확정된 지난 날짜(학습일 끝 + 3시간, 팀 02시 보완 이후)는 rhv_nav_focus_day 에 저장해 다시 쓴다(90일, Q-06).
 */
@Service
@Transactional
public class DayStatsService {

    static final Duration STABLE_AFTER = Duration.ofHours(3);
    static final Duration CELL = Duration.ofMinutes(5);
    private enum Observations { NONE, LIVE, COMPLETE }

    public record HourStats(int hour, Counts counts, long focusedSeconds, long observedSeconds, long studySeconds, long netSeconds,
                            long cameraNetSeconds, Map<FrameState, Long> stateSeconds, List<Cell> cells) {
    }

    public record SubjectStats(String subjectId, long studySeconds, long netSeconds, long cameraNetSeconds, Counts counts) {
    }

    public record FocusTotals(Counts counts, long focusedSeconds, long cameraNetSeconds) {}

    public record DayStats(LocalDate date, List<HourStats> hours, long longestStreakSeconds, int absenceCount, long breakSeconds,
                           List<SubjectStats> subjects, Map<String, Long> studyByType, List<Long> sessionLongestStreaks,
                           boolean detailed, Duration cadence, Instant dataAsOf, boolean detailExpired, FocusTotals retained) {
        DayStats withoutDetail() {
            var studyHours = hours.stream().map(h -> new HourStats(h.hour(), Counts.EMPTY, 0, 0,
                    h.studySeconds(), h.netSeconds(), 0, null, null)).toList();
            return new DayStats(date, studyHours, longestStreakSeconds, absenceCount, breakSeconds,
                    subjects, studyByType, sessionLongestStreaks, false, cadence, dataAsOf, true, totals());
        }

        FocusTotals totals() {
            return retained == null ? new FocusTotals(counts(), focusedSeconds(), cameraNetSeconds()) : retained;
        }

        public long studySeconds() {
            return hours.stream().mapToLong(HourStats::studySeconds).sum();
        }

        public long netSeconds() {
            return hours.stream().mapToLong(HourStats::netSeconds).sum();
        }

        public long cameraNetSeconds() {
            if (retained != null) return retained.cameraNetSeconds();
            return hours.stream().mapToLong(HourStats::cameraNetSeconds).sum();
        }

        public Counts counts() {
            if (retained != null) return retained.counts();
            Counts c = Counts.EMPTY;
            for (HourStats h : hours) c = c.plus(h.counts());
            return c;
        }

        public long focusedSeconds() {
            if (retained != null) return retained.focusedSeconds();
            return hours.stream().mapToLong(HourStats::focusedSeconds).sum();
        }

        public Map<FrameState, Long> stateSeconds() {
            Map<FrameState, Long> out = new EnumMap<>(FrameState.class);
            for (FrameState s : FrameState.values()) out.put(s, 0L);
            for (HourStats h : hours) if (h.stateSeconds() != null) h.stateSeconds().forEach((k, v) -> out.merge(k, v, Long::sum));
            return out;
        }
    }

    private final NavRepository repo;
    private final NavFrameSource frames;
    private final Clock clock;

    public DayStatsService(NavRepository repo, NavFrameSource frames, Clock clock) {
        this.repo = repo;
        this.frames = frames;
        this.clock = clock;
    }

    /** 자세한 하루(시간별 상태 시간·5분 칸). 만료 뒤에는 보관된 요약만 공개한다. */
    public DayStats detailed(String f, String s, LocalDate date) {
        repo.lockFacilityForDayStats(f);
        Instant now = clock.instant();
        if (detailExpired(f, s, date, now)) return expiredSummary(f, s, date, now);
        DayStats d = compute(f, s, date, true, Observations.LIVE, now);
        maybeStore(f, s, d, now);
        return d;
    }

    /** 요약 하루(주간·월간·경향). 확정된 날은 캐시한다. */
    public DayStats summary(String f, String s, LocalDate date) {
        repo.lockFacilityForDayStats(f);
        Instant now = clock.instant();
        if (detailExpired(f, s, date, now)) return expiredSummary(f, s, date, now);
        Instant stableAt = StudyMetrics.dayRange(date)[1].plus(STABLE_AFTER);
        if (now.isBefore(stableAt)) return compute(f, s, date, false, Observations.LIVE, now);
        var cached = repo.cachedDay(f, s, date).filter(day -> !day.computedAt().isBefore(stableAt));
        if (cached.isPresent() && !cached.get().archived()) return loadSummary(f, s, date, cached.get(), now);
        DayStats full = compute(f, s, date, false, Observations.LIVE, now);
        if (cached.isEmpty()) maybeStore(f, s, full, now);
        return full;
    }

    private boolean detailExpired(String f, String s, LocalDate date, Instant now) {
        if (NavFrameSource.expired(date, now)) return true;
        return NavFrameSource.expired(date.minusDays(1), now)
                && (repo.cachedDay(f, s, date).map(NavRepository.FocusDay::archived).orElse(false)
                        || frames.overnight(f, s, date));
    }

    private DayStats expiredSummary(String f, String s, LocalDate date, Instant now) {
        if (NavFrameSource.summaryExpired(date, now)) return compute(f, s, date, false, Observations.NONE, now).withoutDetail();
        var cached = repo.cachedDay(f, s, date);
        if (cached.isPresent() && cached.get().archived()) return loadRetained(f, s, date, cached.get(), now);
        // Serve the full summary while cleanup is pending. Data from an interrupted, older cleanup is incomplete.
        boolean complete = !frames.incomplete(f, s, date)
                && (!frames.overnight(f, s, date) || !frames.incomplete(f, s, date.minusDays(1)));
        DayStats current;
        try {
            current = compute(f, s, date, false, complete ? Observations.COMPLETE : Observations.NONE, now);
        } catch (IncompleteHistory incomplete) {
            current = compute(f, s, date, false, Observations.NONE, now);
        }
        if (current.dataAsOf() != null || cached.isEmpty()) return current.withoutDetail();
        return loadRetained(f, s, date, cached.get(), now);
    }

    private DayStats loadSummary(String f, String s, LocalDate date, NavRepository.FocusDay day, Instant now) {
        DayStats sessionsOnly = compute(f, s, date, false, Observations.NONE, now);
        Map<Integer, long[]> hourly = repo.cachedHours(f, s, date);
        List<HourStats> hours = new ArrayList<>();
        for (HourStats h : sessionsOnly.hours()) {
            long[] c = hourly.getOrDefault(h.hour(), new long[10]);
            hours.add(new HourStats(h.hour(), new Counts(c[0], c[1], c[2], c[3], c[4]), c[5], c[6], h.studySeconds(), h.netSeconds(),
                    c[9], null, null));
        }
        return new DayStats(date, hours, day.longestStreak(), day.absences(), sessionsOnly.breakSeconds(),
                sessionsOnly.subjects(), sessionsOnly.studyByType(), sessionsOnly.sessionLongestStreaks(), false,
                Duration.ofMillis(day.cadenceMs()), day.sourceAsOf(), sessionsOnly.detailExpired(), null);
    }

    private DayStats loadRetained(String f, String s, LocalDate date, NavRepository.FocusDay day, Instant now) {
        DayStats sessionsOnly = compute(f, s, date, false, Observations.NONE, now);
        FocusTotals totals = day.archived() ? day.retained() : repo.legacyTotals(f, s, date);
        return new DayStats(date, sessionsOnly.hours(), day.longestStreak(), day.absences(), sessionsOnly.breakSeconds(),
                sessionsOnly.subjects(), sessionsOnly.studyByType(), sessionsOnly.sessionLongestStreaks(), false,
                Duration.ofMillis(day.cadenceMs()), day.sourceAsOf(), true, totals);
    }

    /** The retention caller holds the facility lock and rolls back a failed archive to its phase savepoint. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = RuntimeException.class)
    public void archive(String f, String s, LocalDate date, LocalDate expiringSourceDate, Instant now) {
        if (!repo.lockUnarchivedDay(f, s, date, now)) {
            repo.deleteCachedHours(f, s, date);
            return;
        }
        DayStats d = completeArchive(f, s, date, expiringSourceDate, now);
        if (d != null && d.dataAsOf() != null) {
            repo.storeDay(f, s, date, d.longestStreakSeconds(), d.absenceCount(), d.cadence().toMillis(), now);
            repo.markArchived(f, s, date, d.totals(), d.dataAsOf());
        } else {
            // A previously purged, corrupt or oversized source cannot replace a compatible legacy summary.
            repo.markArchived(f, s, date, repo.legacyTotals(f, s, date), null);
        }
        repo.deleteCachedHours(f, s, date);
    }

    private DayStats completeArchive(String f, String s, LocalDate date, LocalDate expiringSourceDate, Instant now) {
        if (frames.incomplete(f, s, date) || (!date.equals(expiringSourceDate) && frames.incomplete(f, s, expiringSourceDate))
                || (frames.overnight(f, s, date) && frames.incomplete(f, s, date.minusDays(1)))) return null;
        try {
            return compute(f, s, date, false, Observations.COMPLETE, now);
        } catch (IncompleteHistory incomplete) {
            return null;
        }
    }

    public List<DayStats> summaries(String f, String s, LocalDate from, LocalDate toInclusive) {
        List<DayStats> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(toInclusive); d = d.plusDays(1)) out.add(summary(f, s, d));
        return out;
    }

    /** 과목별 AI 지표가 필요한 월간용: 원천에서 계산(관찰 상세가 남아 있는 30일까지) */
    public DayStats withSubjects(String f, String s, LocalDate date) {
        repo.lockFacilityForDayStats(f);
        Instant now = clock.instant();
        if (detailExpired(f, s, date, now)) return expiredSummary(f, s, date, now);
        DayStats d = compute(f, s, date, false, Observations.LIVE, now);
        maybeStore(f, s, d, now);
        return d;
    }

    // ------------------------------------------------------------------ 계산

    private DayStats compute(String f, String s, LocalDate date, boolean detailed, Observations observations, Instant now) {
        Instant[] r = StudyMetrics.dayRange(date);
        Instant end = now.isBefore(r[1]) ? now : r[1];
        long[] study = new long[24], net = new long[24], camNet = new long[24];
        long breakTotal = 0;
        Map<String, long[]> subj = new LinkedHashMap<>();
        Map<String, Long> byType = new LinkedHashMap<>();
        List<SessionSpan> ss = end.isAfter(r[0]) ? repo.sessions(f, s, r[0], end, now) : List.of();
        Frames fr = observations != Observations.NONE && !ss.isEmpty()
                ? frames.frames(f, s, date.minusDays(1), date, observations == Observations.COMPLETE)
                : new Frames(Map.of(), Duration.ofSeconds(20), null);
        Duration maxGap = NavFrameSource.maxGap(fr.cadence());
        Map<String, List<Frame>> perSession = new LinkedHashMap<>();
        for (SessionSpan x : ss) {
            Instant from = x.startedAt().isBefore(r[0]) ? r[0] : x.startedAt();
            Instant to = x.end(now).isAfter(end) ? end : x.end(now);
            if (!to.isAfter(from)) continue;
            List<Frame> mine = SessionService.sessionFrames(x, fr.of(x.sessionId()), x.startedAt(), x.end(now));
            boolean camera = !mine.isEmpty();
            if (camera) perSession.put(x.sessionId(), mine);
            long[] acc = subj.computeIfAbsent(x.subjectId() == null ? "" : x.subjectId(), k -> new long[3]);
            for (int h = 0; h < 24; h++) {
                Instant hs = r[0].plus(Duration.ofHours(h)), he = hs.plus(Duration.ofHours(1));
                long st = StudyMetrics.overlapSeconds(from, to, hs, he);
                if (st == 0) continue;
                long b = 0;
                for (Span p : x.pauses()) {
                    Instant a = p.from().isBefore(from) ? from : p.from();
                    Instant z = p.to().isAfter(to) ? to : p.to();
                    b += StudyMetrics.overlapSeconds(a, z, hs, he);
                }
                b = Math.min(b, st);
                study[h] += st;
                net[h] += st - b;
                breakTotal += b;
                acc[0] += st;
                acc[1] += st - b;
                if (camera) {
                    camNet[h] += st - b;
                    acc[2] += st - b;
                }
                byType.merge(x.sessionType(), st, Long::sum);
            }
        }
        List<Frame> inDay = new ArrayList<>();
        List<List<Frame>> sessionLists = new ArrayList<>();
        List<Long> sessionStreaks = new ArrayList<>();
        Map<String, Counts> subjCounts = new LinkedHashMap<>();
        int absences = 0;
        for (SessionSpan x : ss) {
            List<Frame> all = perSession.get(x.sessionId());
            if (all == null) continue;
            List<Frame> mine = all.stream().filter(fm -> !fm.at().isBefore(r[0]) && fm.at().isBefore(r[1])).toList();
            sessionLists.add(mine);
            inDay.addAll(mine);
            sessionStreaks.add(FocusMetrics.longestStreakSeconds(mine, maxGap));
            subjCounts.merge(x.subjectId() == null ? "" : x.subjectId(), StudyMetrics.count(mine), Counts::plus);
            absences += FocusMetrics.absenceCount(NavFrames.absenceEpisodes(mine, maxGap), SessionService.ABSENCE_COUNT_AFTER);
        }
        inDay.sort((a, b) -> a.at().compareTo(b.at()));
        List<HourStats> hours = new ArrayList<>();
        int fi = 0;
        for (int h = 0; h < 24; h++) {
            Instant hs = r[0].plus(Duration.ofHours(h)), he = hs.plus(Duration.ofHours(1));
            List<Frame> inHour = new ArrayList<>();
            while (fi < inDay.size() && inDay.get(fi).at().isBefore(he)) inHour.add(inDay.get(fi++));
            Map<FrameState, Long> sec = StudyMetrics.totalStateSeconds(sessionLists, hs, he, maxGap);
            long observed = sec.values().stream().mapToLong(Long::longValue).sum();
            hours.add(new HourStats(h, StudyMetrics.count(inHour), sec.get(FrameState.FOCUSED), observed, study[h], net[h], camNet[h],
                    detailed ? sec : null, detailed ? StudyMetrics.groupedCells(inHour, hs, CELL, 12) : null));
        }
        List<SubjectStats> subjects = new ArrayList<>();
        subj.forEach((k, v) -> subjects.add(new SubjectStats(k.isEmpty() ? null : k, v[0], v[1], v[2],
                subjCounts.getOrDefault(k, Counts.EMPTY))));
        return new DayStats(date, hours, StudyMetrics.longestStreakSeconds(sessionLists, maxGap), absences, breakTotal, subjects,
                byType, sessionStreaks, detailed, fr.cadence(), fr.dataAsOf(), NavFrameSource.expired(date, now), null);
    }

    private void maybeStore(String f, String s, DayStats d, Instant now) {
        Instant stableAt = StudyMetrics.dayRange(d.date())[1].plus(STABLE_AFTER);
        if (now.isBefore(stableAt) || d.detailExpired() || !repo.lockUnarchivedDay(f, s, d.date(), now)) return;
        storeSummary(f, s, d, now);
    }

    private void storeSummary(String f, String s, DayStats d, Instant now) {
        Map<Integer, long[]> hours = new LinkedHashMap<>();
        for (HourStats h : d.hours()) {
            Counts c = h.counts();
            hours.put(h.hour(), new long[] {c.focused(), c.lyingDown(), c.phoneUsage(), c.absence(), c.undetermined(),
                    h.focusedSeconds(), h.observedSeconds(), h.studySeconds(), h.netSeconds(), h.cameraNetSeconds(), now.toEpochMilli()});
        }
        repo.storeHours(f, s, d.date(), hours);
        repo.storeDay(f, s, d.date(), d.longestStreakSeconds(), d.absenceCount(), d.cadence().toMillis(), now);
    }
}
