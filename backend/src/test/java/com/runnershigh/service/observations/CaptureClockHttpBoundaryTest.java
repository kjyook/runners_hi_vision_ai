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
class CaptureClockHttpBoundaryTest {
    static final String PREFIX=CaptureClockBodyFilter.class.getName();
    CaptureClockPolicy policy(){return new CaptureClockPolicy("http-test-v1",Duration.ofSeconds(30),Duration.ofMinutes(5),1000,1000,8192,1,Duration.ofSeconds(1),5000,5000,10,2500,1,100);}
    DevicePolicy devices(){return new DevicePolicy(Duration.ofDays(7),Duration.ofMinutes(10),Duration.ofDays(1),20,10000,10000,10000,8192,"RHV_DEVICE_LOCAL",false);}
    MockHttpServletRequest admitted(){var request=new MockHttpServletRequest();request.setAttribute(PREFIX+".body",Map.of());request.setAttribute(PREFIX+".deadline",System.nanoTime()+TimeUnit.SECONDS.toNanos(1));return request;}
    @Test void privateExecutorRejectsInsteadOfQueuingAndClosesOwnedWorker()throws Exception {
        assertFalse(Executor.class.isAssignableFrom(CaptureClockWorkBudget.class));var budget=new CaptureClockWorkBudget(policy());
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);var ended=new CountDownLatch(1);
        try {
            budget.executor().execute(()->{started.countDown();try{release.await();}catch(InterruptedException stop){Thread.currentThread().interrupt();}finally{ended.countDown();}});
            assertTrue(started.await(2,TimeUnit.SECONDS));assertThrows(org.springframework.core.task.TaskRejectedException.class,()->budget.executor().execute(()->fail("must not queue")));
        }finally{release.countDown();assertTrue(ended.await(2,TimeUnit.SECONDS));budget.close();}
        assertThrows(org.springframework.core.task.TaskRejectedException.class,()->budget.executor().execute(()->fail("closed")));
    }
    @Test void taskRetainsRemainingDeadlineAndExplicitUnavailableCallbacks()throws Exception {
        var budget=new CaptureClockWorkBudget(policy());try {
            for(boolean commit:new boolean[]{false,true}) {
            var request=admitted();var controller=new CaptureClockController(null,devices(),budget);var task=commit?controller.commit(null,request):controller.probe(null,request);
            assertSame(budget.executor(),task.getExecutor());assertTrue(task.getTimeout()>0&&task.getTimeout()<=1000);
            var method=WebAsyncTask.class.getDeclaredMethod("getInterceptor");method.setAccessible(true);var interceptor=(CallableProcessingInterceptor)method.invoke(task);
            var timeout=(ResponseEntity<?>)interceptor.handleTimeout(null,task.getCallable());assertEquals(503,timeout.getStatusCode().value());assertEquals(CaptureClockErrors.failure("dependency_failure"),timeout.getBody());
            var error=(ResponseEntity<?>)interceptor.handleError(null,task.getCallable(),new IllegalStateException("private fixture detail"));assertEquals(503,error.getStatusCode().value());assertEquals(timeout.getBody(),error.getBody());
            }
        }finally{budget.close();}
    }
    @Test void absentOrExpiredBodyDeadlineAndDuplicateProofCannotStartCallable() {
        var budget=new CaptureClockWorkBudget(policy());try {
            var controller=new CaptureClockController(null,devices(),budget);var request=new MockHttpServletRequest();
            assertThrows(ObservationFailure.class,()->controller.probe(null,request));request.setAttribute(PREFIX+".body",Map.of());
            assertThrows(IllegalStateException.class,()->controller.probe(null,request));request.setAttribute(PREFIX+".deadline",System.nanoTime()-1);
            assertThrows(IllegalStateException.class,()->controller.probe(null,request));
            var duplicate=admitted();duplicate.setCookies(new Cookie("RHV_DEVICE_LOCAL","fixture-a"),new Cookie("RHV_DEVICE_LOCAL","fixture-b"));
            var failure=assertThrows(DeviceFailure.class,()->controller.probe(null,duplicate));assertEquals(403,failure.status());
        }finally{budget.close();}
    }
    @Test void exceptionMappingIsScopedAndDoesNotLeakInternalDetails() {
        var errors=new CaptureClockErrors();var scope=CaptureClockErrors.class.getAnnotation(org.springframework.web.bind.annotation.RestControllerAdvice.class);
        assertArrayEquals(new Class<?>[]{CaptureClockController.class},scope.assignableTypes());
        assertEquals(Map.of("code","unauthenticated"),errors.authentication(new BadCredentialsException("private account fixture")).getBody());
        assertEquals(401,errors.authentication(new BadCredentialsException("private")).getStatusCode().value());
        assertEquals(CaptureClockErrors.failure("invalid_payload"),errors.invalid(new ObservationFailure("bad","private")).getBody());
        assertEquals(CaptureClockErrors.failure("unauthorized"),errors.access(new AccessDeniedException("private")).getBody());
        assertEquals(CaptureClockErrors.failure("device_denied"),errors.device(new DeviceFailure(403,"proof_required")).getBody());
        assertEquals(503,errors.device(new DeviceFailure(409,"private")).getStatusCode().value());
        assertEquals(CaptureClockErrors.failure("dependency_failure"),errors.unexpected(new IllegalStateException("secret fixture")).getBody());
    }
    @Test void responseStatusesMatchPublicWireAndMalformedServerResultIsDependencyFailure()throws Exception {
        var budget=new CaptureClockWorkBudget(policy());try {
            var controller=new CaptureClockController(null,devices(),budget);var method=CaptureClockController.class.getDeclaredMethod("response",Map.class,boolean.class);method.setAccessible(true);
            for(boolean commit:new boolean[]{false,true})for(var entry:Map.of("invalid_payload",400,"invalid_measurement",400,"unauthorized",403,"device_denied",403,"dependency_failure",503).entrySet()) {
                var result=(ResponseEntity<?>)method.invoke(controller,CaptureClockErrors.failure(entry.getKey()),commit);assertEquals(entry.getValue(),result.getStatusCode().value());
            }
            var conflict=(ResponseEntity<?>)method.invoke(controller,map("status","conflict","reason","challenge_consumed"),true);assertEquals(409,conflict.getStatusCode().value());
            var failure=assertThrows(InvocationTargetException.class,()->method.invoke(controller,map("status","issued","private","secret"),false));
            assertInstanceOf(IllegalStateException.class,failure.getCause());assertEquals("dependency_failure",failure.getCause().getMessage());
        }finally{budget.close();}
    }
    @Test void probeAndCommitSuccessRemainStageSpecificAndTerminalFailuresKeepTheirStatus()throws Exception {
        var budget=new CaptureClockWorkBudget(policy());try {
            var controller=new CaptureClockController(null,devices(),budget);var method=CaptureClockController.class.getDeclaredMethod("response",Map.class,boolean.class);method.setAccessible(true);
            var challenge=map("schemaVersion",1L,"requestId","probe","challengeId","challenge","captureStreamId","stream","clientClockGeneration","generation",
                    "serverReceivedAt","2026-11-04T03:00:00.000Z","serverSentAt","2026-11-04T03:00:00.000Z","expiresAt","2026-11-04T03:00:30.000Z","nonce","A".repeat(43));
            var probe=map("status","issued","challenge",challenge,"observedAt","2026-11-04T03:00:00.100Z","usable",true);
            var measurement=map("schemaVersion",1L,"clockSyncId","sync","captureStreamId","stream","clientClockGeneration","generation","clientReceivedMonoMs",100.5,
                    "estimatedServerAtClientReceive","2026-11-04T03:00:00.050Z","uncertaintyMs",52L,"validFrom","2026-11-04T03:00:00.100Z","validUntil","2026-11-04T03:05:00.000Z","policyVersion","clock-test-v1","maxDriftPpm",100L);
            var commit=map("status","recorded","requestId","commit","measurement",measurement,"observedAt","2026-11-04T03:00:00.100Z","usable",true);
            assertEquals(200,((ResponseEntity<?>)method.invoke(controller,probe,false)).getStatusCode().value());
            assertEquals(200,((ResponseEntity<?>)method.invoke(controller,commit,true)).getStatusCode().value());
            for(var values:java.util.List.of(new Object[]{probe,true},new Object[]{commit,false})) {
                var failed=assertThrows(InvocationTargetException.class,()->method.invoke(controller,values));assertInstanceOf(IllegalStateException.class,failed.getCause());
            }
            for(String reason:java.util.List.of("stream_inactive","challenge_consumed"))assertEquals(409,((ResponseEntity<?>)method.invoke(controller,map("status","conflict","reason",reason),true)).getStatusCode().value());
            var failure=CaptureClockErrors.failure("invalid_measurement");
            assertEquals(400,((ResponseEntity<?>)method.invoke(controller,failure,true)).getStatusCode().value());
            assertFalse(encode(failure).contains((String)challenge.get("nonce")));
        }finally{budget.close();}
    }
}
