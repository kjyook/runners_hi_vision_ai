package com.runnershigh.service.auth;

import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

/** Bounded per-process origin budget; proxy headers are deliberately not trusted. */
final class LoginAdmissionFilter extends OncePerRequestFilter {
    private record Window(long startedAt, int attempts) {}
    private final Map<String, Window> windows = new HashMap<>();
    private final AuthPolicy policy;
    private final Clock clock;
    private final Semaphore concurrent;
    LoginAdmissionFilter(AuthPolicy policy, Clock clock) {
        this.policy = policy; this.clock = clock; concurrent = new Semaphore(policy.loginMaxConcurrent());
    }
    private synchronized boolean admitted(String address) {
        long now = clock.millis(), window = policy.loginWindow().toMillis();
        windows.entrySet().removeIf(entry -> now >= entry.getValue().startedAt() + window);
        Window current = windows.get(address);
        if (current == null) {
            if (windows.size() >= policy.loginMaxTrackedOrigins()) return false;
            windows.put(address, new Window(now, 1)); return true;
        }
        if (now < current.startedAt() || current.attempts() >= policy.loginMaxAttempts()) return false;
        windows.put(address, new Window(current.startedAt(), current.attempts() + 1)); return true;
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Cache-Control", "no-store");
        if (!"POST".equals(request.getMethod()) || !"/api/auth/login".equals(request.getServletPath())) {
            chain.doFilter(request, response); return;
        }
        if (!admitted(request.getRemoteAddr()) || !concurrent.tryAcquire()) {
            response.setHeader("Retry-After", Long.toString(Math.max(1, policy.loginWindow().toSeconds())));
            AuthResponses.error(response, 429, "too_many_attempts"); return;
        }
        try {
            String type = request.getContentType();
            if (request.getContentLengthLong() > 2048 || type == null
                    || !type.toLowerCase(java.util.Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
                AuthResponses.error(response, 400, "invalid_request"); return;
            }
            var parameters = request.getParameterMap();
            if (parameters.size() != 2 || !parameters.containsKey("username") || !parameters.containsKey("password")
                    || parameters.get("username").length != 1 || parameters.get("password").length != 1) {
                AuthResponses.error(response, 400, "invalid_request"); return;
            }
            chain.doFilter(request, response);
        } finally { concurrent.release(); }
    }
}
