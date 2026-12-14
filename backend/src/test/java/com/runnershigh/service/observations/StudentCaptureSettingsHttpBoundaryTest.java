package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.devices.DeviceService;
import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;
import org.springframework.web.context.request.async.WebAsyncTask;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Offline method/servlet checks. Domain authority and actual HTTP are NOT exercised here. */
class StudentCaptureSettingsHttpBoundaryTest {
    StudentCaptureSettingsController controller(ObservationIntakeWorkBudget work) {
        var helper=new ObservationIntakeHttpBoundaryTest();
        // These unused domain objects cannot execute a successful transaction without real dependencies.
        var transactions=new SessionBoundTransactions(null,null,null,null,null,null);
        var devices=new DeviceService(null,transactions,helper.devices());
        var service=new StudentCaptureSettingsService(transactions,devices,
                new StudentCaptureSettingsRegistry("{\"schemaVersion\":1,\"version\":\"empty-fixture\",\"facilities\":[]}"),
                CaptureClockServiceTest.policy(),new ObservationIntakePolicy("intake-fixture",10000,1.5,100,
                "{\"schemaVersion\":1,\"registryVersion\":\"empty-fixture\",\"entries\":[]}"));
        return new StudentCaptureSettingsController(service,helper.devices(),work);
    }
    @Test void settingsUsesTheSameBoundedExecutorAndSanitizedTimeoutCallbacks()throws Exception {
        var helper=new ObservationIntakeHttpBoundaryTest();var work=new ObservationIntakeWorkBudget(helper.policy());
        try {
            var task=controller(work).read(null,helper.admitted());assertSame(work.executor(),task.getExecutor());
            assertTrue(task.getTimeout()>0&&task.getTimeout()<=1000);
            var method=WebAsyncTask.class.getDeclaredMethod("getInterceptor");method.setAccessible(true);
            var interceptor=(CallableProcessingInterceptor)method.invoke(task);
            for(var response:java.util.List.of((ResponseEntity<?>)interceptor.handleTimeout(null,task.getCallable()),
                    (ResponseEntity<?>)interceptor.handleError(null,task.getCallable(),new IllegalStateException("private-canary")))) {
                assertEquals(503,response.getStatusCode().value());
                assertEquals(map("status","retryable_error","reason","dependency_failure"),response.getBody());
                assertEquals("private, no-store",response.getHeaders().getFirst("Cache-Control"));
            }
        } finally {work.close();}
    }
    @Test void settingsCannotBypassTheAdmittedBodyDeadlineOrChooseDuplicateProof() {
        var helper=new ObservationIntakeHttpBoundaryTest();var work=new ObservationIntakeWorkBudget(helper.policy());
        try {
            var controller=controller(work);var request=new org.springframework.mock.web.MockHttpServletRequest();
            assertThrows(ObservationFailure.class,()->controller.read(null,request));
            request.setAttribute(ObservationIntakeHttpBoundaryTest.PREFIX+".body",Map.of());
            request.setAttribute(ObservationIntakeHttpBoundaryTest.PREFIX+".deadline",System.nanoTime()-1);
            assertThrows(IllegalStateException.class,()->controller.read(null,request));
            var duplicate=helper.admitted();duplicate.setCookies(new jakarta.servlet.http.Cookie("RHV_DEVICE_LOCAL","a"),new jakarta.servlet.http.Cookie("RHV_DEVICE_LOCAL","b"));
            assertEquals(403,assertThrows(com.runnershigh.service.devices.DeviceFailure.class,()->controller.read(null,duplicate)).status());
        } finally {work.close();}
    }
    @Test void settingsResponseRejectsPrivateMalformedOrWrongStageResults()throws Exception {
        var helper=new ObservationIntakeHttpBoundaryTest();var work=new ObservationIntakeWorkBudget(helper.policy());
        try {
            var controller=controller(work);var method=StudentCaptureSettingsController.class.getDeclaredMethod("response",Map.class);method.setAccessible(true);
            for(var expected:Map.of("invalid_payload",400,"unauthorized",403,"device_denied",403,"dependency_failure",503,"settings_not_configured",503).entrySet()) {
                String stage=expected.getKey().equals("dependency_failure")?"retryable_error":expected.getKey().equals("settings_not_configured")?"unavailable":"rejected";
                var body=map("status",stage,"reason",expected.getKey());var response=(ResponseEntity<?>)method.invoke(controller,body);
                assertEquals(expected.getValue(),response.getStatusCode().value());assertEquals(body,response.getBody());
            }
            for(var invalid:java.util.List.of(map("status","accepted","record",map()),map("status","ready","settings",map(),"observedAt","bad"),
                    map("status","unavailable","reason","settings_not_configured","localPath","private-canary"))) {
                var thrown=assertThrows(InvocationTargetException.class,()->method.invoke(controller,invalid));
                assertInstanceOf(IllegalStateException.class,thrown.getCause());assertEquals("dependency_failure",thrown.getCause().getMessage());
            }
        }finally{work.close();}
    }
}
