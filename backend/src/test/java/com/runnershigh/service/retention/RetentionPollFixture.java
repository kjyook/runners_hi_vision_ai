package com.runnershigh.service.retention;

/** These single-threaded HTTP fixtures have at most two facilities and the orphan-marker scope. */
public final class RetentionPollFixture {
    private RetentionPollFixture() {}

    public static StudyRetentionJob.Result pollFacility(StudyRetentionJob job, String facility) {
        for (int attempt = 0; attempt < 4; attempt++) {
            var result = job.runOnce();
            if (facility.equals(result.facilityId())) return result;
            if (result.outcome() == StudyRetentionJob.Outcome.IDLE || !result.failedPhases().isEmpty()) {
                throw new AssertionError("unexpected retention poll " + result);
            }
        }
        throw new AssertionError("facility did not get a turn: " + facility);
    }
}
