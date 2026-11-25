package com.runnershigh.service.studentnav;

import com.runnershigh.service.observations.StudentNavIntervalReader;
import com.runnershigh.service.observations.StudentNavIntervalReader.Batch;
import com.runnershigh.service.observations.StudentNavIntervalReader.IncompleteHistory;
import com.runnershigh.service.supervision.metrics.FocusMetrics.Frame;
import com.runnershigh.service.supervision.metrics.StudyMetrics;
import com.runnershigh.service.retention.StudyRetentionPolicy;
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

    private static final StudyRetentionPolicy REPORT_WINDOWS = new StudyRetentionPolicy(true);

    public record Frames(Map<String, List<Frame>> bySession, Duration cadence, Instant dataAsOf) {
        List<Frame> of(String sessionId) {
            return bySession.getOrDefault(sessionId, List.of());
        }
    }

    private final StudentNavIntervalReader reader;

    public NavFrameSource(StudentNavIntervalReader reader) {
        this.reader = reader;
    }

    public Frames frames(String f, String s, LocalDate from, LocalDate toInclusive) {
        return frames(f, s, from, toInclusive, false);
    }

    Frames frames(String f, String s, LocalDate from, LocalDate toInclusive, boolean complete) {
        var frames = new Accumulator(complete);
        for (LocalDate date = from; !date.isAfter(toInclusive); date = date.plusDays(1)) {
            if (complete) reader.eachLatest(f, s, date.toString(), frames::append);
            else reader.latest(f, s, date.toString()).forEach(frames::append);
        }
        return frames.finish();
    }

    private static final class Accumulator {
        // At one classified frame per second this covers both full calendar days with room to spare.
        private static final int ARCHIVE_FRAME_LIMIT = 250_000;

        private final Map<String, List<Frame>> bySession = new HashMap<>();
        private final boolean complete;
        private Duration cadence;
        private Instant asOf;
        private int count;

        private Accumulator(boolean complete) {
            this.complete = complete;
        }

        private void append(Batch batch) {
            var decoded = NavFrames.frames(List.of(batch));
            for (var entry : decoded.bySession().entrySet()) {
                count += entry.getValue().size();
                if (complete && count > ARCHIVE_FRAME_LIMIT) throw new IncompleteHistory();
                bySession.computeIfAbsent(entry.getKey(), key -> new ArrayList<>()).addAll(entry.getValue());
            }
            if (cadence == null) cadence = decoded.cadence();
            Object window = batch.body().get("window");
            if (window instanceof Map<?, ?> map && map.get("end") instanceof String text) {
                Instant end = Instant.parse(text);
                if (asOf == null || end.isAfter(asOf)) asOf = end;
            }
        }

        private Frames finish() {
            bySession.values().forEach(list -> list.sort((x, y) -> x.at().compareTo(y.at())));
            return new Frames(bySession, cadence == null ? Duration.ofSeconds(20) : cadence, asOf);
        }
    }

    boolean overnight(String facilityId, String studentId, LocalDate date) {
        var range = StudyMetrics.dayRange(date);
        return reader.overlaps(facilityId, studentId, date.minusDays(1).toString(), range[0].toEpochMilli(), range[1].toEpochMilli());
    }

    boolean incomplete(String facilityId, String studentId, LocalDate sourceDate) {
        return reader.incomplete(facilityId, studentId, sourceDate.toString());
    }

    /** 이 학습일의 관찰 상세가 보관 기간을 지났는지 */
    static boolean expired(LocalDate date, Instant now) {
        return REPORT_WINDOWS.detailExpired(date.toString(), now);
    }

    static boolean summaryExpired(LocalDate date, Instant now) {
        return REPORT_WINDOWS.reportExpired(date.toString(), now);
    }

    /** 끊김 기준: 관찰 간격의 3배(최소 60초) */
    static Duration maxGap(Duration cadence) {
        Duration g = cadence.multipliedBy(3);
        return g.compareTo(Duration.ofSeconds(60)) < 0 ? Duration.ofSeconds(60) : g;
    }
}
