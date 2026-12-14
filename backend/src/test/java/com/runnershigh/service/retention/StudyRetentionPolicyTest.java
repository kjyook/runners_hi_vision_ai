package com.runnershigh.service.retention;

import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StudyRetentionPolicyTest {
    private static final String SERVICE_DATE = "2026-11-03";
    private final StudyRetentionPolicy policy = new StudyRetentionPolicy(true);

    @Test
    void thirtyAndNinetyDayDeadlinesAreInclusiveAtTheSameKoreanClosingTime() {
        var detailExpiry = Instant.parse("2026-12-03T17:00:00Z");
        var reportExpiry = Instant.parse("2027-02-01T17:00:00Z");

        assertFalse(policy.detailExpired(SERVICE_DATE, detailExpiry.minusMillis(1)));
        assertTrue(policy.detailExpired(SERVICE_DATE, detailExpiry));
        assertFalse(policy.reportExpired(SERVICE_DATE, detailExpiry));
        assertFalse(policy.reportExpired(SERVICE_DATE, reportExpiry.minusMillis(1)));
        assertTrue(policy.reportExpired(SERVICE_DATE, reportExpiry));
        assertTrue(policy.reportExpired(SERVICE_DATE, reportExpiry.plusMillis(1)));
        assertFalse(policy.reportExpired("2026-11-04", reportExpiry));
    }

    @Test
    void expiredCaptureDaysUseTheExclusiveKoreanMidnightOfTheNextDay() {
        var now = Instant.parse("2026-12-03T17:00:00Z");
        var nextMidnight = Instant.parse("2026-11-03T15:00:00Z");
        assertEquals(nextMidnight, policy.detailEventLimit(now));
        assertTrue(policy.eventExpired(nextMidnight.minusMillis(1), now));
        assertFalse(policy.eventExpired(nextMidnight, now));

        var disabled = StudyRetentionPolicy.disabled();
        assertFalse(disabled.detailExpired(SERVICE_DATE, now));
        assertFalse(disabled.eventExpired(nextMidnight.minusMillis(1), now));
    }
}
