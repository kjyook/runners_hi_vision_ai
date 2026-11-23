package com.runnershigh.supervisor.auth;

import com.runnershigh.supervisor.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 경로별 허용 주체를 강제한다.
 * <ul>
 *   <li>/api/supervisor/** → SUPERVISOR</li>
 *   <li>/api/vision/** → STUDENT, INGEST_SERVICE</li>
 *   <li>/api/student/** → STUDENT (SPEC-005 학생 학습 내비게이션)</li>
 * </ul>
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    public static final String PRINCIPAL_ATTRIBUTE = AuthInterceptor.class.getName() + ".principal";

    private final TokenAuthService auth;

    public AuthInterceptor(TokenAuthService auth) {
        this.auth = auth;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true; // CORS preflight
        }
        AuthPrincipal principal = auth.authenticate(request.getHeader("Authorization"))
                .orElseThrow(ApiException::unauthorized);
        if (!allowedFor(request.getRequestURI()).contains(principal.type())) {
            throw ApiException.forbidden();
        }
        request.setAttribute(PRINCIPAL_ATTRIBUTE, principal);
        return true;
    }

    static Set<PrincipalType> allowedFor(String uri) {
        if (uri.startsWith("/api/supervisor/")) {
            return Set.of(PrincipalType.SUPERVISOR);
        }
        if (uri.startsWith("/api/vision/")) {
            return Set.of(PrincipalType.STUDENT, PrincipalType.INGEST_SERVICE);
        }
        if (uri.startsWith("/api/student/")) {
            return Set.of(PrincipalType.STUDENT);
        }
        return Set.of();
    }
}
