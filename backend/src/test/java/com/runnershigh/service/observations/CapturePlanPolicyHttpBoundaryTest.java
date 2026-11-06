package com.runnershigh.service.observations;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;

import static org.junit.jupiter.api.Assertions.*;

class CapturePlanPolicyHttpBoundaryTest {
    private static final String ATTR=CapturePlanPolicyBodyFilter.class.getName();
    private static CapturePlanPolicyHttpPolicy policy(){return new CapturePlanPolicyHttpPolicy(8192,1,Duration.ofSeconds(5));}
    private static DevicePolicy devices(){return new DevicePolicy(Duration.ofDays(7),Duration.ofMinutes(10),Duration.ofDays(1),20,10000,10000,10000,8192,"RHV_DEVICE_LOCAL",false);}
    private static Map<String,Object> query(){return CapturePlanPolicyWire.request(ObservationValues.json(CapturePlanPolicyBodyFilterTest.QUERY));}
    private static MockHttpServletRequest admitted(){
        var request=new MockHttpServletRequest();
        request.setAttribute(ATTR+".body",query());
        request.setAttribute(ATTR+".deadline",System.nanoTime()+TimeUnit.SECONDS.toNanos(5));
        return request;
    }
    @Test void onlyExplicitTrueRegistersTheNewRouteAndRequiredBudgetsHaveHardLimits(){
        for(var type:new Class<?>[]{CapturePlanPolicyController.class,CapturePlanPolicyErrors.class,CapturePlanPolicyConfiguration.class}){
            var condition=type.getAnnotation(ConditionalOnProperty.class);
            assertEquals("rhv.capture-plan-policies",condition.prefix());
            assertArrayEquals(new String[]{"enabled"},condition.name());
            assertEquals("true",condition.havingValue());
            assertFalse(condition.matchIfMissing());
        }
        assertThrows(IllegalArgumentException.class,()->new CapturePlanPolicyHttpPolicy(65537,1,Duration.ofMillis(1)));
        assertThrows(IllegalArgumentException.class,()->new CapturePlanPolicyHttpPolicy(1,10001,Duration.ofMillis(1)));
        assertThrows(IllegalArgumentException.class,()->new CapturePlanPolicyHttpPolicy(1,1,Duration.ofNanos(1)));
        assertThrows(IllegalArgumentException.class,()->new CapturePlanPolicyHttpPolicy(1,1,Duration.ofMillis(300001)));
    }
    @Test void workerSaturationRejectsInsteadOfQueuing()throws Exception {
        var budget=new CapturePlanPolicyWorkBudget(policy());
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);
        try{
            budget.executor().execute(()->{started.countDown();try{release.await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();}});
            assertTrue(started.await(2,TimeUnit.SECONDS));
            assertThrows(TaskRejectedException.class,()->budget.executor().execute(()->fail("must not queue")));
        }finally{release.countDown();budget.close();}
        assertThrows(TaskRejectedException.class,()->budget.executor().execute(()->fail("closed")));
    }
    @Test void callableUsesCapturedPrincipalSessionAndDeviceCookieAndNeverTrustsIdentityHeaders()throws Exception {
        var budget=new CapturePlanPolicyWorkBudget(policy());
        try{
            var request=admitted();var session=request.getSession();var actor=new AccountPrincipal("actor","login",1,Instant.EPOCH);
            request.setCookies(new Cookie("RHV_DEVICE_LOCAL","fixture-proof"));
            request.addHeader("X-Account-Id","spoofed");
            request.addHeader("X-Device-Proof","spoofed");
            var calls=new AtomicInteger();
            var service=new CapturePlanPolicyService(new CapturePlanPolicyService.Boundary(){
                @Override public <T>T execute(AccountPrincipal supplied,HttpSession current,String proof,Map<String,Object> q,
                        Function<CapturePlanPolicyService.Access,T> operation){
                    assertSame(actor,supplied);assertSame(session,current);assertEquals("fixture-proof",proof);assertEquals(query(),q);
                    calls.incrementAndGet();
                    throw new AccessDeniedException("fixture");
                }
            },()->null,()->"unused");
            var controller=new CapturePlanPolicyController(service,devices(),budget);
            var task=controller.prepare(actor,request);
            assertSame(budget.executor(),task.getExecutor());assertTrue(task.getTimeout()>0&&task.getTimeout()<=5000);
            request.setCookies(new Cookie("RHV_DEVICE_LOCAL","changed"));
            assertThrows(AccessDeniedException.class,()->task.getCallable().call());
            assertEquals(1,calls.get());
            request.setCookies(new Cookie("RHV_DEVICE_LOCAL","a"),new Cookie("RHV_DEVICE_LOCAL","b"));
            assertThrows(DeviceFailure.class,()->controller.prepare(actor,request));
            assertEquals(1,calls.get());
            var expired=admitted();
            expired.setAttribute(ATTR+".deadline",System.nanoTime()-1);
            assertThrows(IllegalStateException.class,()->controller.prepare(actor,expired));
        }finally{budget.close();}
    }
    @Test void domainResultsEchoTheOriginalRequestAndReadyScope()throws Exception {
        var supplied=CapturePlanPolicyWireTest.fixture("result");
        var q=CapturePlanPolicyWireTest.fixture("request");
        var receipt=ObservationValues.object(supplied.get("policy"));
        for(String k:new String[]{"facilityId","studentId","deviceId","captureStreamId"})q.put(k,receipt.get(k));
        q.put("requestId",supplied.get("requestId"));
        assertEquals(200,CapturePlanPolicyController.response(q,supplied).getStatusCode().value());
        for(String k:new String[]{"requestId","facilityId","studentId","deviceId","captureStreamId"}){
            var altered=new java.util.LinkedHashMap<>(q);altered.put(k,"wrong-scope");
            assertThrows(IllegalStateException.class,()->CapturePlanPolicyController.response(altered,supplied));
        }
        var reasons=Map.of("unavailable","settings_not_configured","retryable_error","capacity_exceeded","rejected","stream_unavailable","conflict","idempotency_conflict");
        for(var expected:Map.of("unavailable",503,"retryable_error",503,"rejected",403,"conflict",409).entrySet()){
            var body=Map.<String,Object>of("status",expected.getKey(),"reason",reasons.get(expected.getKey()),"requestId",q.get("requestId"));
            var response=CapturePlanPolicyController.response(q,body);
            assertEquals(expected.getValue(),response.getStatusCode().value());
            assertEquals(body,response.getBody());
        }
    }
    @Test void adviceReturnsOnlySafePreDomainCodes(){
        var advice=new CapturePlanPolicyErrors();
        var responses=Map.of("unauthenticated",advice.authentication(new BadCredentialsException("private")),
                "forbidden",advice.access(new AccessDeniedException("private")),
                "device_denied",advice.device(new DeviceFailure(403,"private")),
                "temporarily_unavailable",advice.unexpected(new IllegalStateException("private")),
                "invalid_payload",advice.invalid(new ObservationFailure("private","private")));
        var statuses=Map.of("unauthenticated",401,"forbidden",403,"device_denied",403,"temporarily_unavailable",503,"invalid_payload",400);
        for(var entry:responses.entrySet()){
            var response=entry.getValue();
            assertEquals(statuses.get(entry.getKey()),response.getStatusCode().value());
            assertEquals(Map.of("code",entry.getKey()),response.getBody());
            assertEquals("private, no-store",response.getHeaders().getCacheControl());
            assertEquals("nosniff",response.getHeaders().getFirst("X-Content-Type-Options"));
        }
    }
}
