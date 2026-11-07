package com.runnershigh.service.access;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Pure role policy translated from the approved TypeScript contract, not an authentication provider. */
final class AccessPolicy {
    private AccessPolicy() {}
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Set<String> ACTIONS = Set.of("roster.read", "roster.manage", "student.read", "study.write",
            "observation.write", "report.read", "evidence.read", "review.write");
    private static final Set<String> LIST_ACTIONS = Set.of("roster.read", "roster.manage", "report.read");
    private static final Map<String, Set<String>> CAPABILITIES = Map.of(
            "student", Set.of("roster.read", "student.read", "study.write", "observation.write"),
            "teacher", Set.of("roster.read", "student.read", "report.read", "evidence.read", "review.write"),
            "facility_admin", Set.of("roster.read", "roster.manage", "student.read", "report.read", "evidence.read", "review.write"));
    static boolean validId(String id) { return id != null && ID.matcher(id).matches(); }
    static boolean validRequest(String action, String facilityId, String studentId, Instant now) {
        return action != null && ACTIONS.contains(action) && validId(facilityId)
                && (studentId == null ? LIST_ACTIONS.contains(action) : validId(studentId)) && now != null;
    }
    static boolean effective(Instant from, Instant until, Instant now) {
        return from != null && (until == null || from.isBefore(until)) && !now.isBefore(from)
                && (until == null || now.isBefore(until));
    }
    private static boolean overlaps(Instant from, Instant until, Instant otherFrom, Instant otherUntil) {
        return (until == null || otherFrom.isBefore(until)) && (otherUntil == null || from.isBefore(otherUntil));
    }
    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("Invalid authoritative identity records");
    }
    static void validateSnapshot(AccessSnapshot s) {
        require(validId(s.directoryVersion()) && validId(s.accountId()) && validId(s.facilityId()));
        require(s.accountStatus() == null || Set.of("active", "disabled").contains(s.accountStatus()));
        require(s.facilityStatus() == null || Set.of("active", "disabled").contains(s.facilityStatus()));
        if (s.facilityStatus() != null) require(s.facilityName() != null && !s.facilityName().isBlank()
                && s.facilityName().length() <= 200 && s.facilityName().chars().noneMatch(c -> c < 32 || c == 127));
        Set<String> students = new HashSet<>(), memberships = new HashSet<>(), assignments = new HashSet<>();
        for (var student : s.students()) {
            require(validId(student.studentId()) && students.add(student.studentId())
                    && student.status() != null && Set.of("active", "inactive").contains(student.status()));
        }
        for (int i = 0; i < s.memberships().size(); i++) {
            var m = s.memberships().get(i);
            require(validId(m.membershipId()) && memberships.add(m.membershipId()) && validId(m.accountId())
                    && m.role() != null && CAPABILITIES.containsKey(m.role()) && m.validFrom() != null
                    && (m.validUntil() == null || m.validFrom().isBefore(m.validUntil())));
            require("student".equals(m.role()) ? students.contains(m.studentId()) : m.studentId() == null);
            for (var other : s.memberships().subList(0, i)) {
                if (!overlaps(m.validFrom(), m.validUntil(), other.validFrom(), other.validUntil())) continue;
                require(!(m.accountId().equals(other.accountId()) && m.role().equals(other.role())));
                require(!("student".equals(m.role()) && "student".equals(other.role()) && m.studentId().equals(other.studentId())));
            }
        }
        for (int i = 0; i < s.assignments().size(); i++) {
            var a = s.assignments().get(i);
            require(validId(a.assignmentId()) && assignments.add(a.assignmentId()) && validId(a.teacherAccountId())
                    && students.contains(a.studentId()) && a.validFrom() != null
                    && (a.validUntil() == null || a.validFrom().isBefore(a.validUntil())));
            require(s.memberships().stream().anyMatch(m -> "teacher".equals(m.role()) && m.accountId().equals(a.teacherAccountId())
                    && overlaps(a.validFrom(), a.validUntil(), m.validFrom(), m.validUntil())));
            for (var other : s.assignments().subList(0, i)) {
                require(!(a.teacherAccountId().equals(other.teacherAccountId()) && a.studentId().equals(other.studentId())
                        && overlaps(a.validFrom(), a.validUntil(), other.validFrom(), other.validUntil())));
            }
        }
        if (s.facilityStatus() == null) require(s.students().isEmpty() && s.memberships().isEmpty() && s.assignments().isEmpty());
    }
    static AccessDecision decide(AccessSnapshot s, String action, String facilityId, String studentId, Instant now) {
        return decide(s, action, facilityId, studentId, now, false);
    }
    static AccessDecision decide(AccessSnapshot s, String action, String facilityId, String studentId, Instant now,
            boolean requireAssignedTeacher) {
        if (!validRequest(action, facilityId, studentId, now) || (requireAssignedTeacher && studentId == null))
            return AccessDecision.deny("invalid_request");
        validateSnapshot(s);
        require(s.facilityId().equals(facilityId));
        if (!"active".equals(s.accountStatus())) return AccessDecision.deny("account_disabled");
        if (!"active".equals(s.facilityStatus())) return AccessDecision.deny("facility_unavailable");
        var memberships = s.memberships().stream().filter(m -> m.accountId().equals(s.accountId())
                && effective(m.validFrom(), m.validUntil(), now) && CAPABILITIES.get(m.role()).contains(action)
                && (!requireAssignedTeacher || "teacher".equals(m.role()))).toList();
        var student = studentId == null ? null : s.students().stream().filter(x -> x.studentId().equals(studentId)).findFirst().orElse(null);
        if (studentId != null && student == null) return AccessDecision.deny("forbidden");
        if (memberships.stream().anyMatch(m -> "facility_admin".equals(m.role())))
            return AccessDecision.facility(s.accountId(), s.directoryVersion(), facilityId);
        Set<String> ids = new TreeSet<>();
        for (var membership : memberships) {
            if ("teacher".equals(membership.role())) {
                s.assignments().stream().filter(a -> a.teacherAccountId().equals(s.accountId())
                        && effective(a.validFrom(), a.validUntil(), now)).forEach(a -> ids.add(a.studentId()));
            } else if ("student".equals(membership.role())) {
                if (s.students().stream().anyMatch(x -> x.studentId().equals(membership.studentId()) && "active".equals(x.status())))
                    ids.add(membership.studentId());
            }
        }
        if (studentId != null && !ids.contains(studentId)) {
            boolean inactiveSelf = "inactive".equals(student.status()) && memberships.stream().anyMatch(m ->
                    "student".equals(m.role()) && studentId.equals(m.studentId()));
            return AccessDecision.deny(inactiveSelf ? "student_inactive" : "forbidden");
        }
        if (memberships.isEmpty() || (ids.isEmpty() && memberships.stream().noneMatch(m -> "teacher".equals(m.role()))))
            return AccessDecision.deny("forbidden");
        return AccessDecision.students(s.accountId(), s.directoryVersion(), facilityId,
                studentId == null ? List.copyOf(ids) : List.of(studentId));
    }
}
