package com.runnershigh.supervisor.auth;

/**
 * 인증된 호출 주체. 기관 ID 는 항상 서버(토큰)에서 정하며 클라이언트가 보낸 값을 믿지 않는다.
 */
public record AuthPrincipal(PrincipalType type, long institutionId, Long studentId, Long supervisorId) {

    public boolean is(PrincipalType expected) {
        return type == expected;
    }
}
