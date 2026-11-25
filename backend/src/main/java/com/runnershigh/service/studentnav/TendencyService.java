package com.runnershigh.service.studentnav;

import com.runnershigh.service.studentnav.DayStatsService.DayStats;
import com.runnershigh.service.studentnav.DayStatsService.HourStats;
import com.runnershigh.service.studentnav.NavViews.ForecastView;
import com.runnershigh.service.studentnav.NavViews.TendencyHour;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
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

/** 시간대별 과거 경향. 확률이 아니라 과거 관측의 축소 추정이다. */
@Service
@Transactional
public class TendencyService {
    static final int TENDENCY_DAYS = 28;

    public record Tendency(Double overall, Map<Integer, TendencyHour> hours) {
    }

    private final DayStatsService days;
    private final Clock clock;

    public TendencyService(DayStatsService days, Clock clock) {
        this.days = days;
        this.clock = clock;
    }

    public Tendency tendency(String f, String s, LocalDate target) {
        boolean weekend = isWeekend(target);
        long[] k = new long[24], n = new long[24];
        int[] dayCount = new int[24];
        long focused = 0, determinate = 0;
        LocalDate last = target.minusDays(1);
        LocalDate today = LocalDate.now(clock.withZone(StudyMetrics.ZONE));
        if (last.isAfter(today)) last = today;
        for (LocalDate d = target.minusDays(TENDENCY_DAYS); !d.isAfter(last); d = d.plusDays(1)) {
            if (isWeekend(d) != weekend) continue;
            DayStats ds = days.summary(f, s, d);
            var counts = ds.counts();
            focused += counts.focused();
            determinate += counts.determinate();
            if (ds.detailExpired()) continue;
            for (HourStats h : ds.hours()) {
                k[h.hour()] += h.counts().focused();
                n[h.hour()] += h.counts().determinate();
                if (h.counts().determinate() > 0) dayCount[h.hour()]++;
            }
        }
        if (determinate == 0) return new Tendency(null, Map.of());
        double overall = (double) focused / determinate;
        Map<Integer, TendencyHour> out = new LinkedHashMap<>();
        for (int h = 0; h < 24; h++) {
            if (LearningRules.tendencyVisible(dayCount[h], n[h]))
                out.put(h, new TendencyHour(h, LearningRules.shrink(k[h], n[h], overall, LearningRules.TENDENCY_ALPHA), n[h], dayCount[h]));
        }
        return new Tendency(overall, out);
    }

    ForecastView forecast(String f, String s, LocalDate target) {
        Tendency t = tendency(f, s, target);
        List<TendencyHour> hours = new ArrayList<>(t.hours().values());
        TendencyHour best = hours.stream().max(Comparator.comparingDouble(TendencyHour::value)
                .thenComparing(TendencyHour::hour, Comparator.reverseOrder())).orElse(null);
        TendencyHour worst = hours.size() < 2 ? null : hours.stream().min(Comparator.comparingDouble(TendencyHour::value)
                .thenComparing(TendencyHour::hour)).orElse(null);
        return new ForecastView(target, t.overall(), hours, best, worst, (isWeekend(target) ? "주말" : "평일") + " 최근 " + TENDENCY_DAYS + "일 과거 경향");
    }

    static boolean isWeekend(LocalDate d) {
        return d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY;
    }
}
