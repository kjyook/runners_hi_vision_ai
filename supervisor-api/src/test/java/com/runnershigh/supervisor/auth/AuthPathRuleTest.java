package com.runnershigh.supervisor.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** SPEC-016 AC-02: 경로별 허용 주체. 학생 경로를 더해도 감독관·수신 경로 규칙은 그대로다. */
class AuthPathRuleTest {

    @Test
    void 경로별_허용_주체() {
        assertEquals(Set.of(PrincipalType.STUDENT), AuthInterceptor.allowedFor("/api/student/me"));
        assertEquals(Set.of(PrincipalType.SUPERVISOR), AuthInterceptor.allowedFor("/api/supervisor/me"));
        assertEquals(Set.of(PrincipalType.STUDENT, PrincipalType.INGEST_SERVICE), AuthInterceptor.allowedFor("/api/vision/results"));
        assertEquals(Set.of(), AuthInterceptor.allowedFor("/api/students/me"), "비슷한 경로는 허용하지 않음");
    }
}
