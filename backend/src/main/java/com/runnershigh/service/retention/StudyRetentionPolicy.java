package com.runnershigh.service.retention;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

/** A report's two publication slots share one age, independent of retries or confirmation time. */
public record StudyRetentionPolicy(boolean enabled) {
    private static final ZoneId OPERATING_ZONE = ZoneId.of("Asia/Seoul");
    private static final LocalTime DAY_CLOSE = LocalTime.of(2, 0);
    private static final int DETAIL_DAYS = 30;
    private static final int REPORT_DAYS = 90;

    public static StudyRetentionPolicy disabled() {
        return new StudyRetentionPolicy(false);
    }

    public boolean detailExpired(String serviceDate, Instant now) {
        return enabled && expired(serviceDate, now, DETAIL_DAYS);
    }

    public boolean reportExpired(String serviceDate, Instant now) {
        return enabled && expired(serviceDate, now, REPORT_DAYS);
    }

    public String detailCutoff(Instant now) {
        return cutoff(now, DETAIL_DAYS).toString();
    }

    public Instant detailEventLimit(Instant now) {
        return cutoff(now, DETAIL_DAYS).plusDays(1).atStartOfDay(OPERATING_ZONE).toInstant();
    }

    public boolean eventExpired(Instant event, Instant now) {
        return enabled && event.isBefore(detailEventLimit(now));
    }

    public String reportCutoff(Instant now) {
        return cutoff(now, REPORT_DAYS).toString();
    }

    Instant nextCutoffAt(Instant now) {
        var local = now.atZone(OPERATING_ZONE);
        var day = local.toLocalTime().isBefore(DAY_CLOSE) ? local.toLocalDate() : local.toLocalDate().plusDays(1);
        return day.atTime(DAY_CLOSE).atZone(OPERATING_ZONE).toInstant();
    }

    private static boolean expired(String serviceDate, Instant now, int days) {
        return !LocalDate.parse(serviceDate).isAfter(cutoff(now, days));
    }

    private static LocalDate cutoff(Instant now, int days) {
        var local = now.atZone(OPERATING_ZONE);
        var mostRecentClose = local.toLocalDate();
        if (local.toLocalTime().isBefore(DAY_CLOSE)) {
            mostRecentClose = mostRecentClose.minusDays(1);
        }
        return mostRecentClose.minusDays(days + 1L);
    }
}
