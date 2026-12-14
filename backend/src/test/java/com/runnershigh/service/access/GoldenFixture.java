package com.runnershigh.service.access;

import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

final class GoldenFixture {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final List<Case> CASES;
    static {
        try (var input = GoldenFixture.class.getResourceAsStream("/access-golden.json")) {
            if (input == null) throw new IllegalStateException("Missing TypeScript golden fixture");
            CASES = List.copyOf(Arrays.asList(JSON.readValue(input, Case[].class)));
        } catch (Exception error) { throw new ExceptionInInitializerError(error); }
    }
    record Case(String name, Directory directory, String accountId, Request request, String now, Map<String, Object> expected) {}
    record Request(String action, String facilityId, String studentId) {}
    record Directory(int schemaVersion, String directoryVersion, List<Account> accounts, List<Facility> facilities,
                     List<Student> students, List<Membership> memberships, List<Assignment> teacherAssignments) {}
    record Account(String accountId, String status) {}
    record Facility(String facilityId, String status) {}
    record Student(String studentId, String facilityId, String displayName, String status) {}
    record Membership(String membershipId, String accountId, String facilityId, String role, String studentId,
                      String validFrom, String validUntil) {}
    record Assignment(String assignmentId, String teacherAccountId, String facilityId, String studentId,
                      String validFrom, String validUntil) {}
    static Instant instant(String text) { return text == null ? null : Instant.parse(text); }
    static AccessSnapshot snapshot(Case input) {
        Directory d = input.directory(); String facilityId = input.request().facilityId();
        String accountStatus = d.accounts().stream().filter(a -> a.accountId().equals(input.accountId()))
                .map(Account::status).findFirst().orElse(null);
        String facilityStatus = d.facilities().stream().filter(f -> f.facilityId().equals(facilityId))
                .map(Facility::status).findFirst().orElse(null);
        return new AccessSnapshot(d.directoryVersion(), input.accountId(), accountStatus, facilityId, facilityStatus,
                facilityStatus == null ? null : "가상 학습관",
                d.students().stream().filter(s -> s.facilityId().equals(facilityId))
                        .map(s -> new AccessSnapshot.Student(s.studentId(), s.status())).toList(),
                d.memberships().stream().filter(m -> m.facilityId().equals(facilityId))
                        .map(m -> new AccessSnapshot.Membership(m.membershipId(), m.accountId(), m.role(), m.studentId(),
                                instant(m.validFrom()), instant(m.validUntil()))).toList(),
                d.teacherAssignments().stream().filter(a -> a.facilityId().equals(facilityId))
                        .map(a -> new AccessSnapshot.Assignment(a.assignmentId(), a.teacherAccountId(), a.studentId(),
                                instant(a.validFrom()), instant(a.validUntil()))).toList());
    }
}
