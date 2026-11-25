package com.runnershigh.service.studentnav;

import com.runnershigh.service.observations.StudentNavIntervalReader;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 팀 15분 구간을 학습일별로 읽어 세션별 프레임으로 돌려준다. 원본은 팀 정책대로 30일만 남는다. */
@Component
public class NavFrameSource {

    /** 관찰 상세 보관 기간(팀 ADR-0010) */
    static final int DETAIL_DAYS = 30;

    public record Frames(Map<String, List<Frame>> bySession, Duration cadence, Instant dataAsOf) {
        List<Frame> of(String sessionId) {
            return bySession.getOrDefault(sessionId, List.of());
        }
    }

    private final StudentNavIntervalReader reader;

    public NavFrameSource(StudentNavIntervalReader reader) {
        this.reader = reader;
    }

    @SuppressWarnings("unchecked")
    public Frames frames(String f, String s, LocalDate from, LocalDate toInclusive) {
        Map<String, List<Frame>> all = new HashMap<>();
        Duration cadence = null;
        Instant asOf = null;
        for (LocalDate d = from; !d.isAfter(toInclusive); d = d.plusDays(1)) {
            var batches = reader.latest(f, s, d.toString());
            NavFrames.SessionFrames sf = NavFrames.frames(batches);
            sf.bySession().forEach((k, v) -> all.computeIfAbsent(k, x -> new ArrayList<>()).addAll(v));
            if (!batches.isEmpty() && cadence == null) cadence = sf.cadence();
            for (var b : batches) {
                Object w = b.body().get("window");
                if (w instanceof Map<?, ?> m && m.get("end") instanceof String e) {
                    Instant end = Instant.parse(e);
                    if (asOf == null || end.isAfter(asOf)) asOf = end;
                }
            }
        }
        all.values().forEach(l -> l.sort((x, y) -> x.at().compareTo(y.at())));
        return new Frames(all, cadence == null ? Duration.ofSeconds(20) : cadence, asOf);
    }

    /** 이 학습일의 관찰 상세가 보관 기간을 지났는지 */
    static boolean expired(LocalDate date, Instant now) {
        return date.isBefore(LocalDate.ofInstant(now, StudyMetrics.ZONE).minusDays(DETAIL_DAYS));
    }

    /** 끊김 기준: 관찰 간격의 3배(최소 60초) */
    static Duration maxGap(Duration cadence) {
        Duration g = cadence.multipliedBy(3);
        return g.compareTo(Duration.ofSeconds(60)) < 0 ? Duration.ofSeconds(60) : g;
    }
}
