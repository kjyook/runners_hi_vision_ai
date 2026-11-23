package com.runnershigh.service.observations;

import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.Cookie;
import java.lang.reflect.InvocationTargetException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;
import org.springframework.web.context.request.async.WebAsyncTask;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Method/servlet fixtures only, never an HTTP/Security/current-session success claim. */
class ObservationIntakeHttpBoundaryTest {
    static final String PREFIX=ObservationIntakeBodyFilter.class.getName();
    ObservationIntakeHttpPolicy policy(){return new ObservationIntakeHttpPolicy(8192,1,Duration.ofSeconds(1));}
    DevicePolicy devices(){return new DevicePolicy(Duration.ofDays(7),Duration.ofMinutes(10),Duration.ofDays(1),20,10000,10000,10000,8192,"RHV_DEVICE_LOCAL",false);}
    MockHttpServletRequest admitted(){var request=new MockHttpServletRequest();request.setAttribute(PREFIX+".body",Map.of());request.setAttribute(PREFIX+".deadline",System.nanoTime()+TimeUnit.SECONDS.toNanos(1));return request;}
    @Test void privateExecutorRejectsInsteadOfQueuingAndClosesOwnedWorker()throws Exception {
        assertFalse(Executor.class.isAssignableFrom(ObservationIntakeWorkBudget.class));var budget=new ObservationIntakeWorkBudget(policy());
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);var ended=new CountDownLatch(1);
        try {
            budget.executor().execute(()->{started.countDown();try{release.await();}catch(InterruptedException stop){Thread.currentThread().interrupt();}finally{ended.countDown();}});
            assertTrue(started.await(2,TimeUnit.SECONDS));assertThrows(org.springframework.core.task.TaskRejectedException.class,()->budget.executor().execute(()->fail("must not queue")));
        }finally{release.countDown();assertTrue(ended.await(2,TimeUnit.SECONDS));budget.close();}
        assertThrows(org.springframework.core.task.TaskRejectedException.class,()->budget.executor().execute(()->fail("closed")));
    }
    @Test void taskRetainsRemainingDeadlineAndExplicitUnavailableCallbacks()throws Exception {
        var budget=new ObservationIntakeWorkBudget(policy());try {
            for(boolean commit:new boolean[]{false,true}) {
            var request=admitted();var controller=new ObservationIntakeController(null,devices(),budget);var task=commit?controller.analysis(null,request):controller.capture(null,request);
            assertSame(budget.executor(),task.getExecutor());assertTrue(task.getTimeout()>0&&task.getTimeout()<=1000);
            var method=WebAsyncTask.class.getDeclaredMethod("getInterceptor");method.setAccessible(true);var interceptor=(CallableProcessingInterceptor)method.invoke(task);
            var timeout=(ResponseEntity<?>)interceptor.handleTimeout(null,task.getCallable());assertEquals(503,timeout.getStatusCode().value());assertEquals(ObservationIntakeErrors.failure("dependency_failure"),timeout.getBody());
            var error=(ResponseEntity<?>)interceptor.handleError(null,task.getCallable(),new IllegalStateException("private fixture detail"));assertEquals(503,error.getStatusCode().value());assertEquals(timeout.getBody(),error.getBody());
            }
        }finally{budget.close();}
    }
    @Test void absentOrExpiredBodyDeadlineAndDuplicateProofCannotStartCallable() {
        var budget=new ObservationIntakeWorkBudget(policy());try {
            var controller=new ObservationIntakeController(null,devices(),budget);var request=new MockHttpServletRequest();
            assertThrows(ObservationFailure.class,()->controller.capture(null,request));request.setAttribute(PREFIX+".body",Map.of());
            assertThrows(IllegalStateException.class,()->controller.capture(null,request));request.setAttribute(PREFIX+".deadline",System.nanoTime()-1);
            assertThrows(IllegalStateException.class,()->controller.capture(null,request));
            var duplicate=admitted();duplicate.setCookies(new Cookie("RHV_DEVICE_LOCAL","fixture-a"),new Cookie("RHV_DEVICE_LOCAL","fixture-b"));
            var failure=assertThrows(DeviceFailure.class,()->controller.capture(null,duplicate));assertEquals(403,failure.status());
        }finally{budget.close();}
    }
    @Test void exceptionMappingIsScopedAndDoesNotLeakInternalDetails() {
        var errors=new ObservationIntakeErrors();var scope=ObservationIntakeErrors.class.getAnnotation(org.springframework.web.bind.annotation.RestControllerAdvice.class);
        assertArrayEquals(new Class<?>[]{ObservationIntakeController.class,StudentCaptureSettingsController.class,CapturePlanEventController.class},scope.assignableTypes());
        assertEquals(Map.of("code","unauthenticated"),errors.authentication(new BadCredentialsException("private account fixture")).getBody());
        assertEquals(401,errors.authentication(new BadCredentialsException("private")).getStatusCode().value());
        assertEquals(ObservationIntakeErrors.failure("invalid_payload"),errors.invalid(new ObservationFailure("bad","private")).getBody());
        assertEquals(ObservationIntakeErrors.failure("unauthorized"),errors.access(new AccessDeniedException("private")).getBody());
        assertEquals(ObservationIntakeErrors.failure("device_denied"),errors.device(new DeviceFailure(403,"proof_required")).getBody());
        assertEquals(503,errors.device(new DeviceFailure(409,"private")).getStatusCode().value());
        assertEquals(ObservationIntakeErrors.failure("dependency_failure"),errors.unexpected(new IllegalStateException("secret fixture")).getBody());
    }
    @Test void responseStatusesMatchPublicWireAndMalformedServerResultIsDependencyFailure()throws Exception {
        var budget=new ObservationIntakeWorkBudget(policy());try {
            var controller=new ObservationIntakeController(null,devices(),budget);var method=ObservationIntakeController.class.getDeclaredMethod("response",Map.class,boolean.class);method.setAccessible(true);
            for(boolean commit:new boolean[]{false,true})for(var entry:Map.of("invalid_payload",400,"unauthorized",403,"device_denied",403,"dependency_failure",503).entrySet()) {
                var result=(ResponseEntity<?>)method.invoke(controller,ObservationIntakeErrors.failure(entry.getKey()),commit);assertEquals(entry.getValue(),result.getStatusCode().value());
            }
            var conflict=(ResponseEntity<?>)method.invoke(controller,map("status","conflict","reason","content_conflict"),true);assertEquals(409,conflict.getStatusCode().value());
            var failure=assertThrows(InvocationTargetException.class,()->method.invoke(controller,map("status","issued","private","secret"),false));
            assertInstanceOf(IllegalStateException.class,failure.getCause());assertEquals("dependency_failure",failure.getCause().getMessage());
        }finally{budget.close();}
    }
    @Test void captureAndAnalysisSuccessRemainStageSpecificAndKeepOriginalReceipts()throws Exception {
        var budget=new ObservationIntakeWorkBudget(policy());try {
            var controller=new ObservationIntakeController(null,devices(),budget);var method=ObservationIntakeController.class.getDeclaredMethod("response",Map.class,boolean.class);method.setAccessible(true);
            var capture=ObservationWire.storedCapture(map("submission",ObservationCaptureAssessmentTest.capture(),"receivedAt",ObservationCaptureAssessmentTest.RECEIVED,
                    "associationStatus","unresolved","assignmentRevision",null,"timeTrust","unverified"));
            var observation=ObservationWire.scopedObservation(map("scope",map("facilityId","facility","studentId","student","deviceId","device"),
                    "revision",map("submission",ObservationAssessmentProviderTest.submission(),"receivedAt",ObservationAssessmentProviderTest.NOW,"compatibility","unverified"),"captureLink","pending_capture","captureReceivedAt",null));
            for(String status:java.util.List.of("accepted","duplicate")) {
                int expected=status.equals("accepted")?201:200;
                assertEquals(expected,((ResponseEntity<?>)method.invoke(controller,map("status",status,"record",capture),false)).getStatusCode().value());
                assertEquals(expected,((ResponseEntity<?>)method.invoke(controller,map("status",status,"record",observation),true)).getStatusCode().value());
            }
            for(var values:java.util.List.of(new Object[]{map("status","accepted","record",capture),true},new Object[]{map("status","accepted","record",observation),false})) {
                var failed=assertThrows(InvocationTargetException.class,()->method.invoke(controller,values));assertInstanceOf(IllegalStateException.class,failed.getCause());
            }
            var failure=map("status","rejected","reason","invalid_payload","issues",java.util.List.of(map("code","invalid_id","path","capture.captureId")));
            var rejected=(ResponseEntity<?>)method.invoke(controller,failure,false);assertEquals(400,rejected.getStatusCode().value());assertEquals(failure,rejected.getBody());
            var privateRecord=new java.util.LinkedHashMap<>(capture);privateRecord.put("nonce","private-secret");
            var failed=assertThrows(InvocationTargetException.class,()->method.invoke(controller,map("status","accepted","record",privateRecord),false));
            assertInstanceOf(IllegalStateException.class,failed.getCause());
        }finally{budget.close();}
    }
}
