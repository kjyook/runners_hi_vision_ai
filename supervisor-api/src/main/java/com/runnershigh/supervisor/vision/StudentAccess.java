package com.runnershigh.supervisor.vision;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.common.ApiException;
import com.runnershigh.supervisor.student.Student;

/** 학생 측 주체의 접근 범위: 학생 기기는 자기 학생만, 수집 서비스는 자기 기관 학생만. */
public final class StudentAccess {

    private StudentAccess() {
    }

    public static void check(AuthPrincipal p, Student student) {
        boolean sameInstitution = student.getInstitutionId().equals(p.institutionId());
        boolean allowed = switch (p.type()) {
            case STUDENT -> sameInstitution && student.getId().equals(p.studentId());
            case INGEST_SERVICE -> sameInstitution;
            case SUPERVISOR -> false;
        };
        if (!allowed) {
            throw ApiException.forbidden();
        }
    }
}
