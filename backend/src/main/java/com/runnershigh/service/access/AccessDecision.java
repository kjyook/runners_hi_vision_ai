package com.runnershigh.service.access;

import java.util.List;

/** Exact success/denial wire shapes from packages/contracts/src/service/access.ts. */
public sealed interface AccessDecision permits AccessDecision.Allowed, AccessDecision.Denied {
    boolean allowed();

    record Allowed(boolean allowed, String accountId, String directoryVersion, AccessScope scope) implements AccessDecision {
        public Allowed {
            if (!allowed || accountId == null || directoryVersion == null || scope == null)
                throw new IllegalArgumentException("Invalid allowed decision");
        }
    }
    record Denied(boolean allowed, String reason) implements AccessDecision {
        public Denied {
            if (allowed || reason == null) throw new IllegalArgumentException("Invalid denied decision");
        }
    }
    sealed interface AccessScope permits FacilityScope, StudentsScope {}
    record FacilityScope(String kind, String facilityId) implements AccessScope {
        public FacilityScope {
            if (!"facility".equals(kind) || facilityId == null) throw new IllegalArgumentException("Invalid facility scope");
        }
    }
    record StudentsScope(String kind, String facilityId, List<String> studentIds) implements AccessScope {
        public StudentsScope {
            if (!"students".equals(kind) || facilityId == null) throw new IllegalArgumentException("Invalid student scope");
            studentIds = List.copyOf(studentIds);
        }
    }
    static AccessDecision deny(String reason) { return new Denied(false, reason); }
    static AccessDecision facility(String accountId, String version, String facilityId) {
        return new Allowed(true, accountId, version, new FacilityScope("facility", facilityId));
    }
    static AccessDecision students(String accountId, String version, String facilityId, List<String> studentIds) {
        return new Allowed(true, accountId, version, new StudentsScope("students", facilityId, studentIds));
    }
}
