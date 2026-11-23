package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.learning.DayStatsService.DayStats;
import com.runnershigh.supervisor.learning.DayStatsService.HourStats;
import com.runnershigh.supervisor.learning.ReportViews.ForecastView;
import com.runnershigh.supervisor.learning.ReportViews.TendencyHour;
import com.runnershigh.supervisor.metrics.StudyMetrics;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 시간대별 과거 경향(SPEC-005, 데이터·알고리즘 설계 §6.1). 확률이 아니라 과거 관측의 축소 추정이다. */
@Service
@Transactional
public class TendencyService {

    static final int TENDENCY_DAYS = 28;

    private final DayStatsService days;
    private final Clock clock;

    public TendencyService(DayStatsService days, Clock clock) {
        this.days = days;
        this.clock = clock;
    }

    LocalDate today() {
        return LocalDate.now(clock.withZone(StudyMetrics.ZONE));
    }

    /** 대상 날짜와 같은 요일 유형(평일/주말)의 최근 28일 시간별 축소 추정 */
    public record Tendency(Double overall, Map<Integer, TendencyHour> hours) {
    }

    public Tendency tendency(long me, LocalDate target) {
        boolean weekend = isWeekend(target);
        long[] k = new long[24];
        long[] n = new long[24];
        int[] dayCount = new int[24];
        LocalDate first = target.minusDays(TENDENCY_DAYS);
        LocalDate last = target.minusDays(1);
        LocalDate today = today();
        if (last.isAfter(today)) {
            last = today;
        }
        for (LocalDate dte = first; !dte.isAfter(last); dte = dte.plusDays(1)) {
            if (isWeekend(dte) != weekend) {
                continue;
            }
            DayStats d = days.summary(me, dte);
            for (HourStats h : d.hours()) {
                k[h.hour()] += h.counts().focused();
                n[h.hour()] += h.counts().determinate();
                if (h.counts().determinate() > 0) {
                    dayCount[h.hour()]++;
                }
            }
        }
        long sk = 0;
        long sn = 0;
        for (int h = 0; h < 24; h++) {
            sk += k[h];
            sn += n[h];
        }
        if (sn == 0) {
            return new Tendency(null, Map.of());
        }
        double overall = (double) sk / sn;
        Map<Integer, TendencyHour> out = new LinkedHashMap<>();
        for (int h = 0; h < 24; h++) {
            if (LearningRules.tendencyVisible(dayCount[h], n[h])) {
                out.put(h, new TendencyHour(h, LearningRules.shrink(k[h], n[h], overall, LearningRules.TENDENCY_ALPHA),
                        n[h], dayCount[h]));
            }
        }
        return new Tendency(overall, out);
    }

    ForecastView forecast(long me, LocalDate target) {
        Tendency t = tendency(me, target);
        List<TendencyHour> hours = new ArrayList<>(t.hours().values());
        TendencyHour best = hours.stream().max(Comparator.comparingDouble(TendencyHour::value)
                .thenComparing(TendencyHour::hour, Comparator.reverseOrder())).orElse(null);
        TendencyHour worst = hours.size() < 2 ? null : hours.stream().min(Comparator.comparingDouble(TendencyHour::value)
                .thenComparing(TendencyHour::hour)).orElse(null);
        return new ForecastView(target, t.overall(), hours, best, worst,
                (isWeekend(target) ? "주말" : "평일") + " 최근 " + TENDENCY_DAYS + "일 과거 경향");
    }

    static boolean isWeekend(LocalDate d) {
        return d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY;
    }

}
