package com.runnershigh.service.auth;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import com.runnershigh.service.access.AccessService;
import com.runnershigh.service.shared.MembershipView;
import com.runnershigh.service.shared.ServiceTime;

@RestController
public class AuthController {
    private final AccessService access; private final AuthAccountRepository accounts;
    private final Clock clock; private final AuthPolicy policy;
    public AuthController(AccessService access, AuthAccountRepository accounts, Clock clock, AuthPolicy policy) {
        this.access = access; this.accounts = accounts; this.clock = clock; this.policy = policy;
    }
    @GetMapping("/api/auth/csrf") public ResponseEntity<Map<String, String>> csrf(CsrfToken token) {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(Map.of("headerName", token.getHeaderName(), "token", token.getToken()));
    }
    record SessionView(int schemaVersion, String accountId, String loginId, String authenticatedAt,
                       String expiresAt, List<MembershipView> memberships) {}
    @GetMapping("/api/auth/session") public ResponseEntity<?> session(@AuthenticationPrincipal AccountPrincipal principal,
            HttpServletRequest request) {
        var session = request.getSession(false);
        if (principal == null || session == null) return unauthenticated();
        var memberships = access.currentMemberships(principal.accountId(), clock.instant());
        Instant now = clock.instant();
        Instant absolute = principal.issuedAt().plus(policy.absoluteTimeout());
        Instant idle = Instant.ofEpochMilli(session.getLastAccessedTime()).plusSeconds(session.getMaxInactiveInterval());
        Instant expiry = absolute.isBefore(idle) ? absolute : idle;
        if (!now.isBefore(expiry) || !accounts.isCurrent(principal)) {
            session.invalidate(); return unauthenticated();
        }
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(new SessionView(1, principal.accountId(),
                principal.loginId(), ServiceTime.format(principal.issuedAt()), ServiceTime.format(expiry), memberships));
    }
    private ResponseEntity<?> unauthenticated() {
        return ResponseEntity.status(401).header("Cache-Control", "no-store").body(Map.of("code", "unauthenticated"));
    }
    @ExceptionHandler(AuthenticationException.class) ResponseEntity<?> revoked(HttpServletRequest request) {
        var session = request.getSession(false); if (session != null) session.invalidate();
        SecurityContextHolder.clearContext(); return unauthenticated();
    }
    @ExceptionHandler(DataAccessException.class) ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).header("Cache-Control", "no-store").body(Map.of("code", "temporarily_unavailable"));
    }
}
