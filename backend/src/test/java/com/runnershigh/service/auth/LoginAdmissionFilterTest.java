package com.runnershigh.service.auth;

import static org.assertj.core.api.Assertions.*;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class LoginAdmissionFilterTest {
    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-03T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
    private MockHttpServletRequest request(String origin) {
        var request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setServletPath("/api/auth/login"); request.setRemoteAddr(origin);
        request.setContentType("application/x-www-form-urlencoded");
        request.addParameter("username", "issued.student"); request.addParameter("password", "test-only-password");
        return request;
    }
    private AuthPolicy policy(int attempts, int origins, int concurrent) {
        return new AuthPolicy(Duration.ofHours(1), attempts, Duration.ofMinutes(1), origins, concurrent);
    }
    @Test void originBudgetIgnoresForgedForwardingHeadersAndResetsAtWindowBoundary() throws Exception {
        var clock = new MutableClock(); var filter = new LoginAdmissionFilter(policy(2, 5, 1), clock);
        for (int i = 0; i < 2; i++) {
            var request = request("127.0.0.1"); request.addHeader("X-Forwarded-For", "192.0.2." + i);
            var response = new MockHttpServletResponse(); filter.doFilter(request, response, (a,b) -> ((jakarta.servlet.http.HttpServletResponse)b).setStatus(204));
            assertThat(response.getStatus()).isEqualTo(204);
        }
        var rejected = new MockHttpServletResponse(); filter.doFilter(request("127.0.0.1"), rejected, (a,b) -> fail("limit bypass"));
        assertThat(rejected.getStatus()).isEqualTo(429); assertThat(rejected.getContentAsString()).contains("too_many_attempts");
        assertThat(rejected.getHeader("Retry-After")).isEqualTo("60");
        clock.now = clock.now.plusSeconds(60);
        var retry = new MockHttpServletResponse(); filter.doFilter(request("127.0.0.1"), retry, (a,b) -> ((jakarta.servlet.http.HttpServletResponse)b).setStatus(204));
        assertThat(retry.getStatus()).isEqualTo(204);
    }
    @Test void trackedOriginsAndConcurrentHashingAreBoundedAndPermitIsReleasedAfterFailure() throws Exception {
        var clock = new MutableClock(); var filter = new LoginAdmissionFilter(policy(10, 1, 1), clock);
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> {
                try { filter.doFilter(request("127.0.0.1"), new MockHttpServletResponse(), (a,b) -> {
                    entered.countDown(); try { assertThat(release.await(5, TimeUnit.SECONDS)).isTrue(); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                    throw new IllegalStateException("fixture failure");
                }); return false; }
                catch (IllegalStateException expected) { return true; }
                catch (Exception error) { throw new RuntimeException(error); }
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var concurrent = new MockHttpServletResponse(); filter.doFilter(request("127.0.0.1"), concurrent, (a,b) -> fail("concurrency bypass"));
            assertThat(concurrent.getStatus()).isEqualTo(429);
            var different = new MockHttpServletResponse(); filter.doFilter(request("127.0.0.2"), different, (a,b) -> fail("origin map grew"));
            assertThat(different.getStatus()).isEqualTo(429);
            release.countDown(); assertThat(first.get(5, TimeUnit.SECONDS)).isTrue();
        }
        var after = new MockHttpServletResponse(); filter.doFilter(request("127.0.0.1"), after, (a,b) -> ((jakarta.servlet.http.HttpServletResponse)b).setStatus(204));
        assertThat(after.getStatus()).isEqualTo(204);
    }
    @Test void malformedDuplicateAndOversizeFormsNeverReachAuthentication() throws Exception {
        var filter = new LoginAdmissionFilter(policy(10, 1, 1), new MutableClock());
        var duplicate = request("127.0.0.1"); duplicate.addParameter("username", "other.student");
        var extra = request("127.0.0.1"); extra.addParameter("role", "facility_admin");
        var large = request("127.0.0.1"); large.setContent(new byte[2049]);
        for (var request : new MockHttpServletRequest[] { duplicate, extra, large }) {
            var response = new MockHttpServletResponse(); filter.doFilter(request, response, (a,b) -> fail("invalid form reached provider"));
            assertThat(response.getStatus()).isEqualTo(400);
        }
    }
}
