package com.runnershigh.service.auth;

import com.runnershigh.service.shared.StudyAdmissionMetrics;
import com.runnershigh.service.shared.StudyAdmissionMetrics.Reason;

import java.io.IOException;
import java.time.Clock;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

final class CurrentAccountFilter extends OncePerRequestFilter {
    private final AuthAccountRepository accounts; private final AuthPolicy policy; private final Clock clock;
    CurrentAccountFilter(AuthAccountRepository accounts, AuthPolicy policy, Clock clock) {
        this.accounts = accounts; this.policy = policy; this.clock = clock;
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated() && !(authentication instanceof AnonymousAuthenticationToken)) {
            try {
                var now = clock.instant();
                if (!(authentication.getPrincipal() instanceof AccountPrincipal p) || now.isBefore(p.issuedAt())
                        || !now.isBefore(p.issuedAt().plus(policy.absoluteTimeout())) || !accounts.isCurrent(p)) {
                    var session = request.getSession(false); if (session != null) session.invalidate();
                    SecurityContextHolder.clearContext();
                    AuthResponses.error(response, 401, "unauthenticated"); return;
                }
            } catch (DataAccessException unavailable) {
                StudyAdmissionMetrics.mark(request, Reason.db_unavailable);
                AuthResponses.error(response, 503, "temporarily_unavailable"); return;
            }
        }
        chain.doFilter(request, response);
    }
}
