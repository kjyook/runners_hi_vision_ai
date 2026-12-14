package com.runnershigh.service.study;

/** Sanitized domain boundary; excludes SQL, paths, credentials and persisted payloads. */
public final class StudyFailure extends RuntimeException {
    private final int status;
    public StudyFailure(int status, String reason) { super(reason); this.status=status; }
    public int status() { return status; }
    public static StudyFailure invalid() { return new StudyFailure(400,"invalid_payload"); }
    public static StudyFailure dependency() { return new StudyFailure(503,"dependency_failure"); }
}
