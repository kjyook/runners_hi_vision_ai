package com.runnershigh.service.shared;

import java.util.Map;
import org.apache.catalina.AccessLog;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StudyAdmissionMetricsTest {
    @ParameterizedTest
    @CsvSource({
            "/api/study-intervals/deliveries/receipt-1, true",
            "/api/study-intervals/deliveries/, false",
            "/api/study-intervals/deliveries/a/b, false",
            "/api/study-intervals/deliveries/a/, false"
    })
    void countsOnlySingleSegmentReceiptPaths(String path, boolean matches) {
        var metrics = new StudyAdmissionMetrics();
        var factory = new TomcatServletWebServerFactory();
        metrics.customize(factory);
        var log = (AccessLog) factory.getContextValves().iterator().next();
        var request = mock(Request.class);
        var response = mock(Response.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn(path);
        when(response.getStatus()).thenReturn(503);

        log.log(request, response, 0);

        assertEquals(matches ? Map.of("receipt.other", 1L) : Map.of(), metrics.getCounts());
    }
}
