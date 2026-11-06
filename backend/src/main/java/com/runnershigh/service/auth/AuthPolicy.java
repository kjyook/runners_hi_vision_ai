package com.runnershigh.service.auth;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** No implicit production session or admission limits. Local/test profiles provide explicit values. */
@Component
public record AuthPolicy(Duration absoluteTimeout, int loginMaxAttempts, Duration loginWindow,
                         int loginMaxTrackedOrigins, int loginMaxConcurrent) {
    public AuthPolicy(@Value("${rhv.auth.absolute-timeout}") Duration absoluteTimeout,
                      @Value("${rhv.auth.login-max-attempts}") int loginMaxAttempts,
                      @Value("${rhv.auth.login-window}") Duration loginWindow,
                      @Value("${rhv.auth.login-max-tracked-origins}") int loginMaxTrackedOrigins,
                      @Value("${rhv.auth.login-max-concurrent}") int loginMaxConcurrent) {
        if (absoluteTimeout == null || absoluteTimeout.isZero() || absoluteTimeout.isNegative()
                || absoluteTimeout.compareTo(Duration.ofDays(30)) > 0 || loginMaxAttempts < 1
                || loginMaxAttempts > 100000 || loginWindow == null || loginWindow.compareTo(Duration.ofSeconds(1)) < 0
                || loginWindow.compareTo(Duration.ofDays(1)) > 0 || loginMaxTrackedOrigins < 1
                || loginMaxTrackedOrigins > 1000000 || loginMaxConcurrent < 1 || loginMaxConcurrent > 1000)
            throw new IllegalArgumentException("invalid_auth_policy");
        this.absoluteTimeout = absoluteTimeout;
        this.loginMaxAttempts = loginMaxAttempts;
        this.loginWindow = loginWindow;
        this.loginMaxTrackedOrigins = loginMaxTrackedOrigins;
        this.loginMaxConcurrent = loginMaxConcurrent;
    }
}
