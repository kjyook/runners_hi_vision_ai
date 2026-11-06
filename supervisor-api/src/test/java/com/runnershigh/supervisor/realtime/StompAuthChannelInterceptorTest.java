package com.runnershigh.supervisor.realtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StompAuthChannelInterceptorTest {

    @Test
    void 자기_기관_채널만_구독_허용() {
        assertTrue(StompAuthChannelInterceptor.allowedDestination("/topic/institutions/1/students", 1));
        assertTrue(StompAuthChannelInterceptor.allowedDestination("/topic/institutions/1/alerts", 1));
        assertFalse(StompAuthChannelInterceptor.allowedDestination("/topic/institutions/2/students", 1));
        assertFalse(StompAuthChannelInterceptor.allowedDestination("/topic/institutions/1/other", 1));
        assertFalse(StompAuthChannelInterceptor.allowedDestination("/topic/institutions/1/students/x", 1));
        assertFalse(StompAuthChannelInterceptor.allowedDestination("/topic/institutions/*/students", 1));
        assertFalse(StompAuthChannelInterceptor.allowedDestination(null, 1));
    }
}
