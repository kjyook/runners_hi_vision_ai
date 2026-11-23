package com.runnershigh.supervisor.learning;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.PrincipalType;
import com.runnershigh.supervisor.common.ApiException;

/**
 * 학생 API 의 주체 확인(SPEC-005). 학생 ID 는 토큰에서만 얻고 경로·본문 값을 믿지 않는다.
 * 다른 학생의 자원은 각 조회에서 학생 ID 로 걸러 404 가 되게 한다(존재 여부를 알리지 않음).
 */
public final class LearningAccess {

    private LearningAccess() {
    }

    public static long studentId(AuthPrincipal p) {
        if (p == null || p.type() != PrincipalType.STUDENT || p.studentId() == null) {
            throw ApiException.forbidden();
        }
        return p.studentId();
    }
}
