package com.runnershigh.service.access;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

class AccessPolicyTest {
    @TestFactory Stream<DynamicTest> matchesApprovedTypeScriptGoldenCases() {
        assertEquals(708, GoldenFixture.CASES.size(), "Regenerate fixtures deliberately if the approved matrix changes");
        return GoldenFixture.CASES.stream().map(c -> DynamicTest.dynamicTest(c.name(), () -> {
            var request = c.request();
            var result = AccessPolicy.decide(GoldenFixture.snapshot(c), request.action(), request.facilityId(), request.studentId(), Instant.parse(c.now()));
            assertEquals(c.expected(), GoldenFixture.JSON.convertValue(result, Map.class));
        }));
    }
    @Test void rejectsAmbiguousOverlappingStudentBindingsInsteadOfGrantingBothAccounts() {
        var original = GoldenFixture.snapshot(GoldenFixture.CASES.getFirst());
        var memberships = new ArrayList<>(original.memberships());
        memberships.add(new AccessSnapshot.Membership("ambiguous-binding", "student-account-b", "student", "student-a",
                Instant.parse("2026-11-01T00:00:00Z"), null));
        var bad = new AccessSnapshot(original.directoryVersion(), original.accountId(), original.accountStatus(), original.facilityId(),
                original.facilityStatus(), original.facilityName(), original.students(), memberships, original.assignments());
        assertThrows(IllegalArgumentException.class, () -> AccessPolicy.validateSnapshot(bad));
    }
    @Test void rejectsAssignmentsWhoseTeacherRoleNeverOverlaps() {
        var original = GoldenFixture.snapshot(GoldenFixture.CASES.getFirst());
        var assignments = new ArrayList<>(original.assignments());
        assignments.add(new AccessSnapshot.Assignment("orphan-assignment", "admin-account-a", "student-b",
                Instant.parse("2026-11-01T00:00:00Z"), null));
        var bad = new AccessSnapshot(original.directoryVersion(), original.accountId(), original.accountStatus(), original.facilityId(),
                original.facilityStatus(), original.facilityName(), original.students(), original.memberships(), assignments);
        assertThrows(IllegalArgumentException.class, () -> AccessPolicy.validateSnapshot(bad));
    }
    @Test void copiesSnapshotAndScopeLists() {
        var students = new ArrayList<>(List.of(new AccessSnapshot.Student("student-a", "active")));
        var s = new AccessSnapshot("directory-v1", "account-a", "active", "facility-a", "active", "가상 학습관", students, List.of(), List.of());
        students.clear();
        assertEquals(1, s.students().size());
        assertThrows(UnsupportedOperationException.class, () -> s.students().clear());
        var ids = new ArrayList<>(List.of("student-a"));
        var scope = new AccessDecision.StudentsScope("students", "facility-a", ids);
        ids.clear(); assertEquals(List.of("student-a"), scope.studentIds());
        assertThrows(UnsupportedOperationException.class, () -> scope.studentIds().add("student-b"));
    }
    @Test void refusesUnknownAndMalformedActionsOrTargetsBeforePolicyEvaluation() {
        var now = Instant.parse("2026-11-03T12:00:00Z");
        assertFalse(AccessPolicy.validRequest(null, "facility-a", "student-a", now));
        assertFalse(AccessPolicy.validRequest("unknown", "facility-a", "student-a", now));
        assertFalse(AccessPolicy.validRequest("student.read", "facility-a", null, now));
        assertFalse(AccessPolicy.validRequest("report.read", "facility-a", "../student-b", now));
        assertFalse(AccessPolicy.validRequest("report.read", "facility-a", "student-a", null));
    }
}
