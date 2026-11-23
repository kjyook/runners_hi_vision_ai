package com.runnershigh.service.access;

import java.time.Instant;
import java.util.List;

/** Internal, immutable records read in one database snapshot; never constructed from request JSON. */
record AccessSnapshot(String directoryVersion, String accountId, String accountStatus, String facilityId,
                      String facilityStatus, String facilityName, List<Student> students,
                      List<Membership> memberships, List<Assignment> assignments) {
    AccessSnapshot {
        students = List.copyOf(students);
        memberships = List.copyOf(memberships);
        assignments = List.copyOf(assignments);
    }
    record Student(String studentId, String status) {}
    record Membership(String membershipId, String accountId, String role, String studentId,
                      Instant validFrom, Instant validUntil) {}
    record Assignment(String assignmentId, String teacherAccountId, String studentId,
                      Instant validFrom, Instant validUntil) {}
}
